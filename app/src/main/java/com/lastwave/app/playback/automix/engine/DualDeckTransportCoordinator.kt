package com.lastwave.app.playback.automix.engine

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.automix.analysis.AcousticSignatureExtractor
import com.lastwave.app.playback.automix.analysis.AcousticSignature
import com.lastwave.app.playback.automix.analysis.AnalysisInput
import com.lastwave.app.playback.automix.analysis.WindowAnalysis
import com.lastwave.app.playback.automix.api.AutoMixPreferences
import com.lastwave.app.playback.automix.api.AutoMixSettings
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
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import com.lastwave.app.playback.neuralfuse.*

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
        val fusion: Boolean,
    ) {
        var pausedAtMs = 0L
        var pausedTotalMs = 0L
        var handedOver = false
        val outgoingMediaId = outgoing.currentMediaItem?.mediaId
        val incomingMediaId = incoming.currentMediaItem?.mediaId
        var incomingAdvanced = false
        var lastIncomingPosition = incoming.currentPosition
        var lastIncomingAdvanceAt = startedAtMs
        var continuityRecovering = false
        var rhythmDeck: RhythmDeck? = null
        var bridgePlacement: BridgePlacement? = null
        var rhythmRearmed = false
        var bridgeCancelled: String? = null
        var rhythmEverRendered = false
        var rhythmPeak = 0f
        var rhythmPeaks: List<Int> = emptyList()
        var job: Job? = null
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val _telemetry = MutableStateFlow(DeckBlendTelemetry.IDLE)
    val telemetry: StateFlow<DeckBlendTelemetry> = _telemetry.asStateFlow()

    private var settings = AutoMixSettings()
    val isEnabled: Boolean get() = settings.transitionsEnabled
    val isFusionEnabled: Boolean get() = settings.fusionEnabled
    private var requestedBitPerfect = false
    private var hardwareBypass = false
    private var jamActive = false
    private var transportPaused = false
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
    var fusionDeckSink: ((ExoPlayer) -> DeckTaps?)? = null
    private fun taps(deck: ExoPlayer, fusion: Boolean = settings.fusionEnabled): DeckTaps? =
        if (fusion) fusionDeckSink?.invoke(deck) else deckSink?.invoke(deck)

    private var pairKey: String? = null
    private var rhythmPreparationReported = false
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
                val modeChanged = latest.fusionEnabled != settings.fusionEnabled ||
                    latest.fusionGeneratedBeats != settings.fusionGeneratedBeats
                settings = latest
                if (!latest.transitionsEnabled || modeChanged) endTransition()
                else if (changed && session == null) resetPlan()
            }
        }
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
                active.pausedAtMs = SystemClock.elapsedRealtime()
                active.outgoing.pause()
                active.incoming.pause()
            } else {
                if (active.pausedAtMs > 0L) active.pausedTotalMs += SystemClock.elapsedRealtime() - active.pausedAtMs
                active.pausedAtMs = 0L
                active.lastIncomingAdvanceAt = SystemClock.elapsedRealtime()
                active.outgoing.play()
                active.incoming.play()
            }
        }
    }

    fun updateHardwareBypassState(active: Boolean, requested: Boolean = active) {
        hardwareBypass = active
        requestedBitPerfect = requested
        if (active || (settings.fusionEnabled && requested)) endTransition()
    }

    /** Listen Together keeps every listener on the same song edge: no mixing. */
    fun setJamActive(active: Boolean) {
        jamActive = active
        if (active) endTransition()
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
        if (!isEnabled || hardwareBypass || (settings.fusionEnabled && requestedBitPerfect) || jamActive) {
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
        val outKey = if (settings.fusionEnabled) fusionKey(currentItem) + ":out" else analysisKey(currentItem)
        val inKey = if (settings.fusionEnabled) fusionKey(nextItem) + ":in" else analysisKey(nextItem)
        val pair = "$outKey>$inKey"
        if (pair != pairKey) {
            resetPlan()
            pairKey = pair
        }
        val remaining = tick.durationMs - tick.positionMs
        if (!settings.fusionEnabled && tick.positionMs < tick.durationMs / 4 && remaining > LOOK_AHEAD_MS) return

        if (settings.fusionEnabled) {
            // Prepare destination material first, then measure the outgoing ending.
            analysisInput?.invoke(nextItem)?.let { analyzer.requestFusionEdge(inKey, next, it, false, next.durationMs ?: 0L, settings.fusionGeneratedBeats) }
            analysisInput?.invoke(currentItem)?.let { analyzer.requestFusionEdge(outKey, current, it, true, tick.durationMs) }
        } else {
            requestAnalysis(outKey, current, currentItem)
            requestAnalysis(inKey, next, nextItem)
        }
        val outSignature = if (settings.fusionEnabled) analyzer.fusionSignature(outKey) else analyzer.signature(outKey)
        val inSignature = if (settings.fusionEnabled) analyzer.fusionSignature(inKey) else analyzer.signature(inKey)
        // Mid-glide after a beatmix the deck runs at the matched tempo, not the user's.
        val userParameters = userParametersFor(tick.primary) ?: tick.primary.playbackParameters
        val actualIncomingDuration = tick.standby?.takeIf { it.currentMediaItem?.localConfiguration == nextItem.localConfiguration }?.duration?.takeIf { it > 0L }
        val inputs = (if (settings.fusionEnabled) "${outSignature?.hashCode()}|${inSignature?.hashCode()}|" else "${outSignature != null}|${inSignature != null}|") + "${tick.durationMs / 1_000}|" +
            "${userParameters.speed}|${userParameters.pitch}|${if (settings.fusionEnabled) actualIncomingDuration else null}"
        val settled = if (settings.fusionEnabled) analyzer.fusionSettled(outKey) && analyzer.fusionSettled(inKey)
            else analyzer.isSettled(outKey) && analyzer.isSettled(inKey)
        if (inputs != decisionInputs && (settled || remaining <= DECIDE_BY_REMAINING_MS)) {
            decisionInputs = inputs
            val input = PlanInput(
                    outgoing = current,
                    incoming = next,
                    outgoingDurationMs = tick.durationMs,
                    incomingDurationMs = if (settings.fusionEnabled) actualIncomingDuration ?: inSignature?.durationMs ?: next.durationMs ?: 0L
                    else inSignature?.durationMs ?: next.durationMs ?: 0L,
                    outgoingSignature = outSignature,
                    incomingSignature = inSignature,
                    settings = settings,
                    userSpeed = userParameters.speed,
                    userPitch = userParameters.pitch,
                )
            decision = (if (settings.fusionEnabled) com.lastwave.app.playback.neuralfuse.FusionPlanner.plan(input)
                else TransitionPlanner.plan(input)).also { logDecision(current, next, it) }
            planContext = PlanContext(current, next, tick.durationMs, outSignature, inSignature)
            cuedStandbyFor = null
        }
        publishPlan(next)
        if (settings.fusionEnabled) _telemetry.update { it.copy(outgoingAnalysis = analyzer.fusionStatus(outKey), incomingAnalysis = analyzer.fusionStatus(inKey)) }

        if (settings.fusionEnabled) {
            val bridge = analyzer.fusionBridge(inKey)
            val preparation = when {
                !settings.fusionGeneratedBeats -> "Neural bridge disabled"
                bridge != null -> "Incoming source material ready · awaiting transition"
                else -> "Neural bridge: ${analyzer.fusionStatus(inKey)}"
            }
            _telemetry.update { it.copy(rhythmStatus = preparation) }
            if (!rhythmPreparationReported && bridge != null && settings.fusionGeneratedBeats) {
                rhythmPreparationReported = true
                Log.i(TAG, "NeuralFuse incoming bridge prepared: remainingMs=$remaining")
            }
        }
        val plan = decision as? MixPlan ?: return
        val standby = tick.standby ?: return
        val standbyItem = standby.currentMediaItem ?: return
        if (standbyItem.mediaId != nextItem.mediaId) return
        if (settings.fusionEnabled && fusionKey(standbyItem) != fusionKey(nextItem)) return
        val startIn = (plan.cueInMs - (if (plan.beatLocked) LOCK_LEAD_MS * plan.tempoRatio else 0f).toLong())
            .coerceAtLeast(0L)
        // Cue the standby while it is still idle so it is buffered at the cue point, not at 0:00.
        if (cuedStandbyFor != pair && !standby.isPlaying) {
            val needsSeek = abs(standby.currentPosition - startIn) > CUE_TOLERANCE_MS
            if (needsSeek) standby.seekTo(startIn)
            cuedStandbyFor = pair
            // The outgoing deck's kicks are measured ahead of the mix; the
            // incoming one's during the silent lock-in.
            if (plan.beatLocked) armedKicks = taps(tick.primary)?.kicks?.also { it.enabled = true }
            if (settings.fusionEnabled && needsSeek) return // wait for the post-seek readiness on a later tick
        }
        if (transportPaused || !tick.primary.playWhenReady || standby.playbackState != Player.STATE_READY) return
        if (settings.fusionEnabled && (!tick.primary.isPlaying || standby.playerError != null ||
            (standby.totalBufferedDuration < 500L && standby.duration - standby.bufferedPosition > 100L))) return
        val startOutAt = plan.cueOutMs - ((plan.cueInMs - startIn) / plan.tempoRatio).toLong()
        if (tick.positionMs < startOutAt) return
        var runPlan = if (tick.positionMs > plan.cueOutMs + LATE_START_TOLERANCE_MS) {
            latePlan(plan, tick.positionMs, tick.durationMs) ?: return
        } else {
            plan
        }
        // No EQ-capable processed sink: do not advertise or execute a bass swap.
        if (settings.fusionEnabled && runPlan.bassSwapAtMs != null &&
            (taps(tick.primary) == null || taps(standby) == null)) {
            runPlan = runPlan.copy(shape = MixShape.CINEMATIC, bassSwapAtMs = null,
                bassSwapRampMs = 0L, style = if (runPlan.beatLocked) runPlan.style
                else com.lastwave.app.playback.automix.api.TransitionStyle.PERCEPTUAL_FADE)
        }
        if (settings.fusionEnabled && runPlan.echoDelayUs != null && taps(tick.primary) == null)
            runPlan = runPlan.copy(echoDelayUs = null)
        // A beat-locked deck starts where the outgoing song actually is, not where the tick expected it.
        val from = if (runPlan.beatLocked) runPlan.incomingTimeFor(tick.positionMs).coerceAtLeast(0L) else runPlan.cueInMs
        if (settings.fusionEnabled) {
            // Never seek and start in the same tick. In a late beat cue, do not chase a moving target.
            if (runPlan.beatLocked && abs(standby.currentPosition - from) > 100L) {
                runPlan = latePlan(runPlan, tick.positionMs, tick.durationMs) ?: return
                if (tick.positionMs < runPlan.cueOutMs) return
            }
            if (!runPlan.beatLocked && abs(standby.currentPosition - runPlan.cueInMs) > CUE_TOLERANCE_MS) {
                standby.seekTo(runPlan.cueInMs)
                return
            }
            val outgoingHasRhythm = analyzer.fusionHasRhythmIn(outKey,runPlan.cueOutMs,runPlan.endOutMs) ||
                outSignature?.outro?.grid?.let { it.confidence >= .60f } == true
            val outValid = outSignature?.let { abs(it.durationMs-tick.durationMs)<=1500L } == true
            val inValid = inSignature?.let { standby.duration > 0 && abs(it.durationMs-standby.duration)<=1500L } == true
            val bridge = analyzer.fusionBridge(inKey).takeIf { settings.fusionGeneratedBeats && inValid && outValid }
            val safeTiming = if (runPlan.beatLocked) abs(standby.currentPosition-from)<=40L
                else abs(standby.currentPosition-runPlan.cueInMs)<=40L && abs(tick.positionMs-runPlan.cueOutMs)<=120L
            val placement = IncomingBridgePolicy.choose(runPlan,bridge,outgoingHasRhythm,
                taps(tick.primary)!=null,taps(standby)!=null,
                FusionPlanner.rhythmHarmonyAllowed(outSignature?.outro,inSignature?.intro),
                { a,b -> inSignature?.hasVocalsBetween(a,b) }, { a,b -> outSignature?.hasVocalsBetween(a,b) },
                { a,b -> inSignature?.hasVocalsBetween(a,b) },safeTiming)
            Log.i(TAG,"NeuralFuse incoming bridge: ready=${bridge!=null} placement=${placement?.mode} deck=${placement?.deck}")
            start(tick.primary, standby, runPlan, standby.currentPosition, placement,
                if (!settings.fusionGeneratedBeats) "Neural bridge disabled" else if (bridge==null) "Incoming source material unavailable" else "No safe incoming fragment for this cue")
        } else start(tick.primary, standby, runPlan, from)
    }

    /** The user landed inside or past the window (seek, late resolve): a short clean fade from here. */
    private fun latePlan(plan: MixPlan, positionMs: Long, durationMs: Long): MixPlan? {
        val cue = if (settings.fusionEnabled) maxOf(positionMs, durationMs - LATE_FADE_MS) else positionMs
        val left = (if (settings.fusionEnabled) durationMs else plan.endOutMs) - cue
        if (left < MIN_LATE_FADE_MS) return null
        val late = MixPlan(
            cueOutMs = cue,
            cueInMs = if (settings.fusionEnabled) 0L else plan.cueInMs,
            overlapMs = minOf(left, LATE_FADE_MS),
            shape = if (settings.fusionEnabled) MixShape.CINEMATIC else MixShape.EQUAL_POWER,
            style = com.lastwave.app.playback.automix.api.TransitionStyle.PERCEPTUAL_FADE,
        )
        decision = late
        return late
    }

    private fun start(outgoing: ExoPlayer, incoming: ExoPlayer, plan: MixPlan, startIn: Long,
                      placement: BridgePlacement? = null, rhythmReason: String? = null) {
        finishTempoGlide()
        val userParameters = outgoing.playbackParameters
        val outSink = taps(outgoing)
        val inSink = taps(incoming)
        incoming.volume = 0f
        if (!settings.fusionEnabled && abs(incoming.currentPosition - startIn) > CUE_TOLERANCE_MS) incoming.seekTo(startIn)
        incoming.playbackParameters = if (plan.beatLocked) PlaybackParameters(plan.tempoRatio, 1f) else userParameters
        plan.bassSwapAtMs?.let { swapAt ->
            val rampUs = plan.bassSwapRampMs * 1000
            val swapInUs = plan.incomingTimeFor(swapAt) * 1000
            outSink?.eq?.schedule(bass = EqAutomation(swapAt * 1000, 1f, 0f, rampUs), treble = null,
                bassCutHz = if (settings.fusionEnabled && plan.style == com.lastwave.app.playback.automix.api.TransitionStyle.SPECTRAL_SWEEP) 1200.0 else 150.0)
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
        plan.echoDelayUs?.let { outSink?.echo?.schedule(plan.cueOutMs * 1000, plan.overlapMs * 1000, it) }
        val rhythmTap = when(placement?.deck) { RhythmDeck.OUTGOING -> outSink; RhythmDeck.INCOMING -> inSink; null -> null }
        val rhythmScheduled = placement != null && rhythmTap?.rhythm?.scheduleBridge(placement) == true
        val rhythmStatus = if (rhythmScheduled) "${placement!!.mode.label} · ${placement.deck.name.lowercase()} deck armed"
            else if (placement != null) "Neural bridge buffer or timing rejected" else rhythmReason
        if (settings.fusionEnabled) Log.i(TAG,"NeuralFuse rhythm: $rhythmStatus")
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
            SystemClock.elapsedRealtime(), settings.fusionEnabled,
        )
        started.rhythmDeck = if (rhythmScheduled) placement?.deck else null
        started.bridgePlacement = placement.takeIf { rhythmScheduled }
        session = started
        _telemetry.update {
            it.copy(
                phase = BlendPhase.BLENDING,
                fusion = started.fusion,
                outgoingGain = outgoing.volume, incomingGain = incoming.volume,
                rhythmPrepared = rhythmScheduled, rhythmRendered = false,
                rhythmStatus = rhythmStatus, rhythmKind = placement?.mode?.label?.takeIf { rhythmScheduled },
                rhythmPeak = 0f, rhythmActive = false,
                beatSyncLost = false, effectsAvailable = (plan.bassSwapAtMs != null && outSink != null && inSink != null) || (plan.echoDelayUs != null && outSink != null),
                blendProgress = 0f,
                activeTransitionStyle = plan.style,
                spliceStartPositionMs = plan.cueOutMs,
                spliceDurationMs = plan.overlapMs,
                syncedBpm = plan.bpm,
                harmonicKeyPair = plan.keyPair,
                isVocalProtected = plan.vocalSafe,
                view = mixView(plan),
            )
        }
        Log.i(TAG, "Blend start: ${describe(plan)} incomingAt=${startIn}ms")
        started.job = scope.launch { run(started) }
    }

    private suspend fun run(active: Session) {
        val lock = if (active.plan.beatLocked) PhaseLock(active.plan, active.outgoingTaps?.kicks, active.incomingTaps?.kicks, allowSeeks = !active.fusion) else null
        val level = LevelGuide(active.outgoingTaps?.level, active.incomingTaps?.level)
        while (scope.isActive) {
            delay(TICK_MS)
            if (transportPaused) {
                lock?.reset()
                continue
            }
            val outgoing = active.outgoing
            val incoming = active.incoming
            val elapsed = SystemClock.elapsedRealtime() - active.startedAtMs - active.pausedTotalMs
            val outgoingDone = outgoing.playbackState == Player.STATE_ENDED || outgoing.playerError != null ||
                (active.fusion && active.handedOver && outgoing.currentMediaItem?.mediaId != active.outgoingMediaId)
            if (incoming.playerError != null) {
                Log.w(TAG, "Incoming deck failed mid-blend", incoming.playerError)
                endTransition()
                return
            }
            val inPos = incoming.currentPosition
            if (active.fusion) {
                if (incoming.currentMediaItem?.mediaId != active.incomingMediaId ||
                    (!active.handedOver && outgoing.currentMediaItem?.mediaId != active.outgoingMediaId)) {
                    endTransition()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (inPos > active.lastIncomingPosition) {
                    active.incomingAdvanced = true
                    active.lastIncomingAdvanceAt = now
                }
                active.lastIncomingPosition = inPos
                val advancing = incoming.isPlaying && active.incomingAdvanced && now - active.lastIncomingAdvanceAt <= 350L
                val stalledTooLong = elapsed > active.plan.overlapMs + LOCK_LEAD_MS + WATCHDOG_SLACK_MS
                when (com.lastwave.app.playback.neuralfuse.ContinuityPolicy.action(advancing, outgoingDone, active.handedOver, stalledTooLong)) {
                    com.lastwave.app.playback.neuralfuse.ContinuityAction.HOLD_OUTGOING -> {
                        outgoing.volume = baseVolume
                        incoming.volume = 0f
                        if (!active.continuityRecovering && now - active.lastIncomingAdvanceAt > 350L) {
                            active.outgoingTaps?.eq?.restore()
                            active.incomingTaps?.eq?.restore()
                            active.outgoingTaps?.echo?.clear()
                            active.incomingTaps?.rhythm?.clear(); active.outgoingTaps?.rhythm?.clear()
                            active.continuityRecovering = true
                        }
                        _telemetry.update { it.copy(outgoingGain = baseVolume, incomingGain = 0f, continuityStatus = "Waiting for incoming playback", effectsAvailable = it.effectsAvailable && !active.continuityRecovering,
                            rhythmRendered = false, rhythmActive = false, rhythmStatus = if (active.continuityRecovering && active.rhythmDeck != null) "Rhythm cancelled by buffering" else it.rhythmStatus) }
                        continue
                    }
                    com.lastwave.app.playback.neuralfuse.ContinuityAction.ABORT -> { endTransition(); return }
                    com.lastwave.app.playback.neuralfuse.ContinuityAction.FINISH -> {
                        // End-of-track escape: never leave the surviving deck at partial gain.
                        complete(active)
                        return
                    }
                    com.lastwave.app.playback.neuralfuse.ContinuityAction.WAIT_INCOMING -> {
                        incoming.volume = baseVolume
                        outgoing.volume = 0f
                        _telemetry.update { it.copy(outgoingGain = 0f, incomingGain = baseVolume, continuityStatus = "Incoming buffering") }
                        continue
                    }
                    com.lastwave.app.playback.neuralfuse.ContinuityAction.MIX -> Unit
                }
            }
            // Progress follows the incoming deck's own clock: if it stalls
            // buffering, the blend waits instead of fading into silence.
            val progress = ((inPos - active.plan.cueInMs).toFloat() /
                (active.plan.overlapMs * active.plan.tempoRatio)).coerceIn(0f, 1f)
            if (!active.continuityRecovering) lock?.update(outgoing, incoming, progress)
            val routesAvailable = !active.fusion || (taps(incoming, true) != null && taps(outgoing, true) != null)
            val rhythmTap = when(active.rhythmDeck) { RhythmDeck.OUTGOING -> active.outgoingTaps; RhythmDeck.INCOMING -> active.incomingTaps; null -> null }
            val rhythmRoute = when(active.rhythmDeck) { RhythmDeck.OUTGOING -> taps(outgoing,true)!=null; RhythmDeck.INCOMING -> taps(incoming,true)!=null; null -> false }
            val choice = active.bridgePlacement
            val rhythmPosition = if (active.rhythmDeck == RhythmDeck.OUTGOING) outgoing.currentPosition else inPos
            // Outgoing preview follows a predicted incoming clock. Cancel, rather than
            // silently pretending an independent sink is sample-synchronized.
            val pairDrift = choice?.monitorPair == true && elapsed > 800 &&
                abs(inPos-active.plan.incomingTimeFor(outgoing.currentPosition)) > 100L
            if (active.fusion && choice != null && active.bridgeCancelled == null) {
                active.bridgeCancelled = when {
                    !rhythmRoute -> "processed route unavailable"
                    active.continuityRecovering -> "buffer recovery"
                    pairDrift -> "incoming preview timing drift"
                    choice.mode == BridgeMode.RHYTHM && active.plan.beatLocked && lock?.lost == true -> "beat synchronization lost"
                    else -> null
                }
                if (active.bridgeCancelled != null) {
                    if (rhythmRoute && !active.continuityRecovering) rhythmTap?.rhythm?.fadeOut()
                    else rhythmTap?.rhythm?.clear()
                    active.rhythmRearmed = true
                }
            }
            val cancelled = active.bridgeCancelled != null
            // A sink can flush once during initial startup. Rearm only the same immutable
            // session, before its window is mostly over; never resurrect a cancelled mix.
            if (active.fusion && !cancelled && choice != null && !active.rhythmEverRendered && !active.rhythmRearmed &&
                rhythmTap?.rhythm?.armed == false && rhythmPosition < choice.endMs-1500) {
                active.rhythmRearmed = true
                rhythmTap?.rhythm?.scheduleBridge(choice)
            }
            val rhythmRendered = rhythmTap?.rhythm?.rendered == true
            if (rhythmRendered) {
                active.rhythmEverRendered = true
                active.rhythmPeak = maxOf(active.rhythmPeak,rhythmTap?.rhythm?.peak ?: 0f)
                active.rhythmPeaks = rhythmTap?.rhythm?.peakBins().orEmpty()
            }
            val rhythmActive = rhythmRendered && !cancelled && choice != null && rhythmPosition in choice.startMs until choice.endMs
            if (active.fusion && !routesAvailable) {
                active.outgoingTaps?.eq?.clear(); active.incomingTaps?.eq?.clear()
                active.outgoingTaps?.echo?.clear()
            }
            val (outGain, inGain) = MixCurve.gains(progress, if (active.continuityRecovering) MixShape.CINEMATIC else active.plan.shape)
            val correction = level.correction(progress, if (outgoingDone) 0f else outGain, inGain)
            // No shared output limiter on this backend. Conservative commanded sum only.
            val trim = if (active.fusion) minOf(correction, 1f / (outGain + inGain).coerceAtLeast(1f)) else correction
            outgoing.volume = if (outgoingDone) 0f else (outGain * trim * baseVolume).coerceAtMost(1f)
            incoming.volume = (inGain * trim * baseVolume).coerceAtMost(1f)
            _telemetry.update { it.copy(blendProgress = progress,
                outgoingGain = if (active.fusion) outgoing.volume else null,
                incomingGain = if (active.fusion) incoming.volume else null,
                beatSyncLost = active.fusion && lock?.lost == true,
                continuityStatus = if (active.fusion) if (active.continuityRecovering) "Recovered · simple fade" else "Incoming playback advancing" else null,
                rhythmRendered = active.fusion && active.rhythmEverRendered,
                rhythmActive = active.fusion && rhythmActive,
                rhythmPeak = active.rhythmPeak, rhythmPeaks = active.rhythmPeaks,
                rhythmStatus = when {
                    rhythmActive -> "${it.rhythmKind} · PCM rendered"
                    choice != null && cancelled -> "Neural bridge stopped: ${active.bridgeCancelled}"
                    choice != null && rhythmPosition >= choice.endMs -> if (active.rhythmEverRendered) "Rhythm window complete" else "Rhythm window ended without rendered samples"
                    choice != null && rhythmTap?.rhythm?.armed != true -> "Rhythm cancelled or sink flushed"
                    else -> it.rhythmStatus
                },
                effectsAvailable = it.effectsAvailable && routesAvailable) }
            if (!active.handedOver && (progress >= (if (active.fusion) .85f else MixCurve.handOverPoint(active.plan.shape)) || outgoingDone)) {
                handOver(active)
            }
            // A deck that never starts must not hold the queue forever.
            val overdue = elapsed > active.plan.overlapMs / active.plan.tempoRatio + LOCK_LEAD_MS + WATCHDOG_SLACK_MS
            if (active.fusion && overdue && progress < 1f && !active.handedOver && !outgoingDone) {
                endTransition()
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
        val finalRhythm = when(active.rhythmDeck) { RhythmDeck.OUTGOING -> active.outgoingTaps?.rhythm; RhythmDeck.INCOMING -> active.incomingTaps?.rhythm; null -> null }
        if (finalRhythm?.rendered == true) {
            active.rhythmEverRendered = true
            active.rhythmPeak = maxOf(active.rhythmPeak,finalRhythm.peak)
            active.rhythmPeaks = finalRhythm.peakBins()
        }
        stopKickTaps(active)
        silence(active.outgoing)
        active.incoming.volume = baseVolume
        active.outgoingTaps?.eq?.clear()
        active.incomingTaps?.eq?.restore()
        if (active.plan.beatLocked) glideTempo(active.incoming, active.userParameters)
        runCatching { onTransitionComplete?.invoke() }
        Log.i(TAG, "Blend complete")
        if (active.fusion) Log.i(TAG,"NeuralFuse rhythm result: rendered=${active.rhythmEverRendered} peak=${active.rhythmPeak}")
        resetPlan(keepTelemetry = true)
        _telemetry.update { it.copy(phase = BlendPhase.MIX_COMPLETED, blendProgress = 1f,
            outgoingGain = 0f, incomingGain = baseVolume, effectsAvailable = false, rhythmPrepared = false,
            rhythmRendered = active.rhythmEverRendered, rhythmActive = false, rhythmPeak = active.rhythmPeak, rhythmPeaks = active.rhythmPeaks,
            rhythmStatus = if (active.rhythmEverRendered) "Rhythm PCM rendered during transition" else if (active.rhythmDeck != null) "Rhythm armed but no samples confirmed" else it.rhythmStatus) }
        scope.launch {
            delay(COMPLETED_BADGE_MS)
            if (session == null && _telemetry.value.phase == BlendPhase.MIX_COMPLETED) {
                _telemetry.value = DeckBlendTelemetry.IDLE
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
            taps.kicks.enabled = false
            taps.level.enabled = false
            taps.echo.clear()
            taps.rhythm.clear()
        }
    }

    private fun silence(deck: ExoPlayer) {
        runCatching {
            deck.volume = 0f
            deck.pause()
        }
    }

    /** Eases the incoming deck from the matched tempo back to the user's speed, too slowly to hear. */
    private fun glideTempo(deck: ExoPlayer, target: PlaybackParameters) {
        val from = deck.playbackParameters.speed
        if (abs(from - target.speed) < 0.001f) {
            runCatching { deck.playbackParameters = target }
            return
        }
        tempoOwned = deck to target
        tempoRestore = scope.launch {
            for (step in 1..GLIDE_STEPS) {
                delay(GLIDE_STEP_MS)
                val fraction = step.toFloat() / GLIDE_STEPS
                val eased = if (settings.fusionEnabled) fraction * fraction * (3f - 2f * fraction) else fraction
                val speed = from + (target.speed - from) * eased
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

    private fun requestAnalysis(key: String, track: PlayableTrack, item: MediaItem) {
        if (analyzer.isSettled(key)) return
        val input = analysisInput?.invoke(item) ?: return
        analyzer.request(key, track, input)
    }

    private fun publishPlan(next: PlayableTrack) {
        val preview = TrackChromeSummary(
            title = next.title,
            artist = next.artist,
            artworkUrl = next.artworkUrl,
            durationMs = next.durationMs ?: 0L,
        )
        _telemetry.value = when (val current = decision) {
            null -> DeckBlendTelemetry(phase = BlendPhase.PRE_ANALYZING, incomingTrackPreview = preview, fusion = settings.fusionEnabled)
            is MixBypass -> DeckBlendTelemetry.IDLE
            is MixPlan -> DeckBlendTelemetry(
                phase = BlendPhase.ARMED,
                fusion = settings.fusionEnabled,
                activeTransitionStyle = current.style,
                syncedBpm = current.bpm,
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
        if (pairKey != null) analyzer.resetFusion()
        pairKey = null
        rhythmPreparationReported = false
        decision = null
        decisionInputs = null
        cuedStandbyFor = null
        planContext = null
        if (!keepTelemetry && (_telemetry.value.phase != BlendPhase.MIX_COMPLETED || _telemetry.value.fusion)) {
            _telemetry.value = DeckBlendTelemetry.IDLE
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
            echoDelayUs = plan.echoDelayUs,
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
            "vocalSafe=${plan.vocalSafe}"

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
        private val allowSeeks: Boolean = true,
    ) {
        private var smoothed = 0.0
        private var samples = 0
        private var seeks = 0
        private var lastSpeed = plan.tempoRatio
        private var givenUp = false
        val lost: Boolean get() = givenUp
        private var badSinceMs = 0L
        /** How long a seek takes to become audible; learned from the first seek's miss. */
        private var seekLatencyMs = 0.0
        private var measuringSeek = false
        private var correctionMs = 0.0
        private var loggedCorrection = false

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
            if (allowSeeks && abs(smoothed) > SEEK_THRESHOLD_MS && seeks < MAX_SEEKS && progress < SEEK_WINDOW_PROGRESS) {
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
                    Log.w(TAG, "Beat lock lost (${smoothed.toInt()}ms); continuing as a plain fade")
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
        private fun fusionKey(item: MediaItem): String =
            "${item.mediaId}\u0000${analysisKey(item)}\u0000${item.localConfiguration?.uri}"
    }
}
