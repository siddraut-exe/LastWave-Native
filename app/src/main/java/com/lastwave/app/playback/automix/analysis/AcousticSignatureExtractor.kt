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

    /** Cancel obsolete NeuralMix work, not AutoMix's independent full-analysis jobs. */
    fun cancelNeuralWork() {
        neuralJobs.values.toList().forEach { it.cancel() }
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

    // Separate validated schema: old v4 full/partial entries are still readable by AutoMix,
    // but can no longer authorize NeuralMix ranking or beat locking.
    private fun legacyIntroKey(key: String): String = "$key|neuralmix-intro"
    private fun introKey(key: String): String = "$key|neuralmix-intro-v2"
    private fun outroKey(key: String): String = "$key|neuralmix-outro-v2"

    fun signature(key: String): AcousticSignature? = store.get(key)

    private fun recordingIdentity(track: PlayableTrack): String? =
        track.videoId?.takeIf { it.isNotBlank() }?.let { "video:$it" }
            ?: track.internalTrackId?.takeIf { it.isNotBlank() }?.let { "library:$it" }

    fun recordingHint(track: PlayableTrack): AcousticSignature? = recordingIdentity(track)
        ?.let { store.recordingHint("neural-v2:$it") }
        ?.takeIf { it.key.endsWith("|neuralmix-intro-v2") && NeuralPrecision.validEdge(it, true, WINDOW_MS) }
    private fun rememberRecording(track: PlayableTrack, signature: AcousticSignature) {
        if (!signature.key.endsWith("|neuralmix-intro-v2") || !NeuralPrecision.validEdge(signature, true, WINDOW_MS)) return
        recordingIdentity(track)?.let { store.rememberRecording("neural-v2:$it", signature) }
    }


    /** A candidate needs only its intro; keep that cache separate from a full signature. */
    private fun incomingSignature(key: String): AcousticSignature? =
        store.get(introKey(key))?.takeIf { NeuralPrecision.validEdge(it, true, WINDOW_MS) }

    private fun fullAnalysisIntro(key: String): AcousticSignature? =
        signature(key)?.takeIf { it.intro != null } ?: store.get(legacyIntroKey(key))

    fun status(key: String, introOnly: Boolean = false): String {
        val storageKey = if (introOnly) introKey(key) else key
        val available = if (introOnly) neuralIncomingSignature(key) else signature(key)
        return when {
            available != null -> "available"
            storageKey in inFlight -> "pending"
            recentlyFailed(storageKey) -> "decode failed / retry cooldown"
            else -> "not requested or unsupported input"
        }
    }

    /** True once [key] is analysed or has failed; false while pending or never requested. */
    fun isSettled(key: String): Boolean = recentlyFailed(key) || signature(key) != null
    fun isPrecisionSettled(key: String): Boolean {
        if (key in inFlight) return false
        if (recentlyFailed(key)) return true
        val intro = key.endsWith("|neuralmix-precision-v2-intro")
        return store.get(key)?.let { NeuralPrecision.validEdge(it, intro, PRECISION_WINDOW_MS) } == true
    }
    fun isIntroSettled(key: String): Boolean = neuralIncomingSignature(key)?.intro != null || recentlyFailed(introKey(key))

    fun request(key: String, track: PlayableTrack, input: AnalysisInput) =
        requestInternal(key, track, input, introOnly = false)

    fun requestIntro(key: String, track: PlayableTrack, input: AnalysisInput) =
        requestInternal(key, track, input, introOnly = true)

    /** NeuralMix only needs the outgoing edge. Do not hold its result behind a second decode. */
    fun requestOutro(key: String, track: PlayableTrack, input: AnalysisInput) =
        requestInternal(key, track, input, introOnly = false, outroOnly = true)

    fun isOutroSettled(key: String): Boolean = neuralOutgoingSignature(key)?.outro != null ||
        recentlyFailed(outroKey(key))

    fun outroStatus(key: String): String = when {
        neuralOutgoingSignature(key)?.outro != null -> "available"
        outroKey(key) in inFlight -> "pending"
        recentlyFailed(outroKey(key)) -> "decode failed / retry cooldown"
        else -> "not requested or unsupported input"
    }

    private fun requestInternal(key: String, track: PlayableTrack, input: AnalysisInput, introOnly: Boolean, outroOnly: Boolean = false) {
        val storageKey = when { introOnly -> introKey(key); outroOnly -> outroKey(key); else -> key }
        if (introOnly && neuralIncomingSignature(key)?.intro != null) return
        if (outroOnly && neuralOutgoingSignature(key)?.outro != null) return
        if (recentlyFailed(storageKey) || storageKey in inFlight || (!introOnly && !outroOnly && store.get(storageKey) != null)) return
        if (!inFlight.add(storageKey)) return
        launchAnalysis(storageKey, neural = introOnly || outroOnly) {
            try {
                val signature = decodeLock.withLock {
                    // Legacy full analysis and validated NeuralMix edges use separate namespaces.
                    val cached = if (outroOnly) incomingSignature(key) else if (introOnly) null else fullAnalysisIntro(key)
                    withTimeoutOrNull(ANALYSIS_TIMEOUT_MS) { analyze(storageKey, input, track, introOnly, cached, outroOnly) }
                }
                if (signature != null) {
                    // Edge-only records can be used immediately. A later lyrics update
                    // changes the planner inputs without delaying candidate ranking.
                    if ((outroOnly && signature.outro != null) || (introOnly && signature.intro != null)) {
                        store.put(signature)
                        rememberRecording(track, signature)
                    }
                    val vocals = signature.vocals ?: withTimeoutOrNull(3_000L) { vocalSpans(track, signature.durationMs) }
                    val complete = signature.copy(vocals = vocals)
                    if (!introOnly && complete.outro == null) {
                        // Preserve a useful intro, but allow a later outro retry.
                        if (complete.intro != null) {
                            if (!outroOnly) {
                                val partial = complete.copy(key = legacyIntroKey(key))
                                store.put(partial)
                            }
                        }
                        failed[storageKey] = SystemClock.elapsedRealtime()
                    } else if (introOnly && complete.intro == null) {
                        failed[storageKey] = SystemClock.elapsedRealtime()
                    } else {
                        store.put(complete)
                        rememberRecording(track, complete)
                        failed.remove(storageKey)
                    }
                } else {
                    failed[storageKey] = SystemClock.elapsedRealtime()
                    Log.w(TAG, "No acoustic signature for '${track.title}' (timeout or empty PCM, introOnly=$introOnly)")
                }
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                Log.w(TAG, "Analysis failed for '${track.title}'", error)
                failed[storageKey] = SystemClock.elapsedRealtime()
            }
        }
    }

    private suspend fun analyze(key: String, input: AnalysisInput, track: PlayableTrack, introOnly: Boolean, cachedIntro: AcousticSignature?, outroOnly: Boolean): AcousticSignature? {
        val started = System.currentTimeMillis()
        val signature = PcmWindowDecoder(input).use { decoder ->
            // An outro cannot be verified against catalog metadata alone.
            if (outroOnly && decoder.durationMs <= 0L) return null
            val durationMs = decoder.durationMs.takeIf { it > 0L } ?: track.durationMs ?: return null
            if (durationMs <= 0L) return null
            suspend fun window(startMs: Long): Pair<WindowAnalysis, RhythmFingerprint?>? = try {
                withTimeoutOrNull(WINDOW_TIMEOUT_MS) {
                    decoder.decode(startMs, WINDOW_MS)?.let { analyzeWindow(it) }?.takeIf {
                        (!introOnly && !outroOnly) || NeuralPrecision.coversEdge(it.first, durationMs, WINDOW_MS, intro = introOnly)
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w(TAG, "PCM window at ${startMs}ms failed for '${track.title}'", error)
                null
            }
            // Exact stream identity is already checked by the cache key. A changed
            // decoded duration indicates a different edit; don't reuse its intro.
            val cached = cachedIntro?.takeIf { kotlin.math.abs(it.durationMs - durationMs) < 500L }
            val outroStart = (durationMs - WINDOW_MS).coerceAtLeast(0L)
            val intro = if (outroOnly) null else cached?.intro?.let { it to cached.introRhythm } ?: window(0L)
            val outro = if (introOnly) null else if (outroStart == 0L && intro != null) intro
                else window(outroStart)
            if (intro == null && outro == null) return null
            AcousticSignature(
                key = key,
                durationMs = durationMs,
                intro = intro?.first,
                outro = outro?.first,
                introRhythm = intro?.second,
                outroRhythm = outro?.second,
                vocals = cached?.vocals,
            )
        }
        Log.i(TAG, "'${track.title}' in ${System.currentTimeMillis() - started}ms: introOnly=$introOnly " +
            "intro=${signature.intro?.describe()} outro=${signature.outro?.describe()} " +
            "introRhythm=${signature.introRhythm != null} outroRhythm=${signature.outroRhythm != null}")
        return signature
    }

    // Refined edge records are intentionally separate from AutoMix's original cache.
    private fun precisionKey(key: String, intro: Boolean) = "$key|neuralmix-precision-v2-${if (intro) "intro" else "outro"}"

    private fun selectedEdge(key: String, intro: Boolean): AcousticSignature? {
        val base = if (intro) incomingSignature(key) else store.get(outroKey(key))
        val precise = store.get(precisionKey(key, intro))
        return NeuralPrecision.selectEdge(base, precise, intro, WINDOW_MS, PRECISION_WINDOW_MS)
    }

    fun neuralIncomingSignature(key: String): AcousticSignature? = selectedEdge(key, true)?.let { edge ->
        // Use only independently validated current opposite-edge evidence, never
        // the other window captured by an old precision snapshot.
        val other = selectedEdge(key, false)?.takeIf { kotlin.math.abs(it.durationMs - edge.durationMs) < 500L }
        edge.copy(outro = other?.outro, outroRhythm = other?.outroRhythm,
            vocals = edge.vocals ?: other?.vocals)
    }

    fun neuralOutgoingSignature(key: String): AcousticSignature? = selectedEdge(key, false)?.let { edge ->
        val other = selectedEdge(key, true)?.takeIf { kotlin.math.abs(it.durationMs - edge.durationMs) < 500L }
        edge.copy(intro = other?.intro, introRhythm = other?.introRhythm,
            vocals = edge.vocals ?: other?.vocals)
    }

    /** At most one targeted longer edge decode per request. A worse estimate never replaces the original. */
    fun requestPrecision(key: String, track: PlayableTrack, input: AnalysisInput, intro: Boolean): String? {
        val storageKey = precisionKey(key, intro)
        if (storageKey in inFlight) return storageKey
        if (store.get(storageKey)?.let { NeuralPrecision.validEdge(it, intro, PRECISION_WINDOW_MS) } == true ||
            recentlyFailed(storageKey)) return null
        val base = if (intro) neuralIncomingSignature(key) else neuralOutgoingSignature(key) ?: incomingSignature(key)
        val edge = if (intro) base?.intro else base?.outro
        if (!NeuralPrecision.needsRefinement(edge?.grid)) return null
        if (!inFlight.add(storageKey)) return storageKey
        launchAnalysis(storageKey, neural = true) {
            try {
                val refined = decodeLock.withLock {
                    withTimeoutOrNull(PRECISION_TIMEOUT_MS) {
                        PcmWindowDecoder(input).use { decoder ->
                            if (!intro && decoder.durationMs <= 0L) return@withTimeoutOrNull null
                            val duration = decoder.durationMs.takeIf { it > 0 } ?: track.durationMs ?: return@withTimeoutOrNull null
                            if (duration <= WINDOW_MS || (base != null && kotlin.math.abs(base.durationMs - duration) >= 500L)) return@withTimeoutOrNull null
                            val start = if (intro) 0L else (duration - PRECISION_WINDOW_MS).coerceAtLeast(0L)
                            val window = decoder.decode(start, PRECISION_WINDOW_MS) ?: return@withTimeoutOrNull null
                            val analysis = analyzeWindow(window).first
                            // A truncated range is not a valid replacement for the actual edge.
                            if (!NeuralPrecision.coversEdge(analysis, duration, PRECISION_WINDOW_MS, intro)) return@withTimeoutOrNull null
                            if (!NeuralPrecision.improves(edge?.grid, analysis.grid)) return@withTimeoutOrNull null
                            AcousticSignature(key = storageKey, durationMs = duration,
                                intro = if (intro) analysis else null,
                                outro = if (intro) null else analysis,
                                vocals = base?.vocals)
                        }
                    }
                }
                if (refined == null) failed[storageKey] = SystemClock.elapsedRealtime()
                else store.put(refined)
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                failed[storageKey] = SystemClock.elapsedRealtime()
                Log.w(TAG, "NeuralMix precision decode failed", error)
            }
        }
        return storageKey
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
