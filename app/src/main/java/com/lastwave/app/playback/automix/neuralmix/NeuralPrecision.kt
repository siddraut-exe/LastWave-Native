package com.lastwave.app.playback.automix.neuralmix

import com.lastwave.app.playback.automix.analysis.BeatGrid
import com.lastwave.app.playback.automix.analysis.WindowAnalysis

/** Longer samples can improve evidence, but must not weaken an already reliable grid. */
object NeuralPrecision {
    /** Reject truncated reads rather than treating an arbitrary section as the actual edge. */
    fun coversEdge(window: WindowAnalysis, durationMs: Long, lengthMs: Long, intro: Boolean): Boolean {
        if (durationMs <= 0 || lengthMs <= 0 || window.endMs <= window.startMs) return false
        val start = if (intro) 0L else (durationMs - lengthMs).coerceAtLeast(0L)
        val end = if (intro) minOf(durationMs, lengthMs) else durationMs
        return window.startMs in (start - 1_500L)..(start + 1_500L) &&
            window.endMs in (end - 1_500L)..(end + 1_500L)
    }

    fun needsRefinement(grid: BeatGrid?): Boolean = grid == null ||
        grid.confidence < 0.6f || grid.barConfidence < 0.5f

    fun improves(previous: BeatGrid?, candidate: BeatGrid?): Boolean {
        if (candidate == null || !candidate.bpm.isFinite() || candidate.bpm <= 0 ||
            !candidate.downbeatMs.isFinite() || !candidate.confidence.isFinite() ||
            !candidate.barConfidence.isFinite() || candidate.confidence < 0.6f) return false
        if (previous == null || previous.confidence < 0.6f) return true
        return candidate.confidence >= previous.confidence - 0.02f &&
            candidate.barConfidence >= 0.5f && candidate.barConfidence > previous.barConfidence
    }
}
