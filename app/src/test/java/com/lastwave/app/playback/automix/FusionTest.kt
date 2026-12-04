package com.lastwave.app.playback.automix

import com.lastwave.app.playback.PlayableTrack
import com.lastwave.app.playback.MediaType
import com.lastwave.app.playback.automix.api.*
import com.lastwave.app.playback.automix.engine.*
import com.lastwave.app.playback.automix.analysis.*
import com.lastwave.app.playback.neuralfuse.*
import org.junit.Test
import org.junit.Assert.*
import kotlin.math.abs

class FusionTest {
    private val a = PlayableTrack("A", "Artist")
    private val b = PlayableTrack("B", "Artist")
    private fun window(start: Long, end: Long, bpm: Float, key: String? = "8A", confidence: Float = .9f) =
        WindowAnalysis(start, end, BeatGrid(bpm, start.toDouble(), confidence, .9f), key, .9f,
            start, end, EndingStyle.NATURAL, null, IntroStyle.BUILD)
    private fun pair(bpm: Float = 124f, key: String? = "8A", vocals: List<VocalSpan>? = null) = PlanInput(
        a,b,180_000,180_000,
        AcousticSignature(key="a",durationMs=180_000,intro=null,outro=window(140_000,180_000,120f),vocals=vocals),
        AcousticSignature(key="b",durationMs=180_000,intro=window(0,30_000,bpm,key),outro=null,vocals=vocals),
        AutoMixSettings(fusionEnabled=true),1f,1f)
    @Test fun missingEvidenceStillFades() {
        val p=FusionPlanner.plan(pair().copy(outgoingSignature=null,incomingSignature=null)) as MixPlan
        assertEquals(MixShape.CINEMATIC,p.shape); assertFalse(p.beatLocked)
        assertEquals(0L,p.cueInMs); assertEquals(180_000L,p.endOutMs)
    }
    @Test fun validDifferentTempoShortBeatBlend() {
        val p=FusionPlanner.plan(pair()) as MixPlan
        assertTrue(p.beatLocked); assertEquals(120f/124f,p.tempoRatio,.001f)
        assertTrue(p.overlapMs <= 8500); assertTrue(p.bassSwapAtMs != null)
        assertTrue(p.incomingTimeFor(p.endOutMs) <= 30_000)
    }
    @Test fun incompatibleTempoDoesNotForceStretch() {
        val p=FusionPlanner.plan(pair(150f)) as MixPlan
        assertFalse(p.beatLocked); assertEquals(1f,p.tempoRatio,0f); assertEquals(500_000L,p.echoDelayUs)
    }
    @Test fun unknownHarmonyLimitsOverlap() {
        val p=FusionPlanner.plan(pair(key=null)) as MixPlan
        assertTrue(p.beatLocked); assertTrue(p.overlapMs <= 5000)
    }
    @Test fun longBlendOnlyWhenVocalEvidenceExists() {
        val p=FusionPlanner.plan(pair(vocals=emptyList())) as MixPlan
        assertTrue(p.beatLocked); assertEquals(16_000L,p.overlapMs)
    }
    @Test fun staleDurationNeverBeatLocks() {
        val p=FusionPlanner.plan(pair().copy(outgoingDurationMs=200_000)) as MixPlan
        assertFalse(p.beatLocked); assertEquals(200_000L,p.endOutMs)
    }
    @Test fun invalidBeatCannotLock() {
        val i=pair(Float.NaN)
        assertFalse((FusionPlanner.plan(i) as MixPlan).beatLocked)
    }
    @Test fun sameAlbumAndPodcastBypass() {
        val p=pair().copy(outgoing=a.copy(album="X",trackNumber=1),incoming=b.copy(album="X",trackNumber=2))
        assertTrue(FusionPlanner.plan(p) is MixBypass)
        assertTrue(FusionPlanner.plan(pair().copy(incoming=b.copy(mediaType=MediaType.PODCAST_EPISODE))) is MixBypass)
    }
    @Test fun customSpeedBypasses() { assertTrue(FusionPlanner.plan(pair().copy(userSpeed=1.1f)) is MixBypass) }
    @Test fun shortTrackBypasses() { assertTrue(FusionPlanner.plan(pair().copy(incomingDurationMs=20_000)) is MixBypass) }
    @Test fun cinematicCurveEndpointsAndSymmetry() {
        val (a,b)=MixCurve.gains(0f,MixShape.CINEMATIC); assertEquals(1f,a,1e-6f);assertEquals(0f,b,1e-6f)
        val (c,d)=MixCurve.gains(1f,MixShape.CINEMATIC); assertEquals(0f,c,1e-6f);assertEquals(1f,d,1e-6f)
        for(i in 0..100){ val (x,y)=MixCurve.gains(i/100f,MixShape.CINEMATIC); val (u,v)=MixCurve.gains(1-i/100f,MixShape.CINEMATIC); assertEquals(x,v,1e-5f);assertEquals(y,u,1e-5f) }
    }
    @Test fun sharedRendererCeilingAndChunkInvariance() {
        val n=8000;val a=FloatArray(n*2){1f};val b=a.copyOf();val loop=FloatArray(1600){.8f};val one=FloatArray(n*2)
        val r=SharedPcmRenderer(8000,n,loop);r.render(a,b,one,n)
        assertTrue(r.peak <= .900001f);assertEquals(n,r.renderedFrames)
        val q=SharedPcmRenderer(8000,n,loop);val two=FloatArray(n*2);val part=FloatArray(200*2)
        for(i in 0 until n step 200){q.render(a.copyOfRange(i*2,(i+200)*2),b.copyOfRange(i*2,(i+200)*2),part,200);part.copyInto(two,i*2)}
        assertTrue(one.contentEquals(two))
    }
    @Test fun rhythmIsActualAdditionalPcmAndDisappearsAtEnds() {
        val n=8000;val zero=FloatArray(n*2);val loop=FloatArray(1600){if(it%2==0) .7f else -.7f};val out=FloatArray(n*2)
        SharedPcmRenderer(8000,n,loop).render(zero,zero,out,n)
        assertTrue(out.any{abs(it)>.1});assertEquals(0f,out.first(),1e-6f);assertEquals(0f,out.last(),1e-6f)
        assertTrue(out.all{it.isFinite()})
    }
    @Test fun sharedRendererSanitizesBadSamples() {
        val a=floatArrayOf(Float.NaN,Float.POSITIVE_INFINITY,0f,0f);val out=FloatArray(4)
        SharedPcmRenderer(8000,2).render(a,a,out,2);assertTrue(out.all{it.isFinite() && it==0f})
    }
    @Test fun overlapNeverExceedsAnalyzedIncoming() {
        val i=pair();val s=i.incomingSignature!!;val p=FusionPlanner.plan(i.copy(incomingSignature=s.copy(intro=s.intro!!.copy(endMs=1000L)))) as MixPlan
        assertFalse(p.beatLocked)
    }
    @Test fun badWindowConfidenceFallsBack() {
        val i=pair();val s=i.outgoingSignature!!;val p=FusionPlanner.plan(i.copy(outgoingSignature=s.copy(outro=s.outro!!.copy(grid=s.outro.grid!!.copy(confidence=.2f))))) as MixPlan
        assertFalse(p.beatLocked)
    }
    @Test fun missingGridStillAllowsVerifiedSpectralFade() {
        val i=pair()
        val a=i.outgoingSignature!!; val b=i.incomingSignature!!
        val updated=i.copy(outgoingSignature=a.copy(outro=a.outro!!.copy(grid=null,bands=listOf(1,2,3))),
            incomingSignature=b.copy(intro=b.intro!!.copy(grid=null,bands=listOf(1,2,3))))
        val p=FusionPlanner.plan(updated) as MixPlan
        assertFalse(p.beatLocked); assertEquals(TransitionStyle.SPECTRAL_SWEEP,p.style); assertEquals(12000L,p.overlapMs)
        val off=FusionPlanner.plan(updated.copy(settings=i.settings.copy(spectralFilterSweepsEnabled=false))) as MixPlan
        assertEquals(TransitionStyle.PERCEPTUAL_FADE,off.style)
    }
    @Test fun loopHarmonyRequiresVerifiedCompatibleKeys() {
        val i=pair(); val a=i.outgoingSignature!!.outro!!; val b=i.incomingSignature!!.intro!!
        assertTrue(FusionPlanner.rhythmHarmonyAllowed(a,b))
        assertFalse(FusionPlanner.rhythmHarmonyAllowed(a,b.copy(camelotKey="2B")))
        assertFalse(FusionPlanner.rhythmHarmonyAllowed(a,b.copy(keyConfidence=.2f)))
        assertFalse(FusionPlanner.rhythmHarmonyAllowed(a,null))
    }
    @Test fun incomingRenditionMismatchCannotBeatMatch() {
        val p=FusionPlanner.plan(pair().copy(incomingDurationMs=200_000)) as MixPlan
        assertFalse(p.beatLocked)
    }
}
