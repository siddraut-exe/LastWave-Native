package com.lastwave.app.playback.automix.neuralmix

import com.lastwave.app.playback.automix.analysis.*
import org.junit.Assert.*
import org.junit.Test

class NeuralMixAnalysisTest {
    private fun window(bpm: Float?, confidence: Float = 0.9f, key: String? = "8A", start: Long = 0L) = WindowAnalysis(
        start, start + 40_000, bpm?.let { BeatGrid(it, start.toDouble(), confidence, 0.8f) }, key, 0.9f,
        start, start + 40_000, EndingStyle.NATURAL, null, IntroStyle.BUILD,
    )
    private fun signature(intro: WindowAnalysis? = null, outro: WindowAnalysis? = null) =
        AcousticSignature(key = "test", durationMs = 240_000, intro = intro, outro = outro, vocals = null)

    @Test fun threeFactorsOnlyAndFullScoreWithoutFingerprint() {
        val a = signature(outro = window(120f))
        val b = signature(intro = window(124f))
        val score = requireNotNull(SignatureCompatibility.compare(a, b))
        assertEquals(100.0, score.score, 1e-9)
        assertEquals(1.0, score.coverage, 1e-9)
        assertEquals(setOf("tempo", "harmonic", "phrasing"), score.components.keys)
    }
    @Test fun recommendationAcceptsLowerConfidenceThanBeatLock() {
        val score = requireNotNull(SignatureCompatibility.compare(signature(outro = window(120f, 0.4f)), signature(intro = window(121f, 0.4f))))
        assertEquals(100.0, score.score, 1e-9)
    }
    @Test fun absentRhythmStillHasKeyEvidenceAndUnknownIsNotMismatch() {
        val score = requireNotNull(SignatureCompatibility.compare(signature(outro = window(null)), signature(intro = window(null))))
        assertEquals(40.0, score.score, 1e-9)
        assertEquals(0.4, score.coverage, 1e-9)
        assertFalse(score.components.containsKey("tempo"))
        assertFalse(score.components.containsKey("phrasing"))
        assertNull(SignatureCompatibility.compare(signature(), signature()))
    }
    @Test fun tempoDeductionAndHalfTime() {
        assertEquals(1.0, NeuralMixRanker.tempo(140.0, 70.0)!!, 1e-9)
        assertEquals(0.5, NeuralMixRanker.tempo(120.0, 128.0)!!, 1e-9)
        assertEquals(0.0, NeuralMixRanker.tempo(120.0, 132.0)!!, 1e-9)
        assertNull(NeuralMixRanker.tempo(Double.NaN, 120.0))
    }
    @Test fun camelotWrapAndRelative() {
        assertEquals(0.9, NeuralMixRanker.harmony("12A", "1A")!!, 1e-9)
        assertEquals(0.95, NeuralMixRanker.harmony("8A", "8B")!!, 1e-9)
        assertEquals(0.0, NeuralMixRanker.harmony("8A", "2B")!!, 1e-9)
        assertNull(NeuralMixRanker.harmony("?", "2B"))
    }
    @Test fun shortIntroAndSilence() {
        val a = window(120f)
        val short = window(120f).copy(audibleEndMs = 4_000L)
        assertEquals(0.5, SignatureCompatibility.phraseScore(a, short)!!, 1e-9)
        assertNull(SignatureCompatibility.phraseScore(a, short.copy(audibleStartMs = null)))
    }
    @Test fun weakEnergyMarkDoesNotArtificiallyShortenPhrase() {
        val a = window(120f)
        val b = window(120f).copy(phrases = listOf(PhraseMark(4_000, 2.1f)))
        assertEquals(1.0, SignatureCompatibility.phraseScore(a, b)!!, 1e-9)
        val strong = b.copy(phrases = listOf(PhraseMark(8_000, 5f)))
        assertEquals(0.9, SignatureCompatibility.phraseScore(a, strong)!!, 1e-9)
    }
    @Test fun precisionNeverReplacesReliableGridWithWeakEstimate() {
        val reliable = BeatGrid(120f, 0.0, 0.85f, 0.2f)
        assertTrue(NeuralPrecision.needsRefinement(reliable))
        assertFalse(NeuralPrecision.improves(reliable, reliable.copy(confidence = 0.5f, barConfidence = 0.9f)))
        assertTrue(NeuralPrecision.improves(reliable, reliable.copy(barConfidence = 0.8f)))
        assertTrue(NeuralPrecision.improves(null, reliable))
        assertFalse(NeuralPrecision.needsRefinement(reliable.copy(barConfidence = 0.8f)))
    }
    @Test fun edgeValidationRejectsTruncatedOrWrongRange() {
        val intro = window(120f)
        val outro = window(120f, start = 200_000L)
        assertTrue(NeuralPrecision.coversEdge(intro, 240_000L, 40_000L, true))
        assertTrue(NeuralPrecision.coversEdge(outro, 240_000L, 40_000L, false))
        assertFalse(NeuralPrecision.coversEdge(intro, 240_000L, 40_000L, false))
        assertFalse(NeuralPrecision.coversEdge(outro.copy(endMs = 220_000L), 240_000L, 40_000L, false))
        assertFalse(NeuralPrecision.coversEdge(intro, 240_000L, 56_000L, true))
        assertTrue(NeuralPrecision.coversEdge(intro.copy(endMs = 20_000L), 20_000L, 40_000L, false))
    }
    @Test fun cueRhythmPrefersAlignedEnvelopes() {
        val bands = List(40) { (if (it % 5 == 0) 200 else 10) shl 16 }
        val aligned = requireNotNull(CueRhythm.compare(bands, 0, 0.0, bands, 0, 0.0, 1.0, 2000.0))
        val shifted = requireNotNull(CueRhythm.compare(bands, 0, 0.0, bands, 0, 100.0, 1.0, 2000.0))
        assertTrue(aligned > shifted)
        assertNull(CueRhythm.compare(List(40) { 0 }, 0, 0.0, bands, 0, 0.0, 1.0, 2000.0))
    }
    @Test fun precisionReadDoesNotOverrideNewerBetterBase() {
        val base = signature(intro = window(120f, 0.94f)).copy(key = "base")
        val precise = signature(intro = window(121f, 0.7f).copy(endMs = 56_000L)).copy(key = "precise")
        assertEquals(base, NeuralPrecision.selectEdge(base, precise, true, 40_000L, 56_000L))
    }
    @Test fun precisionReadAcceptsBetterGridAndPreservesVocals() {
        val base = signature(intro = window(120f, 0.45f)).copy(key = "base", vocals = listOf(VocalSpan(1_000, 2_000)))
        val precise = signature(intro = window(121f, 0.9f).copy(endMs = 56_000L)).copy(key = "precise")
        val result = requireNotNull(NeuralPrecision.selectEdge(base, precise, true, 40_000L, 56_000L))
        assertEquals("precise", result.key)
        assertEquals(base.vocals, result.vocals)
    }
    @Test fun rejectInvalidOrDifferentDurationPrecisionRecords() {
        val base = signature(intro = window(120f, 0.45f))
        val precise = signature(intro = window(121f, 0.9f).copy(endMs = 56_000L))
        assertEquals(base, NeuralPrecision.selectEdge(base, precise.copy(durationMs = 250_000L), true, 40_000L, 56_000L))
        assertEquals(base, NeuralPrecision.selectEdge(base, precise.copy(intro = precise.intro!!.copy(endMs = 30_000L)), true, 40_000L, 56_000L))
        assertNull(NeuralPrecision.selectEdge(base.copy(intro = base.intro!!.copy(endMs = 20_000L)), null, true, 40_000L, 56_000L))
        assertEquals(precise, NeuralPrecision.selectEdge(null, precise, true, 40_000L, 56_000L))
    }
    @Test fun veryShortEdgesCannotPassWithOnlyTinySample() {
        val edge = window(120f).copy(endMs = 100L)
        assertFalse(NeuralPrecision.coversEdge(edge, 1_000L, 40_000L, true))
    }
    @Test fun recordingIdentitySeparatesLocalFilesAndFileRevisions() {
        val first = NeuralSourceIdentity.key("file", "local:artist_title", "file:///a.flac", "same", 500, 1)
        val second = NeuralSourceIdentity.key("file", "local:artist_title", "file:///b.flac", "same", 500, 1)
        val revised = NeuralSourceIdentity.key("file", "local:artist_title", "file:///a.flac", "same", 500, 2)
        assertTrue(first != second)
        assertTrue(first != revised)
    }
    @Test fun providerKeysSurviveUrlRenewalButUnknownDirectUrlsDoNotCollide() {
        val first = NeuralSourceIdentity.key("https", "rendition", "https://example.invalid/a?token=one", "same")
        val second = NeuralSourceIdentity.key("https", "rendition", "https://example.invalid/a?token=two", "same")
        assertEquals(first, second)
        assertFalse(first.contains("token"))
        assertTrue(first != NeuralSourceIdentity.key("https", "other-rendition", "https://example.invalid/a", "same"))
        assertTrue(NeuralSourceIdentity.key("https", null, "https://example.invalid/a", "same") !=
            NeuralSourceIdentity.key("https", null, "https://example.invalid/b", "same"))
    }

}
