package com.lastwave.app.playback.automix.neuralmix

/** These are execution limits only. Queue ranking never consults them. */
object NeuralMixTransitionPolicy {
    fun maxBars(score: CompatibilityScore?): Int {
        if (score == null) return 0
        val phrase = score.components["phrasing"]?.takeIf { it.isFinite() }
        // A missing phrase estimate need not veto a short blend if the independent
        // planner can actually prove both grids and a usable audible window.
        if (phrase == null) return 1
        if (phrase < 0.25) return 0
        val harmony = score.components["harmonic"]
        // Never authorize more bars than the available phrase evidence supports.
        // The real relative tempo-ratio check belongs to TransitionPlanner.
        if (harmony != null && harmony >= 0.9) return when {
            phrase >= 1.0 -> 8
            phrase >= 0.9 -> 4
            phrase >= 0.5 -> 2
            else -> 1
        }
        return if (phrase >= 0.5) 2 else 1
    }
}
