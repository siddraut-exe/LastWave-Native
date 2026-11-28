package com.lastwave.app.playback.automix.analysis

import android.content.Context
import android.os.Process
import android.util.Log
import com.lastwave.app.data.lyrics.LyricsRepository
import com.lastwave.app.data.lyrics.LyricsResult
import com.lastwave.app.playback.PlayableTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Decodes and analyses the intro and outro of a stream once, off the main
 * thread, one stream at a time. Callers poll [signature] / [isSettled]: a
 * stream that fails or times out settles with no signature, and the planner
 * then picks a plain fade instead of inventing a tempo or key.
 */
@Singleton
class AcousticSignatureExtractor @Inject constructor(
    @ApplicationContext context: Context,
    private val lyricsRepository: dagger.Lazy<LyricsRepository>,
) {
    private val store = AcousticSignatureStore(File(context.filesDir, "automix"))
    private val scope = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { runnable ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                runnable.run()
            }, "AutoMixAnalysis")
        }.asCoroutineDispatcher(),
    )
    private val inFlight = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()

    private class FusionGeneration {
        val results = ConcurrentHashMap<String, AcousticSignature>()
        val jobs = ConcurrentHashMap<String, kotlinx.coroutines.Job>()
        val attempts = ConcurrentHashMap<String, Int>()
        val retryAt = ConcurrentHashMap<String, Long>()
        val pending = ConcurrentHashMap.newKeySet<String>()
    }
    @Volatile private var fusion = FusionGeneration()

    /** Main-thread owner replaces the generation on pair changes or cancellation. */
    fun resetFusion() {
        val previous = fusion
        fusion = FusionGeneration()
        previous.jobs.values.forEach { it.cancel() }
    }
    fun fusionSignature(key: String): AcousticSignature? = fusion.results[key]
    fun fusionSettled(key: String): Boolean {
        val state = fusion
        return state.results.containsKey(key) ||
            ((state.attempts[key] ?: 0) >= 2 && key !in state.pending)
    }
    fun requestFusionEdge(key: String, track: PlayableTrack, input: AnalysisInput,
                          outgoing: Boolean, durationHintMs: Long) {
        val state = fusion
        if (state.results.containsKey(key) || (state.attempts[key] ?: 0) >= 2 ||
            android.os.SystemClock.elapsedRealtime() < (state.retryAt[key] ?: 0L) ||
            !state.pending.add(key)) return
        state.attempts[key] = (state.attempts[key] ?: 0) + 1
        val job = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val result = withTimeoutOrNull(18_000L) {
                    PcmWindowDecoder(input).use { decoder ->
                        val duration = decoder.durationMs.takeIf { it > 0L }
                            ?: durationHintMs.takeIf { it > 0L } ?: track.durationMs ?: return@use null
                        val length = minOf(duration, if (outgoing) 40_000L else 30_000L)
                        if (length < 6_000L) return@use null
                        val start = if (outgoing) duration - length else 0L
                        val pcm = decoder.decode(start, length) ?: return@use null
                        val end = pcm.startMs + pcm.pcm.size * 1000.0 / pcm.sampleRate
                        // Never use a grid from a truncated or wrong edge as a verified mix grid.
                        if (kotlin.math.abs(pcm.startMs - start) > 750 || end < start + length - 1250) return@use null
                        val window = TrackAnalyzer.analyze(pcm.pcm, pcm.sampleRate, pcm.startMs)
                        AcousticSignature(key = key, durationMs = duration,
                            intro = if (outgoing) null else window,
                            outro = if (outgoing) window else null, vocals = null)
                    }
                }
                if (result != null) state.results[key] = result
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w(TAG, "Fusion edge analysis failed: ${error.javaClass.simpleName}")
            } finally {
                state.retryAt[key] = android.os.SystemClock.elapsedRealtime() + 4_000L
                state.pending.remove(key)
                state.jobs.remove(key)
            }
        }
        state.jobs[key] = job
        job.start()
    }

    fun signature(key: String): AcousticSignature? = store.get(key)

    /** True once [key] is analysed or has failed; false while pending or never requested. */
    fun isSettled(key: String): Boolean = key in failed || store.get(key) != null

    fun request(key: String, track: PlayableTrack, input: AnalysisInput) {
        if (key in failed || key in inFlight || store.get(key) != null) return
        if (!inFlight.add(key)) return
        scope.launch {
            try {
                val signature = withTimeoutOrNull(ANALYSIS_TIMEOUT_MS) { analyze(key, track, input) }
                if (signature != null) store.put(signature) else failed += key
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w(TAG, "Analysis failed for '${track.title}'", error)
                failed += key
            } finally {
                inFlight -= key
            }
        }
    }

    private suspend fun analyze(key: String, track: PlayableTrack, input: AnalysisInput): AcousticSignature? {
        val started = System.currentTimeMillis()
        val signature = PcmWindowDecoder(input).use { decoder ->
            val durationMs = decoder.durationMs.takeIf { it > 0L } ?: track.durationMs ?: return null
            val intro = decoder.decode(0L, WINDOW_MS)?.let { TrackAnalyzer.analyze(it.pcm, it.sampleRate, it.startMs) }
            val outroStart = (durationMs - WINDOW_MS).coerceAtLeast(0L)
            val outro = decoder.decode(outroStart, WINDOW_MS)?.let { TrackAnalyzer.analyze(it.pcm, it.sampleRate, it.startMs) }
            if (intro == null && outro == null) return null
            AcousticSignature(
                key = key,
                durationMs = durationMs,
                intro = intro,
                outro = outro,
                vocals = vocalSpans(track, durationMs),
            )
        }
        Log.i(
            TAG,
            "'${track.title}' in ${System.currentTimeMillis() - started}ms: " +
                "intro=${signature.intro?.describe()} outro=${signature.outro?.describe()} " +
                "vocals=${signature.vocals?.size ?: "unknown"}",
        )
        return signature
    }

    /** Synced lyric lines are the only vocal evidence trusted; audio-only guesses were noise. */
    private suspend fun vocalSpans(track: PlayableTrack, durationMs: Long): List<VocalSpan>? {
        val lyrics = runCatching {
            lyricsRepository.get().getLyrics(
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationSeconds = (durationMs / 1000).toInt(),
                videoId = track.videoId,
            )
        }.getOrNull() as? LyricsResult.Success ?: return null
        if (!lyrics.isSynced) return null
        val lines = lyrics.lines.filter { it.text.isNotBlank() }.sortedBy { it.timeMs }
        return lines.mapIndexed { index, line ->
            val nextStart = lines.getOrNull(index + 1)?.timeMs
            val length = line.durationMs.takeIf { it > 0L }
                ?: nextStart?.let { (it - line.timeMs).coerceIn(500L, MAX_LINE_MS) }
                ?: DEFAULT_LINE_MS
            VocalSpan(line.timeMs, line.timeMs + length)
        }
    }

    private fun WindowAnalysis.describe(): String =
        "[${grid?.let { "%.1fbpm c=%.2f bar=%.2f".format(it.bpm, it.confidence, it.barConfidence) } ?: "no-grid"} " +
            "key=${camelotKey ?: "?"}(${"%.2f".format(keyConfidence)}) " +
            "audible=${audibleStartMs}..${audibleEndMs} $ending${fadeStartMs?.let { "@$it" } ?: ""} $intro]"

    companion object {
        const val WINDOW_MS = 40_000L
        private const val ANALYSIS_TIMEOUT_MS = 30_000L
        private const val MAX_LINE_MS = 6_000L
        private const val DEFAULT_LINE_MS = 3_500L
        private const val TAG = "AutoMixAnalysis"
    }
}
