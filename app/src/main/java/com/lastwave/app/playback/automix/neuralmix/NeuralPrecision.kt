package com.lastwave.app.playback.automix.neuralmix

import com.lastwave.app.playback.automix.analysis.AcousticSignature
import com.lastwave.app.playback.automix.analysis.BeatGrid
import com.lastwave.app.playback.automix.analysis.WindowAnalysis

/** Longer samples can improve evidence, but must not weaken an already reliable grid. */
object NeuralPrecision {
    /** Reject truncated reads rather than treating an arbitrary section as the actual edge. */
    fun coversEdge(window: WindowAnalysis, durationMs: Long, lengthMs: Long, intro: Boolean): Boolean {
        if (durationMs <= 0 || lengthMs <= 0 || window.endMs <= window.startMs) return false
        val start = if (intro) 0L else (durationMs - lengthMs).coerceAtLeast(0L)
        val end = if (intro) minOf(durationMs, lengthMs) else durationMs
        val tolerance = minOf(1_500L, (end - start) / 10L)
        return window.startMs in (start - tolerance)..(start + tolerance) &&
            window.endMs in (end - tolerance)..(end + tolerance) &&
            window.endMs - window.startMs >= (end - start) * 9L / 10L
    }

    fun validEdge(signature: AcousticSignature, intro: Boolean, lengthMs: Long): Boolean =
        (if (intro) signature.intro else signature.outro)?.let { coversEdge(it, signature.durationMs, lengthMs, intro) } == true

    /** Re-check precision at read time: a later, better base must win. */
    fun selectEdge(base: AcousticSignature?, precise: AcousticSignature?, intro: Boolean,
        baseLengthMs: Long, preciseLengthMs: Long): AcousticSignature? {
        val validBase = base?.takeIf { validEdge(it, intro, baseLengthMs) }
        val validPrecise = precise?.takeIf { validEdge(it, intro, preciseLengthMs) } ?: return validBase
        if (validBase != null && kotlin.math.abs(validBase.durationMs - validPrecise.durationMs) >= 500L) return validBase
        val previousGrid = (if (intro) validBase?.intro else validBase?.outro)?.grid
        val candidateGrid = (if (intro) validPrecise.intro else validPrecise.outro)?.grid
        return if (improves(previousGrid, candidateGrid))
            validPrecise.copy(vocals = validBase?.vocals ?: validPrecise.vocals)
        else validBase
    }

    fun needsRefinement(grid: BeatGrid?): Boolean = grid == null ||
        grid.confidence < 0.6f || grid.barConfidence < 0.5f

    fun improves(previous: BeatGrid?, candidate: BeatGrid?): Boolean {
        if (candidate == null || !candidate.bpm.isFinite() || candidate.bpm <= 0 ||
            !candidate.downbeatMs.isFinite() || !candidate.confidence.isFinite() ||
            !candidate.barConfidence.isFinite() || candidate.confidence < 0.6f) return false
        if (previous == null || !previous.confidence.isFinite() || previous.confidence < 0.6f) return true
        return candidate.confidence >= previous.confidence - 0.02f &&
            candidate.barConfidence >= 0.5f && candidate.barConfidence > previous.barConfidence
    }
}
