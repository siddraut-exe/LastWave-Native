package com.lastwave.app.playback.automix.analysis

import com.lastwave.app.playback.automix.neuralmix.RhythmFingerprint
import com.lastwave.app.playback.automix.neuralmix.NeuralPrecision
import android.content.Context
import android.os.Process
import android.util.Log
import com.lastwave.app.data.lyrics.LyricsRepository
import com.lastwave.app.data.lyrics.LyricsResult
import com.lastwave.app.playback.PlayableTrack
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import android.os.SystemClock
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
    private val failed = ConcurrentHashMap<String, Long>()
    private val decodeLock = Mutex()
    private val neuralJobs = ConcurrentHashMap<String, Job>()
    private val tempoEdges = ConcurrentHashMap<String, AcousticSignature>()
    private val tempoGeneration = java.util.concurrent.atomic.AtomicLong()
    private val tempoStateLock = Any()

    /** Cancel obsolete NeuralMix work, not AutoMix's independent full-analysis jobs. */
    fun cancelNeuralWork() {
        synchronized(tempoStateLock) {
            tempoGeneration.incrementAndGet()
            tempoEdges.clear()
            failed.keys.filter { it.contains("|tempo-v2-") }.forEach { failed.remove(it) }
            neuralJobs.values.toList().forEach { it.cancel() }
        }
    }

    fun cancelUnusedTempoWork(outKey: String, inKey: String?) {
        val keep = setOf(edgeKey(outKey, false), inKey?.let { edgeKey(it, true) })
        neuralJobs.entries.toList().filter { it.key !in keep }.forEach { it.value.cancel() }
    }

    private fun launchAnalysis(storageKey: String, neural: Boolean, block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(start = CoroutineStart.LAZY, block = block)
        if (neural) neuralJobs[storageKey] = job
        job.invokeOnCompletion {
            neuralJobs.remove(storageKey, job)
            inFlight.remove(storageKey)
        }
        job.start()
    }

    private fun recentlyFailed(key: String): Boolean {
        val time = failed[key] ?: return false
        if (SystemClock.elapsedRealtime() - time < FAILURE_RETRY_MS) return true
        failed.remove(key, time)
        return false
    }

    private fun edgeKey(key: String, intro: Boolean) = "$key|tempo-v2-${if (intro) "intro" else "outro"}"

    fun signature(key: String): AcousticSignature? = store.get(key)
    private fun legacyIntroKey(key: String) = "$key|neuralmix-intro"
    private fun fullAnalysisIntro(key: String): AcousticSignature? =
        signature(key)?.takeIf { it.intro != null } ?: store.get(legacyIntroKey(key))

    fun neuralIncomingSignature(key: String): AcousticSignature? = tempoEdges[edgeKey(key, true)]
    fun neuralOutgoingSignature(key: String): AcousticSignature? = tempoEdges[edgeKey(key, false)]
    fun isSettled(key: String): Boolean = recentlyFailed(key) || signature(key) != null
    fun isIntroSettled(key: String): Boolean = settledEdge(key, true)
    fun isOutroSettled(key: String): Boolean = settledEdge(key, false)
    private fun settledEdge(key: String, intro: Boolean): Boolean =
        tempoEdges.containsKey(edgeKey(key, intro)) || recentlyFailed(edgeKey(key, intro))
    fun status(key: String, introOnly: Boolean = false): String = if (introOnly) edgeStatus(key, true) else when {
        signature(key) != null -> "available"
        key in inFlight -> "pending"
        recentlyFailed(key) -> "decode failed / retry cooldown"
        else -> "not requested or unsupported input"
    }
    fun outroStatus(key: String): String = edgeStatus(key, false)
    private fun edgeStatus(key: String, intro: Boolean): String {
        val storageKey = edgeKey(key, intro)
        return when {
            tempoEdges.containsKey(storageKey) -> "available"
            storageKey in inFlight -> "pending"
            recentlyFailed(storageKey) -> "decode failed / retry cooldown"
            else -> "not requested or unsupported input"
        }
    }

    fun requestIntro(key: String, track: PlayableTrack, input: AnalysisInput) = requestTempo(key, track, input, true)
    fun requestOutro(key: String, track: PlayableTrack, input: AnalysisInput) = requestTempo(key, track, input, false)

    // Only transient results for the current playback generation. No disk reads,
    // fingerprints, lyrics, chroma, or historical recording hints in NeuralMix.
    private fun requestTempo(key: String, track: PlayableTrack, input: AnalysisInput, intro: Boolean) {
        val storageKey = edgeKey(key, intro)
        synchronized(tempoStateLock) {
            if (settledEdge(key, intro) || !inFlight.add(storageKey)) return
            val generation = tempoGeneration.get()
            launchAnalysis(storageKey, neural = true) {
                var result: AcousticSignature? = null
                try {
                    result = decodeLock.withLock {
                        withTimeoutOrNull(WINDOW_TIMEOUT_MS) {
                            PcmWindowDecoder(input).use { decoder ->
                                val duration = decoder.durationMs.takeIf { it > 0L }
                                    ?: return@withTimeoutOrNull null
                                val length = if (intro) com.lastwave.app.playback.automix.neuralmix.TempoSelection.INTRO_MS else com.lastwave.app.playback.automix.neuralmix.TempoSelection.OUTRO_MS
                                val start = if (intro) 0L else (duration - length).coerceAtLeast(0L)
                                val pcm = decoder.decode(start, minOf(length, duration)) ?: return@withTimeoutOrNull null
                                val edge = TrackAnalyzer.analyze(pcm.pcm, pcm.sampleRate, pcm.startMs, tempoOnly = true)
                                if (!NeuralPrecision.coversEdge(edge, duration, length, intro)) return@withTimeoutOrNull null
                                AcousticSignature(key = storageKey, durationMs = duration,
                                    intro = edge.takeIf { intro }, outro = edge.takeUnless { intro }, vocals = null)
                            }
                        }
                    }
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    Log.w(TAG, "Tempo decode failed for '${track.title}'", error)
                }
                currentCoroutineContext().ensureActive()
                synchronized(tempoStateLock) {
                    if (tempoGeneration.get() == generation) {
                        val edge = result
                        if (edge != null) tempoEdges[storageKey] = edge
                        else failed[storageKey] = SystemClock.elapsedRealtime()
                    }
                }
            }
        }
    }

    // Original AutoMix's full-signature disk cache and lyrics path.
    fun request(key: String, track: PlayableTrack, input: AnalysisInput) {
        if (isSettled(key) || !inFlight.add(key)) return
        launchAnalysis(key, neural = false) {
            try {
                val signature = decodeLock.withLock {
                    withTimeoutOrNull(ANALYSIS_TIMEOUT_MS) { analyzeFull(key, input, track, fullAnalysisIntro(key)) }
                }
                if (signature != null) {
                    val vocals = signature.vocals ?: withTimeoutOrNull(3_000L) { vocalSpans(track, signature.durationMs) }
                    val complete = signature.copy(vocals = vocals)
                    if (complete.outro == null) {
                        if (complete.intro != null) store.put(complete.copy(key = legacyIntroKey(key)))
                        failed[key] = SystemClock.elapsedRealtime()
                    } else {
                        store.put(complete)
                        failed.remove(key)
                    }
                } else failed[key] = SystemClock.elapsedRealtime()
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                failed[key] = SystemClock.elapsedRealtime()
                Log.w(TAG, "Analysis failed for '${track.title}'", error)
            }
        }
    }

    private suspend fun analyzeFull(key: String, input: AnalysisInput, track: PlayableTrack, cachedIntro: AcousticSignature?): AcousticSignature? =
        PcmWindowDecoder(input).use { decoder ->
            val duration = decoder.durationMs.takeIf { it > 0L } ?: track.durationMs ?: return null
            if (duration <= 0L) return null
            suspend fun window(start: Long): WindowAnalysis? = try {
                withTimeoutOrNull(WINDOW_TIMEOUT_MS) { decoder.decode(start, WINDOW_MS)?.let { analyzeWindow(it).first } }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                null
            }
            val cached = cachedIntro?.takeIf { kotlin.math.abs(it.durationMs - duration) < 500L }
            val intro = cached?.intro ?: window(0L)
            val outroStart = (duration - WINDOW_MS).coerceAtLeast(0L)
            val outro = if (outroStart == 0L && intro != null) intro else window(outroStart)
            if (intro == null && outro == null) return null
            AcousticSignature(key = key, durationMs = duration, intro = intro, outro = outro,
                introRhythm = cached?.introRhythm, vocals = cached?.vocals)
        }

    private fun analyzeWindow(window: PcmWindowDecoder.Window): Pair<WindowAnalysis, RhythmFingerprint?> =
        TrackAnalyzer.analyze(window.pcm, window.sampleRate, window.startMs) to null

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
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull() as? LyricsResult.Success ?: return null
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
        private const val WINDOW_TIMEOUT_MS = 14_000L
        private const val PRECISION_WINDOW_MS = 56_000L
        private const val PRECISION_TIMEOUT_MS = 20_000L
        private const val FAILURE_RETRY_MS = 60_000L
        private const val MAX_LINE_MS = 6_000L
        private const val DEFAULT_LINE_MS = 3_500L
        private const val TAG = "AutoMixAnalysis"
    }
}
