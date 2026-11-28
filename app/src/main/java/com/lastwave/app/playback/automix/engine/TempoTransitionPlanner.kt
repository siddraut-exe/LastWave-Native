package com.lastwave.app.playback.automix.engine

import com.lastwave.app.playback.automix.analysis.BeatGrid
import com.lastwave.app.playback.automix.api.MixShape
import com.lastwave.app.playback.automix.api.NeuralTransitionStyle
import com.lastwave.app.playback.automix.api.TransitionStyle
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToLong

/** NeuralMix-only execution. Selection and live beat-lock confidence are deliberately separate. */
object TempoTransitionPlanner {
    private const val MIN_CONFIDENCE = 0.6f
    private const val MAX_STRETCH = 0.08f
    private fun reliable(grid: BeatGrid?): BeatGrid? = grid?.takeIf {
        it.bpm.isFinite() && it.bpm > 0f && it.confidence.isFinite() && it.confidence >= MIN_CONFIDENCE &&
            it.downbeatMs.isFinite() && it.barConfidence.isFinite()
    }
    private fun atOrAfter(grid: BeatGrid, ms: Double, bar: Boolean): Double {
        val step = if (bar) grid.barMs else grid.beatMs
        return grid.downbeatMs + ceil((ms - grid.downbeatMs) / step - 1e-9) * step
    }
    private fun atOrBefore(grid: BeatGrid, ms: Double, bar: Boolean): Double {
        val step = if (bar) grid.barMs else grid.beatMs
        return grid.downbeatMs + floor((ms - grid.downbeatMs) / step + 1e-9) * step
    }
    fun plan(input: PlanInput): MixDecision {
        val out = input.outgoingSignature?.outro
        val inc = input.incomingSignature?.intro
        val outGrid = reliable(out?.grid)
        val inGrid = reliable(inc?.grid)
        if ((out != null && out.audibleStartMs == null) || (inc != null && inc.audibleStartMs == null))
            return MixBypass("Analyzed edge has no audible audio")
        val preferred = input.settings.neuralStyle
        val maxBeats = input.settings.neuralBlendBeats.takeIf { it in listOf(8, 16, 32, 64) } ?: 32
        val ratio = if (outGrid != null && inGrid != null) outGrid.bpm / inGrid.bpm else 1f
        val delta = if (outGrid != null && inGrid != null) abs(outGrid.bpm - inGrid.bpm) else Float.POSITIVE_INFINITY
        val duration = input.outgoingDurationMs
        val outEnd = minOf(duration, out?.audibleEndMs ?: duration)
        val inEnd = minOf(inc?.endMs ?: Long.MAX_VALUE, inc?.audibleEndMs ?: Long.MAX_VALUE,
            input.incomingDurationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
        val inStart = maxOf(0L, inc?.audibleStartMs ?: 0L, inc?.startMs ?: 0L)
        val reason = when {
            input.userSpeed != 1f || input.userPitch != 1f -> "Custom speed or pitch active"
            outGrid == null -> "Outgoing beat confidence insufficient (required 0.60)"
            inGrid == null -> "Incoming beat confidence insufficient (required 0.60)"
            !ratio.isFinite() || abs(ratio - 1f) > MAX_STRETCH -> "Tempo ratio exceeds 8% stretch limit"
            out?.audibleStartMs == null || out.audibleEndMs == null || inc?.audibleStartMs == null || inc.audibleEndMs == null -> "No verified audible overlap"
            else -> null
        }
        if (reason == null && out != null && inc != null && outGrid != null && inGrid != null) {
            val barAligned = outGrid.barConfidence >= 0.5f && inGrid.barConfidence >= 0.5f
            // If we know the beat but not the downbeat, shorter beat-aligned blends are still valid.
            val bpmLimit = when { delta <= 1f -> 64; delta <= 2f -> 32; delta <= 4f -> 32; delta <= 6f -> 16; else -> 8 }
            val max = minOf(maxBeats, bpmLimit, if (barAligned) 64 else 16,
                if (preferred == NeuralTransitionStyle.ECHO) 8 else 64)
            val inCue = atOrAfter(inGrid, inStart.toDouble(), barAligned)
            val earliest = maxOf(input.earliestOutCueMs, out.startMs, out.audibleStartMs ?: out.startMs)
            // Never fade from an earlier analyzed section or consume unknown intro audio.
            for (beats in listOf(64, 32, 16, 8, 4).filter { it <= max }) {
                val length = beats * outGrid.beatMs
                val outCue = atOrBefore(outGrid, outEnd - length, barAligned)
                if (outCue < earliest || outCue + length > out.endMs + 0.01 ||
                    inCue < inStart || inCue > 10_000.0 || inCue + length * ratio > inEnd + 0.01 ||
                    duration - (outCue + length) > 20_000.0) continue
                val shape = when (preferred) {
                    NeuralTransitionStyle.CINEMATIC -> MixShape.CINEMATIC
                    NeuralTransitionStyle.SILK -> MixShape.SILK_FADE
                    NeuralTransitionStyle.BASS -> if (input.settings.neuralBass) MixShape.BASS_SWAP else MixShape.CINEMATIC
                    NeuralTransitionStyle.FILTER -> MixShape.FILTER_FADE
                    NeuralTransitionStyle.ECHO -> MixShape.ECHO_OUT
                    NeuralTransitionStyle.AUTOMATIC -> when {
                        delta <= 2f -> MixShape.CINEMATIC
                        delta <= 4f -> MixShape.SILK_FADE
                        delta <= 6f && input.settings.neuralBass -> MixShape.BASS_SWAP
                        else -> MixShape.FILTER_FADE
                    }
                }
                val bass = input.settings.neuralBass && shape in listOf(MixShape.CINEMATIC, MixShape.SILK_FADE, MixShape.BASS_SWAP)
                return MixPlan(cueOutMs = outCue.roundToLong(), cueInMs = inCue.roundToLong(),
                    overlapMs = length.roundToLong(), shape = shape, style = TransitionStyle.HARMONIC_BEATMIX,
                    tempoRatio = ratio, beatLocked = true,
                    bassSwapAtMs = if (bass) (outCue + length / 2).roundToLong() else null,
                    bassSwapRampMs = if (bass) (outGrid.beatMs * 2).roundToLong() else 0L,
                    bpm = outGrid.bpm, vocalSafe = false, outGrid = outGrid, inGrid = inGrid,
                    bars = beats / 4, neuralMode = true,
                    neuralReason = if (barAligned) "Tempo and bar aligned" else "Beat aligned; bar phase uncertain")
            }
        }
        // Missing/unsafe evidence must not fabricate beat-lock. Do not skip an entire ending.
        val fallbackEnd = if (outEnd >= duration - 20_000L) outEnd else duration
        val start = inStart.coerceAtMost(10_000L)
        val usable = minOf(fallbackEnd - input.earliestOutCueMs.coerceAtLeast(0L),
            fallbackEnd, (duration * 0.4).toLong(), (inEnd - start).coerceAtLeast(0L))
        if (usable < 500L) return MixBypass("No remaining audible overlap")
        val shape = when {
            preferred == NeuralTransitionStyle.ECHO && outGrid != null -> MixShape.ECHO_OUT
            preferred == NeuralTransitionStyle.FILTER -> MixShape.FILTER_FADE
            preferred == NeuralTransitionStyle.SILK -> MixShape.SILK_FADE
            delta.isFinite() && delta > 8f && outGrid != null -> MixShape.ECHO_OUT
            else -> MixShape.CINEMATIC
        }
        val desired = if (shape == MixShape.ECHO_OUT && outGrid != null) (8 * outGrid.beatMs).roundToLong().coerceIn(2_000L, 8_000L) else 8_000L
        val overlap = minOf(usable, desired)
        return MixPlan(cueOutMs = fallbackEnd - overlap, cueInMs = start, overlapMs = overlap,
            shape = shape, style = TransitionStyle.PERCEPTUAL_FADE, bpm = outGrid?.bpm,
            vocalSafe = false, neuralMode = true, neuralReason = reason ?: "No verified beat-aligned overlap")
    }
}
