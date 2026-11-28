package com.lastwave.app.playback.automix.neuralmix

import com.lastwave.app.playback.automix.analysis.BeatGrid
import kotlin.math.abs

/** Raw tempo difference only. No octave folding, harmony, or secondary musical weight. */
object TempoSelection {
    const val CANDIDATES = 10
    const val OUTRO_MS = 40_000L
    const val INTRO_MS = 30_000L
    fun measuredBpm(grid: BeatGrid?): Float? = grid?.takeIf {
        it.bpm.isFinite() && it.bpm > 0f && it.confidence.isFinite() && it.confidence >= 0.35f && it.downbeatMs.isFinite()
    }?.bpm
    fun difference(out: Float?, incoming: Float?): Double? = if (out != null && incoming != null &&
        out.isFinite() && incoming.isFinite() && out > 0f && incoming > 0f) abs(out.toDouble() - incoming.toDouble()) else null
    fun priority(out: Float?, candidates: List<Float?>): List<Int> = candidates.indices.take(CANDIDATES)
        .mapNotNull { i -> difference(out, candidates[i])?.let { i to it } }
        .sortedWith(compareBy<Pair<Int, Double>> { it.second }.thenBy { it.first }).map { it.first }
}
