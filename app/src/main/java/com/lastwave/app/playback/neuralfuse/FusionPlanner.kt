package com.lastwave.app.playback.neuralfuse

import com.lastwave.app.playback.MediaType
import com.lastwave.app.playback.automix.api.CamelotKey
import com.lastwave.app.playback.automix.api.MixShape
import com.lastwave.app.playback.automix.api.TransitionStyle
import com.lastwave.app.playback.automix.engine.*
import com.lastwave.app.playback.automix.analysis.*
import kotlin.math.abs
import kotlin.math.roundToLong

/** Pure, queue-independent pair planner. A failed feature only removes the effects that require it. */
object FusionPlanner {
    fun plan(input: PlanInput): MixDecision {
        if (input.outgoing.mediaType != MediaType.SONG || input.incoming.mediaType != MediaType.SONG)
            return MixBypass("not a song")
        if (input.outgoingDurationMs < 30_000L || input.incomingDurationMs in 1L until 30_000L)
            return MixBypass("short track")
        val album = input.outgoing.album?.trim().orEmpty()
        if (album.isNotEmpty() && album.equals(input.incoming.album?.trim(), true) &&
            input.outgoing.trackNumber?.let { it + 1 == input.incoming.trackNumber } == true)
            return MixBypass("album continuity")
        if (input.userSpeed != 1f || input.userPitch != 1f) return MixBypass("custom speed or pitch")
        val out = input.outgoingSignature?.outro?.takeIf {
            abs(input.outgoingSignature.durationMs - input.outgoingDurationMs) <= 1500L
        }
        val inc = input.incomingSignature?.intro?.takeIf {
            input.incomingDurationMs <= 0L || abs(input.incomingSignature.durationMs - input.incomingDurationMs) <= 1500L
        }
        if (out != null && inc != null && abs((input.outgoingSignature?.durationMs ?: 0L) - input.outgoingDurationMs) <= 1500L) {
            beatPlan(input, out, inc)?.let { return it }
        }
        // Large tempo jumps use a bounded rhythmic echo only with reliable outgoing timing.
        val a = out?.grid?.takeIf(::usable)
        val b = inc?.grid?.takeIf(::usable)
        val echo = if (a != null && b != null && abs(a.bpm / b.bpm - 1f) > .08f &&
            abs((input.outgoingSignature?.durationMs ?: 0L) - input.outgoingDurationMs) <= 1500L &&
            out.endMs >= input.outgoingDurationMs - 1250L) (a.beatMs * 1000).roundToLong().coerceIn(120_000L,750_000L)
            else null
        // Missing BPM, failed analysis or unsafe blend: no speculative trimming.
        val spectral = echo == null && input.settings.spectralFilterSweepsEnabled &&
            out?.bands?.isNotEmpty() == true && inc?.bands?.isNotEmpty() == true &&
            out.audibleEndMs != null && inc.audibleStartMs != null &&
            out.endMs >= input.outgoingDurationMs - 1250L && inc.startMs <= 750L
        // Long source-bridge blends require verified audio at both edges. Keep the
        // conventional short fallback when decode coverage is missing.
        val edgeCoverage = out != null && inc != null && out.audibleEndMs != null && inc.audibleStartMs != null &&
            out.endMs >= input.outgoingDurationMs-1250 && inc.startMs<=750 &&
            abs((input.outgoingSignature?.durationMs ?: 0L)-input.outgoingDurationMs)<=1500 &&
            input.incomingDurationMs>0 && abs((input.incomingSignature?.durationMs ?: 0L)-input.incomingDurationMs)<=1500
        val extended = input.settings.fusionGeneratedBeats && edgeCoverage && echo == null
        val target = if (extended) {
            val knownFree = input.outgoingSignature?.hasVocalsBetween(input.outgoingDurationMs-20_000,input.outgoingDurationMs)==false &&
                input.incomingSignature?.hasVocalsBetween(0,20_000)==false
            if (knownFree && rhythmHarmonyAllowed(out,inc)) 20_000L else 12_000L
        } else if (echo != null) 3_500L else if (spectral) 8_000L else 6_000L
        val coverage = if (extended) minOf(input.outgoingDurationMs-(out?.startMs ?: input.outgoingDurationMs),inc?.endMs ?: 0L) else target
        val duration = minOf(target, coverage, input.outgoingDurationMs / 5,
            if (input.incomingDurationMs > 0) input.incomingDurationMs / 5 else 6_000L)
        if (duration < 500L) return MixBypass("insufficient fade window")
        return MixPlan(input.outgoingDurationMs - duration, 0, duration,
            MixShape.CINEMATIC, if (spectral) TransitionStyle.SPECTRAL_SWEEP else TransitionStyle.PERCEPTUAL_FADE,
            bassSwapAtMs = if (spectral) input.outgoingDurationMs - duration / 2 else null,
            bassSwapRampMs = if (spectral) duration / 2 else 0L, vocalSafe = false, echoDelayUs = echo)
    }

