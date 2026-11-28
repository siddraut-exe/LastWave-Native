package com.lastwave.app.playback.automix.neuralmix

/** Work against the media clock, not elapsed listening time. */
object NeuralDjSchedule {
    const val LOCK_REMAINING_MS = 45_000L
    fun lockRemaining(durationMs: Long): Long = (durationMs / 5).coerceIn(8_000L, LOCK_REMAINING_MS)
    fun canStart(positionMs: Long, durationMs: Long): Boolean = canCommit(positionMs, durationMs)
    fun canPrepare(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs >= 0L && durationMs - positionMs > lockRemaining(durationMs) + 5_000L
    fun canContinue(positionMs: Long, durationMs: Long): Boolean =
        durationMs > 0 && positionMs in 0 until durationMs && durationMs - positionMs > lockRemaining(durationMs)
    fun canCommit(positionMs: Long, durationMs: Long): Boolean =
        canContinue(positionMs, durationMs)

    // Base quality controls the normal work budget; extend only while no strong
    // executable match has been found. These are upper bounds, not rejection gates.
    fun adaptiveLimit(base: Int): Int = when (base) { 3 -> 5; 5 -> 10; 8 -> 16; else -> base.coerceAtLeast(0) }
    fun strongMatch(score: CompatibilityScore?): Boolean = score != null &&
        score.score.isFinite() && score.score >= 95.0 && score.coverage >= 0.999
    fun scanBudget(positionMs: Long, durationMs: Long): Long =
        (durationMs - positionMs - lockRemaining(durationMs) - 5_000L).coerceIn(0L, 120_000L)

    fun rank(score: CompatibilityScore?): Double? = score?.score?.takeIf { it.isFinite() }
    fun winner(scores: List<Double?>): Int? = NeuralQueueOptimizer.prioritize(scores).firstOrNull()

    /** A seek that lands on the same media item invalidates nothing: the outro
     * window, candidate queue and any committed selection are all unaffected.
     * Only a seek that actually changes which item is current should reset
     * the scan (a real track change is also handled separately on transition). */
    fun seekChangedTrack(oldMediaItemIndex: Int, newMediaItemIndex: Int): Boolean =
        oldMediaItemIndex != newMediaItemIndex
}
