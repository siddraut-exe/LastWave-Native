package com.lastwave.app.playback.automix.engine

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.toPlayableTrack
import com.lastwave.app.playback.automix.analysis.AcousticSignatureExtractor
import com.lastwave.app.playback.automix.analysis.AcousticSignature
import com.lastwave.app.playback.automix.analysis.AnalysisInput
import com.lastwave.app.playback.automix.analysis.WindowAnalysis
import com.lastwave.app.playback.automix.api.AutoMixPreferences
import com.lastwave.app.playback.automix.api.AutoMixSettings
import com.lastwave.app.playback.automix.api.MixEngine
import com.lastwave.app.playback.automix.api.MixShape
import com.lastwave.app.playback.automix.api.BlendPhase
import com.lastwave.app.playback.automix.api.DeckBlendTelemetry
import com.lastwave.app.playback.automix.api.MixDeckView
import com.lastwave.app.playback.automix.api.MixView
import com.lastwave.app.playback.automix.api.TrackChromeSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Sole owner of an AutoMix transition: analysis requests, the plan, the
 * standby's cue, the blend, the hand-over and every way it can end. Main
 * thread only.
 *
 * A running blend holds immutable references to its two decks, so nothing
 * MusicPlayer does to `player` mid-blend can make it fade the wrong deck,
 * and every interruption goes through [endTransition], which commits a blend
 * that has already handed over and reverts one that has not.
 */