    private fun beatPlan(input: PlanInput, out: WindowAnalysis, inc: WindowAnalysis): MixPlan? {
        val a = out.grid?.takeIf(::usable) ?: return null
        val b = inc.grid?.takeIf(::usable) ?: return null
        val ratio = a.bpm / b.bpm
        if (abs(ratio - 1f) > .06f) return null
        val keyA = out.camelotKey?.takeIf { out.keyConfidence >= .5f }?.let(::CamelotKey)
        val keyB = inc.camelotKey?.takeIf { inc.keyConfidence >= .5f }?.let(::CamelotKey)
        val keys = if (keyA?.isValid == true && keyB?.isValid == true)
            AutoMixCamelotClassifier.evaluateCompatibility(keyA, keyB) else null
        val outEnd = minOf(out.endMs, out.audibleEndMs ?: return null, input.outgoingDurationMs)
        val inStart = maxOf(inc.startMs, inc.audibleStartMs ?: return null)
        val inEnd = minOf(inc.endMs, inc.audibleEndMs ?: return null,
            input.incomingDurationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
        if (input.outgoingDurationMs - outEnd > 4_000L) return null
        val bar = a.barMs
        val cueIn = b.downbeatAtOrAfter(inStart.toDouble()).roundToLong()
        if (cueIn > 4_000L) return null
        val goodHarmony = keys?.tier == HarmonicCompatibilityTier.PERFECT_LOCK
        val vocalEvidence = input.outgoingSignature?.vocals != null && input.incomingSignature?.vocals != null
        val bars = when {
            goodHarmony && vocalEvidence -> listOf(8,4,2,1)
            goodHarmony -> listOf(4,2,1)
            else -> listOf(2,1)
        }
        for (count in bars) {
            val length = (count * bar).roundToLong()
            if (length !in 1_500L..20_000L) continue
            // Short overlap when lyrics or harmony are uncertain; do not hide a whole chorus.
            if ((!vocalEvidence && length > 8_500L) || (!goodHarmony && length > 5_000L)) continue
            val cueOut = a.downbeatAtOrBefore((outEnd - length).toDouble()).roundToLong()
            val end = cueOut + length
            if (cueOut < out.startMs || cueOut < input.outgoingDurationMs / 2 || end > outEnd + 1L ||
                input.outgoingDurationMs - end > 4_000L || cueIn + (length * ratio).roundToLong() > inEnd) continue
            val vocal = VocalCheck.of(input.outgoingSignature, input.incomingSignature,
                cueOut.toDouble(), cueIn.toDouble(), length.toDouble(), ratio, MixShape.BASS_SWAP)
            if (vocal.clashMs > 1_000 || vocal.cutsLine || vocal.hidesEntry) continue
            return MixPlan(cueOut, cueIn, length, MixShape.BASS_SWAP, TransitionStyle.HARMONIC_BEATMIX,
                tempoRatio = ratio, beatLocked = true,
                bassSwapAtMs = cueOut + (count * bar / 2).roundToLong(),
                bassSwapRampMs = a.beatMs.roundToLong(), bpm = a.bpm,
                keyPair = keys?.keyPairLabel, vocalSafe = vocal.known,
                outGrid = a, inGrid = b, bars = count)
        }
        return null
    }

    fun rhythmHarmonyAllowed(out: WindowAnalysis?, inc: WindowAnalysis?): Boolean {
        val a = out?.camelotKey?.takeIf { out.keyConfidence >= .65f }?.let(::CamelotKey) ?: return false
        val b = inc?.camelotKey?.takeIf { inc.keyConfidence >= .65f }?.let(::CamelotKey) ?: return false
        return a.isValid && b.isValid && AutoMixCamelotClassifier.evaluateCompatibility(a,b).tier == HarmonicCompatibilityTier.PERFECT_LOCK
    }

    private fun usable(grid: BeatGrid): Boolean = grid.bpm.isFinite() && grid.bpm in 70f..180f &&
        grid.confidence >= .6f && grid.barConfidence >= .35f && grid.downbeatMs.isFinite()
}
