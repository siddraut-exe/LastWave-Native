package com.lastwave.app.playback.automix.neuralmix

import com.lastwave.app.playback.automix.api.*
import org.junit.Assert.*
import org.junit.Test

class NeuralTelemetryTest {
    private val beatPlan = DeckBlendTelemetry(phase = BlendPhase.MIX_COMPLETED, engine = MixEngine.NEURALMIX,
        activeTransitionStyle = TransitionStyle.HARMONIC_BEATMIX)
    @Test fun lostLockIsNotReportedAsSuccessfulBeatMix() {
        assertTrue(beatPlan.copy(beatLockLost = true).mixStatusLabel.contains("lost"))
        assertTrue(beatPlan.mixStatusLabel.contains("unverified"))
        assertEquals("NeuralMix", beatPlan.copy(beatClockAligned = true).mixStatusLabel)
    }
    @Test fun legacyAutoMixAndFallbackLabelsRemainDistinct() {
        assertEquals("AutoMix", beatPlan.copy(engine = MixEngine.AUTOMIX).mixStatusLabel)
        assertTrue(beatPlan.copy(activeTransitionStyle = TransitionStyle.PERCEPTUAL_FADE).mixStatusLabel.contains("Not beat-mixed"))
        assertTrue(beatPlan.copy(noMixReason = "No overlap", noMixCompleted = true).mixStatusLabel.contains("didn’t mix"))
    }
}