@Singleton
class DualDeckTransportCoordinator @Inject constructor(
    preferences: AutoMixPreferences,
    private val analyzer: AcousticSignatureExtractor,
) {
    class Tick(
        val primary: ExoPlayer,
        val standby: ExoPlayer?,
        val current: PlayableTrack?,
        val currentItem: MediaItem?,
        val next: PlayableTrack?,
        val nextItem: MediaItem?,
        val positionMs: Long,
        val durationMs: Long,
    )

    private class Session(
        val outgoing: ExoPlayer,
        val incoming: ExoPlayer,
        val plan: MixPlan,
        val userParameters: PlaybackParameters,
        val outgoingTaps: DeckTaps?,
        val incomingTaps: DeckTaps?,
        val startedAtMs: Long,
    ) {
        var handedOver = false
        var job: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _telemetry = MutableStateFlow(DeckBlendTelemetry.IDLE)
    val telemetry: StateFlow<DeckBlendTelemetry> = _telemetry.asStateFlow()

    private var settings = AutoMixSettings()
    val isEnabled: Boolean get() = settings.autoMixEnabled || (settings.neuralMixEnabled && !bitPerfectRequested)
    private var bitPerfectRequested = false
    private var hardwareBypass = false
    private var jamActive = false
    private var transportPaused = false

    private fun selectedEngine(): MixEngine = when {
        !isEnabled || hardwareBypass || jamActive -> MixEngine.NONE
        settings.neuralMixEnabled && !bitPerfectRequested -> MixEngine.NEURALMIX
        else -> MixEngine.AUTOMIX
    }

    private fun idleTelemetry() = DeckBlendTelemetry.IDLE.copy(engine = selectedEngine())
    fun neuralMixSelected(): Boolean = selectedEngine() == MixEngine.NEURALMIX
    var baseVolume = 1f
        private set

    /** Both decks are audible and owned by AutoMix: neither may be re-armed or reused. */
    val isBlending: Boolean get() = session != null

    /** MusicPlayer hooks, installed once at start-up. */
    var onPerformDeckSwap: ((outgoing: ExoPlayer, incoming: ExoPlayer) -> Unit)? = null
    var onTransitionComplete: (() -> Unit)? = null
    var analysisInput: ((MediaItem) -> AnalysisInput?)? = null
    /** The deck's AutoMix taps; null when its sink is not on the processed float path. */
    var deckSink: ((ExoPlayer) -> DeckTaps?)? = null

    private var pairKey: String? = null
    private var decision: MixDecision? = null
    private var decisionInputs: String? = null
    private var cuedStandbyFor: String? = null
    private var session: Session? = null
    private var tempoRestore: Job? = null
    private var tempoOwned: Pair<ExoPlayer, PlaybackParameters>? = null
    private var swapping = false
    private var armedKicks: KickTap? = null
    /** The songs and analysis the current decision was made from, for the mix view. */
    private var planContext: PlanContext? = null

    private class PlanContext(
        val outgoing: PlayableTrack,
        val incoming: PlayableTrack,
        val outgoingDurationMs: Long,
        val outgoingSignature: AcousticSignature?,
        val incomingSignature: AcousticSignature?,
    )

    init {
        scope.launch {
            preferences.settings.collect { latest ->
                val changed = latest != settings
                val modeChanged = latest.neuralMixEnabled != settings.neuralMixEnabled
                settings = latest
                if (modeChanged) analyzer.cancelNeuralWork()
                if (!isEnabled || modeChanged) {
                    endTransition()
                    _telemetry.value = idleTelemetry()
                } else if (changed && session == null) resetPlan()
            }
        }
    }

    /** Snapshot before MusicPlayer clears the previous plan on a natural advance. */
    fun unmixedAdvanceReason(): String? {
        if (selectedEngine() != MixEngine.NEURALMIX || session != null || swapping) return null
        return when (val plan = decision) {
            is MixBypass -> plan.reason
            is MixPlan -> "Planned transition did not start before the track ended"
            null -> "No transition plan was ready"
        }
    }

    fun reportUnmixedAdvance(reason: String) {
        if (selectedEngine() != MixEngine.NEURALMIX || session != null) return
        val result = idleTelemetry().copy(noMixReason = reason, noMixCompleted = true)
        _telemetry.value = result
        Log.i(TAG, "NeuralMix did not mix: $reason")
        scope.launch {
            delay(4_000L)
            if (_telemetry.value === result) _telemetry.value = idleTelemetry()
        }
    }

    fun intelligentDjRequested(): Boolean = settings.neuralMixEnabled && settings.intelligentDjEnabled

    fun intelligentDjActive(): Boolean = settings.neuralMixEnabled && settings.intelligentDjEnabled && !bitPerfectRequested && !hardwareBypass && !jamActive

    fun cancelDjAnalysis() = analyzer.cancelNeuralWork()

    fun resetNeuralTimingForSeek() {
        if (neuralMixSelected() && session == null) resetPlan()
    }

    fun djAllQueues(): Boolean = settings.neuralAllQueues
    fun djPriorityLimit(): Int = if (intelligentDjActive()) 1 else 0

    fun freshDjLimit(): Int = if (!intelligentDjActive()) 0 else when (settings.neuralQuality) {
        com.lastwave.app.playback.automix.api.ThermalProfile.ECO -> 3
        com.lastwave.app.playback.automix.api.ThermalProfile.BALANCED -> 5
        com.lastwave.app.playback.automix.api.ThermalProfile.PERFORMANCE -> 8
    }

    fun requestDjAnalysis(track: PlayableTrack, item: MediaItem, input: AnalysisInput, introOnly: Boolean = false): String? {
        if (!intelligentDjActive()) return null
        val key = neuralAnalysisKey(item)
        if (introOnly) analyzer.requestIntro(key, track, input) else analyzer.requestOutro(key, track, input)
        return key
    }

    fun djAnalysisSettled(key: String, introOnly: Boolean = false): Boolean =
        if (introOnly) analyzer.isIntroSettled(key) else analyzer.isOutroSettled(key)
    fun djPrecisionSettled(key: String): Boolean = analyzer.isPrecisionSettled(key)
    fun djAnalysisStatus(key: String, introOnly: Boolean = false): String =
        if ((if (introOnly) analyzer.neuralIncomingSignature(key) else analyzer.neuralOutgoingSignature(key)) != null) "available"
        else if (introOnly) analyzer.status(key, true) else analyzer.outroStatus(key)

    /** Pure plan preview; does not start, seek or arm either player. Main-thread caller. */
    suspend fun djPreviewPlan(outgoing: MediaItem, incoming: MediaItem, durationMs: Long, positionMs: Long): MixPlan? {
        val snapshot = settings
        return withContext(Dispatchers.IO) {
            val out = analyzer.neuralOutgoingSignature(neuralAnalysisKey(outgoing)) ?: return@withContext null
            val inc = analyzer.neuralIncomingSignature(neuralAnalysisKey(incoming)) ?: return@withContext null
            TransitionPlanner.plan(PlanInput(outgoing.toPlayableTrack(), incoming.toPlayableTrack(),
                durationMs, inc.durationMs, out, inc, snapshot, 1f, 1f,
                earliestOutCueMs = positionMs + 2_000L)) as? MixPlan
        }
    }

    fun requestDjPrecision(track: PlayableTrack, item: MediaItem, input: AnalysisInput, intro: Boolean): String? {
        if (!intelligentDjActive()) return null
        return analyzer.requestPrecision(neuralAnalysisKey(item), track, input, intro)
    }

    /** Cache reads only; called off main, independently of the playback planner. */
    fun djCandidateScore(outgoing: MediaItem, incoming: MediaItem): com.lastwave.app.playback.automix.neuralmix.CompatibilityScore? {
        val outKey = neuralAnalysisKey(outgoing)
        val out = analyzer.neuralOutgoingSignature(outKey) ?: analyzer.neuralIncomingSignature(outKey) ?: return null
        val inc = analyzer.neuralIncomingSignature(neuralAnalysisKey(incoming)) ?: return null
        return com.lastwave.app.playback.automix.neuralmix.SignatureCompatibility.compare(out, inc)
    }

    /** Approximate discovery only. The actual stream is resolved and rescored before moving it. */
    fun djRecordingHint(outgoing: MediaItem, track: PlayableTrack): Double? {
        val outKey = neuralAnalysisKey(outgoing)
        val out = analyzer.neuralOutgoingSignature(outKey) ?: analyzer.neuralIncomingSignature(outKey) ?: return null
        val inc = analyzer.recordingHint(track) ?: return null
        return com.lastwave.app.playback.automix.neuralmix.SignatureCompatibility.compare(out, inc)?.score
    }

    fun djBassTie(outgoing: MediaItem, incoming: MediaItem): Double? {
        val out = analyzer.neuralOutgoingSignature(neuralAnalysisKey(outgoing)) ?: return null
        val inc = analyzer.neuralIncomingSignature(neuralAnalysisKey(incoming)) ?: return null
        return com.lastwave.app.playback.automix.neuralmix.SignatureCompatibility.bassTie(out, inc)
    }

    fun setBaseVolume(volume: Float) {
        baseVolume = volume.coerceIn(0f, 1f)
    }

    /** Pause/resume from the transport: a blend holds still instead of finishing unheard. */
    fun setTransportPaused(paused: Boolean) {
        if (transportPaused == paused) return
        transportPaused = paused
        val active = session ?: return
        runCatching {
            if (paused) {
                active.outgoing.pause()
                active.incoming.pause()
            } else {
                active.outgoing.play()
                active.incoming.play()
            }
        }
    }

    fun updateHardwareBypassState(active: Boolean, bitPerfectRequested: Boolean = active) {
        this.bitPerfectRequested = bitPerfectRequested
        hardwareBypass = active
        if (active || (settings.neuralMixEnabled && bitPerfectRequested)) {
            analyzer.cancelNeuralWork()
            endTransition()
            _telemetry.value = idleTelemetry()
        }
    }

    /** Listen Together keeps every listener on the same song edge: no mixing. */
    fun setJamActive(active: Boolean) {
        jamActive = active
        if (active) {
            analyzer.cancelNeuralWork()
            endTransition()
            _telemetry.value = idleTelemetry()
        }
    }

    /**
     * The speed and pitch the user chose for [player], while AutoMix is
     * stretching it for a beat match; null when AutoMix does not own its tempo.
     */
    fun userParametersFor(player: Player): PlaybackParameters? =
        session?.takeIf { it.incoming === player && it.plan.beatLocked }?.userParameters
            ?: tempoOwned?.takeIf { it.first === player }?.second

    fun onTick(tick: Tick) {
        if (session != null) return
        if (!isEnabled || hardwareBypass || jamActive) {
            resetPlan()
            return
        }
        val current = tick.current
        val currentItem = tick.currentItem
        val next = tick.next
        val nextItem = tick.nextItem
        if (current == null || currentItem == null || next == null || nextItem == null || tick.durationMs <= 0L ||
            tick.primary.repeatMode == Player.REPEAT_MODE_ONE || nextItem.mediaId == currentItem.mediaId
        ) {
            resetPlan()
            return
        }
        val neural = settings.neuralMixEnabled
        val outKey = if (neural) neuralAnalysisKey(currentItem) else analysisKey(currentItem)
        val inKey = if (neural) neuralAnalysisKey(nextItem) else analysisKey(nextItem)
        val pair = "$outKey>$inKey"
        if (pair != pairKey) {
            resetPlan()
            pairKey = pair
        }
        val remaining = tick.durationMs - tick.positionMs
        if (!neural && tick.positionMs < tick.durationMs / 4 && remaining > LOOK_AHEAD_MS) return
        requestAnalysis(outKey, current, currentItem)
        requestAnalysis(inKey, next, nextItem, introOnly = neural)
        val outSignature = if (neural) analyzer.neuralOutgoingSignature(outKey) else analyzer.signature(outKey)
        val inSignature = if (neural) analyzer.neuralIncomingSignature(inKey) else analyzer.signature(inKey)
        // Mid-glide after a beatmix the deck runs at the matched tempo, not the user's.
        val userParameters = userParametersFor(tick.primary) ?: tick.primary.playbackParameters
        val inputs = "${outSignature != null}|${inSignature != null}|${tick.durationMs / 1_000}|" +
            "${userParameters.speed}|${userParameters.pitch}" +
            (if (neural) "|${outSignature?.key}|${inSignature?.key}|${outSignature?.vocals != null}|${inSignature?.vocals != null}|${outSignature?.intro != null}|${inSignature?.outro != null}" else "")
        val settled = if (neural) analyzer.isOutroSettled(outKey) && analyzer.isIntroSettled(inKey)
            else analyzer.isSettled(outKey) && analyzer.isSettled(inKey)
        // A cache update can change grids, phrase marks or lyrics under the same
        // storage key. Replan only for changed evidence, not every playback tick.
        val evidenceChanged = neural && (planContext?.outgoingSignature != outSignature ||
            planContext?.incomingSignature != inSignature || planContext?.outgoingDurationMs != tick.durationMs)
        if ((inputs != decisionInputs || evidenceChanged) && (settled || remaining <= DECIDE_BY_REMAINING_MS)) {
            decisionInputs = inputs
            decision = TransitionPlanner.plan(
                PlanInput(
                    outgoing = current,
                    incoming = next,
                    outgoingDurationMs = tick.durationMs,
                    incomingDurationMs = inSignature?.durationMs ?: next.durationMs ?: 0L,
                    outgoingSignature = outSignature,
                    incomingSignature = inSignature,
                    settings = settings,
                    userSpeed = userParameters.speed,
                    userPitch = userParameters.pitch,
                    earliestOutCueMs = if (neural) tick.positionMs + 2_000L else 0L,
                ),
            ).also {
                logDecision(current, next, it)
                if (settings.neuralMixEnabled) Log.i(TAG, "NeuralMix analysis: outgoing=${analyzer.outroStatus(outKey)} incoming=${analyzer.status(inKey, introOnly = true)}")
            }
            planContext = PlanContext(current, next, tick.durationMs, outSignature, inSignature)
            cuedStandbyFor = null
        }
        publishPlan(next)

        val plan = decision as? MixPlan ?: return
        val standby = tick.standby ?: return
        if (standby.currentMediaItem?.mediaId != nextItem.mediaId ||
            standby.currentMediaItem?.let { if (neural) neuralAnalysisKey(it) else analysisKey(it) } != inKey) return
        val startIn = (plan.cueInMs - (if (plan.beatLocked) LOCK_LEAD_MS * plan.tempoRatio else 0f).toLong())
            .coerceAtLeast(0L)
        // Cue the standby while it is still idle so it is buffered at the cue point, not at 0:00.
        if (cuedStandbyFor != pair && !standby.isPlaying) {
            if (abs(standby.currentPosition - startIn) > CUE_TOLERANCE_MS) standby.seekTo(startIn)
            cuedStandbyFor = pair
            // The outgoing deck's kicks are measured ahead of the mix; the
            // incoming one's during the silent lock-in.
            if (plan.beatLocked) armedKicks = deckSink?.invoke(tick.primary)?.kicks?.also { it.enabled = true }
        }
        if (transportPaused || !tick.primary.playWhenReady || standby.playbackState != Player.STATE_READY) return
        if (neural && inSignature != null && standby.duration > 0L && abs(standby.duration - inSignature.durationMs) > 2_000L) {
            // The real decoder disagrees with the analyzed rendition. Do not use
            // its cue/grid; preserve normal playback rather than trim the wrong edit.
            decision = MixBypass("Incoming decoded duration differs from acoustic analysis")
            publishPlan(next)
            return
        }
        val startOutAt = plan.cueOutMs - ((plan.cueInMs - startIn) / plan.tempoRatio).toLong()
        if (tick.positionMs < startOutAt) return
        val runPlan = if (tick.positionMs > plan.cueOutMs + LATE_START_TOLERANCE_MS) {
            if (neural && plan.beatLocked) {
                val later = TransitionPlanner.plan(PlanInput(current, next, tick.durationMs,
                    inSignature?.durationMs ?: next.durationMs ?: 0L, outSignature, inSignature,
                    settings, userParameters.speed, userParameters.pitch,
                    earliestOutCueMs = tick.positionMs + LOCK_LEAD_MS + 500L)) as? MixPlan
                if (later?.beatLocked == true) {
                    decision = later
                    cuedStandbyFor = null
                    publishPlan(next)
                    return // re-cue the standby on the next tick before starting
                }
            }
            latePlan(plan, tick.positionMs) ?: return
        } else {
            plan
        }
        // A beat-locked deck starts where the outgoing song actually is, not where the tick expected it.
        val from = if (runPlan.beatLocked) runPlan.incomingTimeFor(tick.positionMs).coerceAtLeast(0L) else runPlan.cueInMs
        start(tick.primary, standby, runPlan, from)
    }

    /** The user landed inside or past the window (seek, late resolve): a short clean fade from here. */
    private fun latePlan(plan: MixPlan, positionMs: Long): MixPlan? {
        val left = plan.endOutMs - positionMs
        if (left < MIN_LATE_FADE_MS) return null
        val late = MixPlan(
            cueOutMs = positionMs,
            cueInMs = plan.cueInMs,
            overlapMs = minOf(left, LATE_FADE_MS),
            shape = MixShape.EQUAL_POWER,
            style = com.lastwave.app.playback.automix.api.TransitionStyle.PERCEPTUAL_FADE,
            neuralMode = plan.neuralMode,
            neuralScore = plan.neuralScore,
            neuralReason = if (plan.neuralMode) "Late start: shortened conservative fade" else null,
        )
        decision = late
        return late
    }

    private fun start(outgoing: ExoPlayer, incoming: ExoPlayer, requestedPlan: MixPlan, startIn: Long) {
        finishTempoGlide()
        val userParameters = outgoing.playbackParameters
        val outSink = deckSink?.invoke(outgoing)
        val inSink = deckSink?.invoke(incoming)
        val needsEq = requestedPlan.bassSwapAtMs != null || requestedPlan.shape == MixShape.FILTER_FADE
        val needsEcho = requestedPlan.shape == MixShape.ECHO_OUT
        val plan = if (requestedPlan.neuralMode && ((needsEq && (outSink == null || inSink == null)) || (needsEcho && outSink == null))) {
            requestedPlan.copy(shape = MixShape.EQUAL_POWER, bassSwapAtMs = null, bassSwapRampMs = 0L,
                style = if (requestedPlan.beatLocked) requestedPlan.style else com.lastwave.app.playback.automix.api.TransitionStyle.PERCEPTUAL_FADE,
                neuralReason = "Effect taps unavailable; equal-power blend")
        } else requestedPlan
        incoming.volume = 0f
        if (abs(incoming.currentPosition - startIn) > CUE_TOLERANCE_MS) incoming.seekTo(startIn)
        incoming.playbackParameters = if (plan.beatLocked) PlaybackParameters(plan.tempoRatio, 1f) else userParameters
        plan.bassSwapAtMs?.let { swapAt ->
            val rampUs = plan.bassSwapRampMs * 1000
            val swapInUs = plan.incomingTimeFor(swapAt) * 1000
            outSink?.eq?.schedule(bass = EqAutomation(swapAt * 1000, 1f, 0f, rampUs), treble = null)
            // The incoming song enters on its mids: highs open over the first
            // half, the bass arrives on the swap downbeat.
            val trebleOpens = plan.shape == MixShape.BASS_SWAP
            inSink?.eq?.schedule(
                bass = EqAutomation(swapInUs, 0f, 1f, (rampUs * plan.tempoRatio).toLong()),
                treble = if (trebleOpens) {
                    EqAutomation(plan.cueInMs * 1000, 0f, 1f, (swapInUs - plan.cueInMs * 1000).coerceAtLeast(1L))
                } else {
                    null
                },
            )
        }
        if (plan.shape == MixShape.FILTER_FADE) {
            val ramp = plan.overlapMs * 1000L
            outSink?.eq?.schedule(
                bass = EqAutomation(plan.cueOutMs * 1000, 1f, 0f, ramp),
                treble = EqAutomation(plan.cueOutMs * 1000, 1f, 0f, ramp),
            )
            inSink?.eq?.schedule(
                bass = EqAutomation(plan.cueInMs * 1000, 0f, 1f, ramp),
                treble = EqAutomation(plan.cueInMs * 1000, 0f, 1f, ramp),
            )
        }
        if (plan.shape == MixShape.ECHO_OUT) {
            val delayUs = (60_000_000.0 / (plan.bpm ?: 120f)).toLong()
            outSink?.echo?.schedule(plan.cueOutMs * 1000, plan.overlapMs * 1000, delayUs)
        }
        if (plan.beatLocked) {
            outSink?.kicks?.enabled = true
            inSink?.kicks?.enabled = true
        }
        outSink?.level?.enabled = true
        inSink?.level?.enabled = true
        incoming.play()
        val started = Session(
            outgoing, incoming, plan, userParameters,
            outSink, inSink,
            SystemClock.elapsedRealtime(),
        )
        session = started
        _telemetry.update {
            it.copy(
                phase = BlendPhase.BLENDING,
                engine = if (plan.neuralMode) MixEngine.NEURALMIX else MixEngine.AUTOMIX,
                blendProgress = 0f,
                activeTransitionStyle = plan.style,
                spliceStartPositionMs = plan.cueOutMs,
                spliceDurationMs = plan.overlapMs,
                syncedBpm = plan.bpm.takeIf { plan.beatLocked },
                harmonicKeyPair = plan.keyPair,
                isVocalProtected = plan.vocalSafe,
                view = mixView(plan),
                beatClockAligned = false,
                beatLockLost = false,
            )
        }
        Log.i(TAG, "Blend start: ${describe(plan)} incomingAt=${startIn}ms")
        started.job = scope.launch { run(started) }
    }

    private suspend fun run(active: Session) {
        val lock = if (active.plan.beatLocked) PhaseLock(active.plan, active.outgoingTaps?.kicks, active.incomingTaps?.kicks) else null
        val level = LevelGuide(active.outgoingTaps?.level, active.incomingTaps?.level)
        var lastTick = SystemClock.elapsedRealtime()
        var activeElapsed = 0L
        var maxProgress = 0f
        var clockAligned = false
        while (scope.isActive) {
            delay(TICK_MS)
            val now = SystemClock.elapsedRealtime()
            val delta = (now - lastTick).coerceAtLeast(0L)
            lastTick = now
            if (transportPaused) {
                lock?.reset()
                continue
            }
            val outgoing = active.outgoing
            val incoming = active.incoming
            activeElapsed += delta
            val elapsed = if (active.plan.neuralMode) activeElapsed else now - active.startedAtMs
            val outgoingDone = outgoing.playbackState == Player.STATE_ENDED || outgoing.playerError != null
            if (incoming.playerError != null) {
                Log.w(TAG, "Incoming deck failed mid-blend", incoming.playerError)
                endTransition()
                return
            }
            val inPos = incoming.currentPosition
            // Progress follows the incoming deck's own clock: if it stalls
            // buffering, the blend waits instead of fading into silence.
            val rawProgress = ((inPos - active.plan.cueInMs).toFloat() /
                (active.plan.overlapMs * active.plan.tempoRatio)).coerceIn(0f, 1f)
            val progress = if (active.plan.neuralMode) maxOf(maxProgress, rawProgress) else rawProgress
            maxProgress = progress
            lock?.update(outgoing, incoming, progress)
            if (lock?.clockAligned == true) clockAligned = true
            val (outGain, inGain) = MixCurve.gains(progress, active.plan.shape)
            val trim = level.correction(progress, if (outgoingDone) 0f else outGain, inGain)
            outgoing.volume = if (outgoingDone) 0f else (outGain * trim * baseVolume).coerceAtMost(1f)
            incoming.volume = (inGain * trim * baseVolume).coerceAtMost(1f)
            _telemetry.update { it.copy(blendProgress = progress,
                beatClockAligned = active.plan.neuralMode && clockAligned && lock?.lost != true,
                beatLockLost = active.plan.neuralMode && lock?.lost == true) }
            if (!active.handedOver && (progress >= MixCurve.handOverPoint(active.plan.shape) || outgoingDone)) {
                handOver(active)
            }
            // A deck that never starts must not hold the queue forever.
            val overdue = elapsed > active.plan.overlapMs / active.plan.tempoRatio + LOCK_LEAD_MS + WATCHDOG_SLACK_MS
            if (overdue && progress < 1f && active.plan.neuralMode) {
                Log.w(TAG, "NeuralMix transition stalled; recovering playback")
                endTransition()
                reportUnmixedAdvance("Transition interrupted before completion")
                return
            }
            if (progress >= 1f || overdue) break
        }
        complete(active)
    }

    private fun handOver(active: Session) {
        active.handedOver = true
        swapping = true
        try {
            onPerformDeckSwap?.invoke(active.outgoing, active.incoming)
        } catch (error: Exception) {
            Log.e(TAG, "Deck hand-over failed", error)
        } finally {
            swapping = false
        }
    }

    private fun complete(active: Session) {
        if (session !== active) return
        if (!active.handedOver) handOver(active)
        session = null
        stopKickTaps(active)
        silence(active.outgoing)
        active.incoming.volume = baseVolume
        active.outgoingTaps?.eq?.clear()
        active.incomingTaps?.eq?.restore()
        if (active.plan.beatLocked) glideTempo(active.incoming, active.userParameters, active.plan.neuralMode)
        runCatching { onTransitionComplete?.invoke() }
        Log.i(TAG, "Blend complete")
        resetPlan(keepTelemetry = true)
        _telemetry.update { it.copy(phase = BlendPhase.MIX_COMPLETED, blendProgress = 1f) }
        scope.launch {
            delay(COMPLETED_BADGE_MS)
            if (session == null && _telemetry.value.phase == BlendPhase.MIX_COMPLETED) {
                _telemetry.value = idleTelemetry()
            }
        }
    }

    /**
     * Ends whatever AutoMix is doing, right now. Called for every
     * interruption (seek, skip, queue edit, speed, Cast, errors, release): a
     * blend past its hand-over is committed to the new song, one before it is
     * reverted to the old song at full level.
     */
    fun endTransition() {
        // The hand-over itself replays MusicPlayer's transition callbacks.
        if (swapping) return
        finishTempoGlide()
        val active = session
        if (active == null) {
            resetPlan()
            if (_telemetry.value.noMixCompleted) _telemetry.value = idleTelemetry()
            return
        }
        session = null
        active.job?.cancel()
        stopKickTaps(active)
        if (active.handedOver) {
            silence(active.outgoing)
            active.incoming.volume = baseVolume
            if (active.plan.beatLocked) runCatching { active.incoming.playbackParameters = active.userParameters }
            active.outgoingTaps?.eq?.clear()
            active.incomingTaps?.eq?.restore()
            runCatching { onTransitionComplete?.invoke() }
            Log.i(TAG, "Blend interrupted after hand-over: committed")
        } else {
            silence(active.incoming)
            runCatching { active.incoming.playbackParameters = active.userParameters }
            active.outgoing.volume = baseVolume
            active.incomingTaps?.eq?.clear()
            active.outgoingTaps?.eq?.restore()
            Log.i(TAG, "Blend interrupted before hand-over: reverted")
        }
        resetPlan()
    }

    private fun stopKickTaps(active: Session) {
        for (taps in listOfNotNull(active.outgoingTaps, active.incomingTaps)) {
            taps.echo.clear()
            taps.kicks.enabled = false
            taps.level.enabled = false
        }
    }

    private fun silence(deck: ExoPlayer) {
        runCatching {
            deck.volume = 0f
            deck.pause()
        }
    }

    /** Eases the incoming deck from the matched tempo back to the user's speed, too slowly to hear. */
    private fun glideTempo(deck: ExoPlayer, target: PlaybackParameters, neural: Boolean) {
        val from = deck.playbackParameters.speed
        if (abs(from - target.speed) < 0.001f) {
            runCatching { deck.playbackParameters = target }
            return
        }
        tempoOwned = deck to target
        tempoRestore = scope.launch {
            val steps = if (neural) 60 else GLIDE_STEPS
            for (step in 1..steps) {
                delay(GLIDE_STEP_MS)
                val t = step.toFloat() / steps
                val fraction = if (neural) t * t * (3f - 2f * t) else t
                val speed = from + (target.speed - from) * fraction
                runCatching { deck.playbackParameters = PlaybackParameters(speed, target.pitch) }
            }
            tempoOwned = null
        }
    }

    private fun finishTempoGlide() {
        val owned = tempoOwned ?: return
        tempoRestore?.cancel()
        tempoOwned = null
        runCatching { owned.first.playbackParameters = owned.second }
    }

    private fun requestAnalysis(key: String, track: PlayableTrack, item: MediaItem, introOnly: Boolean = false) {
        val settled = when {
            introOnly -> analyzer.isIntroSettled(key)
            settings.neuralMixEnabled -> analyzer.isOutroSettled(key)
            else -> analyzer.isSettled(key)
        }
        if (settled) return
        val input = analysisInput?.invoke(item) ?: return
        when {
            introOnly -> analyzer.requestIntro(key, track, input)
            settings.neuralMixEnabled -> analyzer.requestOutro(key, track, input)
            else -> analyzer.request(key, track, input)
        }
    }

    private fun publishPlan(next: PlayableTrack) {
        if (_telemetry.value.noMixCompleted && selectedEngine() == MixEngine.NEURALMIX) return
        val preview = TrackChromeSummary(
            title = next.title,
            artist = next.artist,
            artworkUrl = next.artworkUrl,
            durationMs = next.durationMs ?: 0L,
        )
        _telemetry.value = when (val current = decision) {
            null -> DeckBlendTelemetry(phase = BlendPhase.PRE_ANALYZING, incomingTrackPreview = preview, engine = selectedEngine())
            is MixBypass -> idleTelemetry().copy(noMixReason = current.reason)
            is MixPlan -> DeckBlendTelemetry(
                phase = BlendPhase.ARMED,
                engine = if (current.neuralMode) MixEngine.NEURALMIX else MixEngine.AUTOMIX,
                activeTransitionStyle = current.style,
                syncedBpm = current.bpm.takeIf { current.beatLocked },
                harmonicKeyPair = current.keyPair,
                spliceStartPositionMs = current.cueOutMs,
                spliceDurationMs = current.overlapMs,
                incomingTrackPreview = preview,
                isVocalProtected = current.vocalSafe,
                view = mixView(current),
            )
        }
    }

    private fun resetPlan(keepTelemetry: Boolean = false) {
        armedKicks?.enabled = false
        armedKicks = null
        pairKey = null
        decision = null
        decisionInputs = null
        cuedStandbyFor = null
        planContext = null
        if (!keepTelemetry && _telemetry.value.phase != BlendPhase.MIX_COMPLETED && !_telemetry.value.noMixCompleted) {
            _telemetry.value = idleTelemetry()
        }
    }

    /** The planned mix as the UI draws it; decks without analysis simply have no waveform. */
    private fun mixView(plan: MixPlan): MixView? {
        val context = planContext ?: return null
        val outro = context.outgoingSignature?.outro
        val intro = context.incomingSignature?.intro
        fun deck(track: PlayableTrack, durationMs: Long, window: WindowAnalysis?) = MixDeckView(
            title = track.title,
            artist = track.artist,
            artworkUrl = track.artworkUrl,
            durationMs = durationMs,
            bpm = window?.grid?.takeIf { it.confidence >= BPM_DISPLAY_CONFIDENCE }?.bpm,
            camelotKey = window?.camelotKey?.takeIf { window.keyConfidence >= KEY_DISPLAY_CONFIDENCE },
            bandsStartMs = window?.startMs ?: 0L,
            bands = window?.bands.orEmpty(),
        )
        return MixView(
            outgoing = deck(context.outgoing, context.outgoingDurationMs, outro),
            incoming = deck(
                context.incoming,
                context.incomingSignature?.durationMs ?: context.incoming.durationMs ?: 0L,
                intro,
            ),
            cueOutMs = plan.cueOutMs,
            cueInMs = plan.cueInMs,
            overlapMs = plan.overlapMs,
            tempoRatio = plan.tempoRatio,
            shape = plan.shape,
            bassSwapAtMs = plan.bassSwapAtMs,
            bassSwapRampMs = plan.bassSwapRampMs,
            downbeatMs = plan.outGrid?.downbeatMs,
            barMs = plan.outGrid?.barMs,
            bars = plan.bars,
            style = plan.style,
            keyPair = plan.keyPair,
            neuralMode = plan.neuralMode,
            neuralScore = plan.neuralScore?.score,
            neuralCoverage = plan.neuralScore?.coverage,
            neuralComponents = plan.neuralScore?.components.orEmpty(),
            neuralReason = plan.neuralReason,
        )
    }

    private fun logDecision(outgoing: PlayableTrack, incoming: PlayableTrack, decision: MixDecision) {
        val detail = when (decision) {
            is MixBypass -> "bypass (${decision.reason})"
            is MixPlan -> describe(decision)
        }
        Log.i(TAG, "Plan '${outgoing.title}' -> '${incoming.title}': $detail")
    }

    private fun describe(plan: MixPlan) =
        "${plan.style} ${plan.shape} out=${plan.cueOutMs}ms in=${plan.cueInMs}ms len=${plan.overlapMs}ms " +
            "tempo=${plan.tempoRatio} bpm=${plan.bpm} keys=${plan.keyPair} bassSwap=${plan.bassSwapAtMs} " +
            "vocalSafe=${plan.vocalSafe} neural=${plan.neuralMode} score=${plan.neuralScore?.score} coverage=${plan.neuralScore?.coverage} reason=${plan.neuralReason}"

    /**
     * Keeps the summed level on a straight line from the outgoing song's own
     * level to the incoming one's, so a quiet intro under a loud outro neither
     * dips nor bumps. Each deck's level is measured live after its EQ and
     * before its volume; the gain curve's prediction (uncorrelated decks) is
     * corrected by at most -3/+2.5 dB, smoothed, and faded out at both ends.
     */
    private class LevelGuide(private val outgoing: LevelMeter?, private val incoming: LevelMeter?) {
        private var smoothed = 1f

        fun correction(progress: Float, outGain: Float, inGain: Float): Float {
            val outPower = outgoing?.power ?: 0.0
            val inPower = incoming?.power ?: 0.0
            val wanted = if (outPower < MIN_POWER || inPower < MIN_POWER) {
                1f
            } else {
                val predicted = outGain * outGain * outPower + inGain * inGain * inPower
                val target = (1 - progress) * outPower + progress * inPower
                val raw = sqrt(target / predicted.coerceAtLeast(MIN_POWER)).toFloat().coerceIn(MIN_TRIM, MAX_TRIM)
                val edge = (minOf(progress, 1 - progress) / EDGE_PROGRESS).coerceIn(0f, 1f)
                val taper = sin(edge * PI.toFloat() / 2).let { it * it }
                1f + (raw - 1f) * taper
            }
            smoothed += (wanted - smoothed) * SMOOTHING
            return smoothed
        }

        private companion object {
            const val MIN_POWER = 1e-7
            const val MIN_TRIM = 0.708f
            const val MAX_TRIM = 1.334f
            const val EDGE_PROGRESS = 0.08f
            const val SMOOTHING = 0.15f
        }
    }

    /**
     * Keeps the incoming deck on the outgoing deck's beat. ExoPlayer positions
     * on both decks follow their own audio clocks, so the gap between the
     * expected and actual incoming position is the audible flam. A large gap
     * is fixed by a seek while the incoming deck is still near silent; the
     * rest by nudging its speed at most 1.5 %.
     *
     * The target is corrected by where each deck's kicks really land in its
     * playback ([KickTap]) relative to its analysed grid, so a fixed offset
     * between the analysis decode and playback (codec priming) cannot flam.
     */
    private class PhaseLock(
        private val plan: MixPlan,
        private val outgoingKicks: KickTap?,
        private val incomingKicks: KickTap?,
    ) {
        private var smoothed = 0.0
        private var samples = 0
        private var seeks = 0
        private var lastSpeed = plan.tempoRatio
        private var givenUp = false
        private var badSinceMs = 0L
        /** How long a seek takes to become audible; learned from the first seek's miss. */
        private var seekLatencyMs = 0.0
        private var measuringSeek = false
        private var correctionMs = 0.0
        private var loggedCorrection = false
        val lost: Boolean get() = givenUp
        val clockAligned: Boolean get() = !givenUp && samples >= SETTLE_SAMPLES && abs(smoothed) <= SEEK_THRESHOLD_MS

        fun reset() {
            samples = 0
        }

        fun update(outgoing: ExoPlayer, incoming: ExoPlayer, progress: Float) {
            if (givenUp || progress >= RELEASE_PROGRESS) {
                setSpeed(incoming, plan.tempoRatio)
                return
            }
            if (!incoming.isPlaying || !outgoing.isPlaying) {
                samples = 0
                return
            }
            updateCorrection()
            val error = incoming.currentPosition - plan.incomingTimeFor(outgoing.currentPosition) - correctionMs
            smoothed = if (samples == 0) error else smoothed * 0.7 + error * 0.3
            if (++samples < SETTLE_SAMPLES) return
            if (measuringSeek) {
                // The outgoing deck kept moving while the seek refilled: that delay shows as a lag.
                measuringSeek = false
                seekLatencyMs = (seekLatencyMs - smoothed / plan.tempoRatio).coerceIn(0.0, MAX_SEEK_LATENCY_MS)
            }
            val now = SystemClock.elapsedRealtime()
            if (abs(smoothed) > SEEK_THRESHOLD_MS && seeks < MAX_SEEKS && progress < SEEK_WINDOW_PROGRESS) {
                seeks++
                samples = 0
                measuringSeek = true
                val target = incoming.currentPosition - smoothed + seekLatencyMs * plan.tempoRatio
                incoming.seekTo(target.toLong().coerceAtLeast(0L))
                return
            }
            if (abs(smoothed) > GIVE_UP_MS) {
                if (badSinceMs == 0L) badSinceMs = now
                if (now - badSinceMs > GIVE_UP_AFTER_MS) {
                    Log.w(TAG, "Beat lock lost (${smoothed.toInt()}ms); continuing scheduled blend without phase corrections")
                    givenUp = true
                }
            } else {
                badSinceMs = 0L
            }
            val correction = if (abs(smoothed) < DEADBAND_MS) 0.0 else (-smoothed / CORRECTION_HORIZON_MS).coerceIn(-MAX_NUDGE, MAX_NUDGE)
            setSpeed(incoming, (plan.tempoRatio * (1.0 + correction)).toFloat())
        }

        /**
         * Incoming target shift: real incoming kicks sit [inOffset] after its
         * grid beats, real outgoing kicks [outOffset] after theirs, so aligning
         * real kicks moves the incoming target by inOffset - outOffset * ratio.
         */
        private fun updateCorrection() {
            val outGrid = plan.outGrid ?: return
            val inGrid = plan.inGrid ?: return
            val inOffset = KickTiming.offsetMs(incomingKicks?.onsetsSince(0L), inGrid) ?: return
            val outOffset = KickTiming.offsetMs(outgoingKicks?.onsetsSince(0L), outGrid) ?: return
            correctionMs = inOffset - outOffset * plan.tempoRatio
            if (!loggedCorrection) {
                loggedCorrection = true
                Log.i(TAG, "Live kick correction ${"%.1f".format(correctionMs)}ms (in=${"%.1f".format(inOffset)} out=${"%.1f".format(outOffset)})")
            }
        }

        private fun setSpeed(incoming: ExoPlayer, speed: Float) {
            if (abs(speed - lastSpeed) < MIN_SPEED_STEP) return
            lastSpeed = speed
            runCatching { incoming.playbackParameters = PlaybackParameters(speed, 1f) }
        }

        private companion object {
            const val SETTLE_SAMPLES = 8
            const val SEEK_THRESHOLD_MS = 25.0
            const val MAX_SEEKS = 3
            const val MAX_SEEK_LATENCY_MS = 400.0
            const val SEEK_WINDOW_PROGRESS = 0.15f
            const val RELEASE_PROGRESS = 0.9f
            const val DEADBAND_MS = 4.0
            const val CORRECTION_HORIZON_MS = 1_500.0
            const val MAX_NUDGE = 0.015
            const val MIN_SPEED_STEP = 0.001f
            const val GIVE_UP_MS = 120.0
            const val GIVE_UP_AFTER_MS = 4_000L
        }
    }

    companion object {
        private const val TAG = "AutoMix"
        private const val TICK_MS = 20L
        /** Analysis starts at 25 % of the song or this close to its end. */
        private const val LOOK_AHEAD_MS = 90_000L
        /** Pending analysis gives way to a safe plan once the song is this close to its end. */
        private const val DECIDE_BY_REMAINING_MS = 35_000L
        /** Beat-locked mixes start the silent incoming deck early to settle the lock. */
        private const val LOCK_LEAD_MS = 3_000L
        private const val CUE_TOLERANCE_MS = 40L
        private const val LATE_START_TOLERANCE_MS = 1_000L
        private const val MIN_LATE_FADE_MS = 2_000L
        private const val LATE_FADE_MS = 6_000L
        private const val WATCHDOG_SLACK_MS = 20_000L
        private const val COMPLETED_BADGE_MS = 1_500L
        private const val GLIDE_STEPS = 40
        private const val GLIDE_STEP_MS = 100L
        private const val BPM_DISPLAY_CONFIDENCE = 0.6f
        private const val KEY_DISPLAY_CONFIDENCE = 0.5f

        /** One stream, one analysis: the cache key the player itself uses, else the media id. */
        fun analysisKey(item: MediaItem): String = item.localConfiguration?.customCacheKey ?: item.mediaId

        /** NeuralMix does not trust a song-title key for distinct local recordings. */
        fun neuralAnalysisKey(item: MediaItem): String {
            val config = item.localConfiguration
            val uri = config?.uri
            val file = if (uri?.scheme == "file") uri.path?.let { java.io.File(it) } else null
            return com.lastwave.app.playback.automix.neuralmix.NeuralSourceIdentity.key(
                uri?.scheme, config?.customCacheKey, uri?.toString(), item.mediaId,
                file?.length(), file?.lastModified())
        }
    }
}
