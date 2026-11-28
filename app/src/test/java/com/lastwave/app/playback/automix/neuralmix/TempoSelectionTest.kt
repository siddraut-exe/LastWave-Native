package com.lastwave.app.playback.automix.neuralmix

import com.lastwave.app.playback.automix.analysis.BeatGrid
import org.junit.Assert.*
import org.junit.Test

class TempoSelectionTest {
    @Test fun onlyFirstTenAndMinimumRawDifference() {
        val bpms = listOf(112f,128f,135f,140f,121f,132f,65f,131f,145f,125f,130f)
        assertEquals(7, TempoSelection.priority(130f, bpms).first())
        assertFalse(TempoSelection.priority(130f, bpms).contains(10))
    }
    @Test fun stableTieAndFractionalDifference() {
        assertEquals(listOf(0, 1, 2), TempoSelection.priority(130f, listOf(129f,131f,132f)))
        assertEquals(1, TempoSelection.priority(130.1f, listOf(130.3f,130.05f)).first())
    }
    @Test fun missingAndInvalidEvidenceNeverInventTempo() {
        assertTrue(TempoSelection.priority(null, listOf(120f)).isEmpty())
        assertEquals(listOf(3), TempoSelection.priority(120f, listOf(null,Float.NaN,-1f,128f)))
        assertNull(TempoSelection.measuredBpm(BeatGrid(120f, 0.0, 0.1f, 1f)))
    }
    @Test fun fixedWindowSpecification() {
        assertEquals(40_000L, TempoSelection.OUTRO_MS)
        assertEquals(30_000L, TempoSelection.INTRO_MS)
        assertEquals(10, TempoSelection.CANDIDATES)
    }
}
