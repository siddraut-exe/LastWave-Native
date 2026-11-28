package com.lastwave.app.playback.automix.neuralmix

import org.junit.Assert.*
import org.junit.Test

class NeuralDjScheduleTest {
    @Test fun seeksUseMediaPositionAndDeadline() {
        assertTrue(NeuralDjSchedule.canPrepare(0, 240_000))
        assertTrue(NeuralDjSchedule.canPrepare(10_000, 240_000))
        assertTrue(NeuralDjSchedule.canPrepare(84_000, 240_000))
        assertTrue(NeuralDjSchedule.canContinue(84_000, 240_000))
        assertTrue(NeuralDjSchedule.canCommit(119_999, 240_000))
        assertTrue(NeuralDjSchedule.canCommit(0, 240_000))
        assertTrue(NeuralDjSchedule.canCommit(120_000, 240_000))
        assertFalse(NeuralDjSchedule.canCommit(225_000, 240_000))
        assertTrue(NeuralDjSchedule.canPrepare(15_000, 60_000))
        assertTrue(NeuralDjSchedule.canCommit(30_000, 60_000))
        assertFalse(NeuralDjSchedule.canPrepare(0, -1))
    }
    @Test fun adaptiveSearchIsBoundedAndNeedsCompleteEvidence() {
        assertEquals(5, NeuralDjSchedule.adaptiveLimit(3))
        assertEquals(10, NeuralDjSchedule.adaptiveLimit(5))
        assertEquals(16, NeuralDjSchedule.adaptiveLimit(8))
        assertEquals(120_000L, NeuralDjSchedule.scanBudget(0, 240_000))
        assertEquals(0L, NeuralDjSchedule.scanBudget(230_000, 240_000))
        assertFalse(NeuralDjSchedule.strongMatch(CompatibilityScore(96.0, 0.8, emptyMap())))
        assertFalse(NeuralDjSchedule.strongMatch(CompatibilityScore(86.0, 1.0, emptyMap())))
        assertTrue(NeuralDjSchedule.strongMatch(CompatibilityScore(96.0, 1.0, emptyMap())))
    }
    @Test fun lowScoreStillWinsAndZeroIsMeasured() {
        assertEquals(1, NeuralDjSchedule.winner(listOf(22.0, 24.0, 22.0)))
        assertEquals(0, NeuralDjSchedule.winner(listOf(0.0, null)))
        assertNull(NeuralDjSchedule.winner(listOf(null, Double.NaN)))
        assertEquals(1, NeuralDjSchedule.winner(listOf(60.0, 63.0)))
    }
    @Test fun scoreHasNoBeatLockBonusOrEvidenceRejection() {
        assertEquals(24.0, NeuralDjSchedule.rank(CompatibilityScore(24.0, 0.4, mapOf("harmonic" to 0.6)))!!, 1e-9)
    }
    @Test fun sameItemSeekNeverInvalidatesTheScan() {
        // Lyric tap, scrub and 10s skip all land back on the currently playing item.
        assertFalse(NeuralDjSchedule.seekChangedTrack(3, 3))
        assertFalse(NeuralDjSchedule.seekChangedTrack(0, 0))
    }
    @Test fun crossItemSeekInvalidatesTheScan() {
        assertTrue(NeuralDjSchedule.seekChangedTrack(3, 4))
        assertTrue(NeuralDjSchedule.seekChangedTrack(5, 0))
    }
}
