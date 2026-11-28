package com.lastwave.app.playback.automix

import com.lastwave.app.playback.neuralfuse.*
import com.lastwave.app.playback.automix.analysis.*
import com.lastwave.app.playback.automix.api.*
import com.lastwave.app.playback.automix.engine.MixPlan
import org.junit.Test
import org.junit.Assert.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class RhythmPolicyTest {
    private val a=RhythmEvidence(BeatGrid(115f,172000.0,.83f,.10f),160000,180000)
    private val b=RhythmEvidence(BeatGrid(120f,0.0,.86f,.05f),0,30000)
    private val fade=MixPlan(172000,0,8000,MixShape.CINEMATIC,TransitionStyle.SPECTRAL_SWEEP)
    private val locked=fade.copy(beatLocked=true,tempoRatio=115f/120f,outGrid=a.grid,inGrid=b.grid)
    @Test fun missingIncomingGridStillUsesOutgoingAccent() {
        val c=RhythmPolicy.choose(fade,a,null,false,true,false,true,true,true).choice!!
        assertEquals(RhythmDeck.OUTGOING,c.deck); assertEquals(RhythmKind.TRANSIENT,c.kind)
        assertTrue(c.endMs < fade.endOutMs)
    }
    @Test fun missingOutgoingGridStillUsesIncomingGeneratedAccent() {
        val c=RhythmPolicy.choose(fade,null,b,false,false,false,true,true,true).choice!!
        assertEquals(RhythmDeck.INCOMING,c.deck); assertEquals(RhythmKind.GENERATED,c.kind)
        assertTrue(c.startMs>4000); assertEquals(8000L,c.endMs)
    }
    @Test fun noEvidenceOrUnsupportedRouteNeverGenerates() {
        assertNull(RhythmPolicy.choose(fade,null,null,false,false,false,true,true,true).choice)
        assertNull(RhythmPolicy.choose(fade,a,b,true,true,true,true,false,false).choice)
        assertNull(RhythmPolicy.choose(fade,a,b,false,false,false,false,true,true).choice)
        assertNull(RhythmPolicy.choose(fade,a.copy(endMs=172500),b.copy(endMs=1000),false,false,false,true,true,true).choice)
    }
    @Test fun matchedPercussionDoesNotDependOnKeyLyricsOrBar() {
        val c=RhythmPolicy.choose(locked,a,b,true,true,false,true,true,true).choice!!
        assertEquals(RhythmKind.TRANSIENT,c.kind); assertEquals(RhythmDeck.INCOMING,c.deck)
        assertEquals(0L,c.startMs); assertEquals(locked.incomingTimeFor(locked.endOutMs),c.endMs)
    }
    @Test fun fullMelodicLoopStillNeedsVerifiedCompatibility() {
        val inc=a.copy(grid=a.grid.copy(downbeatMs=0.0),startMs=0,endMs=30000)
        val identical=locked.copy(tempoRatio=1f,inGrid=inc.grid)
        assertEquals(RhythmKind.SOURCE,RhythmPolicy.choose(identical,a,inc,true,true,true,true,true,true).choice!!.kind)
        assertEquals(RhythmKind.TRANSIENT,RhythmPolicy.choose(identical,a,inc,true,true,false,true,true,true).choice!!.kind)
    }
    @Test fun unsafeCrossDeckCueStillAllowsOneSidedRhythm() {
        val choice=RhythmPolicy.choose(locked,a,b,true,true,true,true,true,true,allowMatched=false).choice!!
        assertFalse(choice.crossDeck);assertTrue(choice.startMs>0)
        val shifted=b.copy(grid=b.grid.copy(downbeatMs=200.0))
        val downgraded=RhythmPolicy.choose(locked,a,shifted,true,true,true,true,true,true).choice!!
        assertFalse(downgraded.crossDeck)
    }
    @Test fun sourceLoopStageAndRouteDowngrade() {
        val grid=b.grid.copy(barConfidence=.9f)
        val out=b.copy(grid=grid.copy(downbeatMs=172000.0),startMs=160000,endMs=180000)
        val inc=b.copy(grid=grid)
        val plan=fade.copy(beatLocked=true,outGrid=out.grid,inGrid=inc.grid)
        val full=RhythmPolicy.choose(plan,out,inc,true,true,true,true,true,true).choice!!
        assertEquals(RhythmKind.SOURCE,full.kind);assertTrue(full.crossDeck)
        val rate=8000;val pcm=FloatArray(rate*2*2){i-> val t=(i/2%4000)/8000.0;(.8*sin(2*PI*75*t)*exp(-t*60)).toFloat()}
        val loop=RhythmLoop.create(pcm,rate,rate*2)!!; val stage=NeuralFuseRhythmStage()
        assertTrue(stage.scheduleChoice(loop,full,500.0))
        val buf=ByteBuffer.allocate(rate*8*8).order(ByteOrder.nativeOrder());stage.process(buf,2,rate,0)
        assertTrue(stage.rendered);assertTrue(stage.peak>.1f)
        val fallback=RhythmPolicy.choose(plan,out,inc,true,true,true,true,false,true).choice!!
        assertFalse(fallback.crossDeck);assertEquals(RhythmKind.GENERATED,fallback.kind)
    }
    @Test fun actualGeneratedPcmIsAudibleAndEnds() {
        val choice=RhythmPolicy.choose(fade,null,b,false,false,false,true,true,true).choice!!
        val loop=RhythmPercussion.generate(choice.grid.beatMs)!!
        val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleChoice(loop,choice))
        val rate=8000; val buf=ByteBuffer.allocate(rate*8*8).order(ByteOrder.nativeOrder())
        stage.process(buf,2,rate,0)
        val samples=buf.asFloatBuffer(); assertTrue(stage.rendered);assertTrue(stage.peak>.15f)
        assertTrue(stage.peakBins().any { it>150 });assertTrue((0 until rate*4*2).all{samples.get(it)==0f})
        assertTrue((0 until samples.capacity()).all{abs(samples.get(it))<=1f});assertEquals(0f,samples.get(0),0f)
        stage.clear();assertFalse(stage.rendered);assertTrue(stage.peakBins().isEmpty())
    }
    @Test fun actualShapedSourceAccentAndDifferentTempoMapping() {
        val rate=8000;val period=(rate*a.grid.beatMs/1000).roundToInt();val pcm=FloatArray(rate*20){ i -> val t=(i%period).toDouble()/rate;(.8*sin(2*PI*80*t)*exp(-t*50)).toFloat() }
        val grid=a.grid.copy(downbeatMs=160000.0)
        val transient=RhythmLoopFinder.transient(pcm,rate,160000.0,grid)!!
        val tone=FloatArray(rate*10){(.4*sin(2*PI*440*it/rate)).toFloat()}
        assertNull(RhythmLoopFinder.transient(tone,rate,160000.0,grid))
        val choice=RhythmPolicy.choose(locked,a,b,false,true,false,false,true,true).choice!!
        val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleChoice(transient,choice,grid.beatMs))
        val buf=ByteBuffer.allocate(rate*8*8).order(ByteOrder.nativeOrder());stage.process(buf,2,rate,0)
        assertTrue(stage.rendered);assertTrue(stage.peak>.1f)
        assertFalse(stage.scheduleChoice(transient,choice,800.0))
    }
    @Test fun nonzeroOffsetAndChunkedRenderingAgree() {
        val choice=RhythmChoice(RhythmDeck.INCOMING,RhythmKind.GENERATED,b.grid.copy(downbeatMs=217.0),1000,4000,1f)
        val loop=RhythmPercussion.generate(500.0)!!;val rate=8000
        val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleChoice(loop,choice))
        val one=ByteBuffer.allocate(rate*4*8).order(ByteOrder.nativeOrder());stage.process(one,2,rate,0)
        stage.scheduleChoice(loop,choice)
        val two=FloatArray(rate*4*2)
        for(i in 0 until rate*4 step 800){val part=ByteBuffer.allocate(800*8).order(ByteOrder.nativeOrder());stage.process(part,2,rate,i*125L);part.asFloatBuffer().get(two,i*2,1600)}
        assertTrue(two.indices.all { abs(two[it]-one.asFloatBuffer().get(it))<1e-6f })
    }
    @Test fun generatedAccentsHaveNoClippingWithLoudAudio() {
        val c=RhythmChoice(RhythmDeck.INCOMING,RhythmKind.GENERATED,b.grid,0,4000,1f)
        val s=NeuralFuseRhythmStage();assertTrue(s.scheduleChoice(RhythmPercussion.generate(500.0)!!,c))
        val buf=ByteBuffer.allocate(8000*4*8).order(ByteOrder.nativeOrder());val f=buf.asFloatBuffer();for(i in 0 until f.capacity())f.put(i,if(i%2==0)1f else -1f)
        s.process(buf,2,8000,0);assertTrue((0 until f.capacity()).all{abs(f.get(it))<=1f})
    }
    @Test fun localRecoveryRejectsUnrhythmicInputs() {
        val rate=8000;val rng=kotlin.random.Random(9283)
        val noise=FloatArray(rate*20){rng.nextFloat()*.3f-.15f}
        val tone=FloatArray(rate*20){(.3*sin(2*PI*440*it/rate)).toFloat()}
        assertTrue(TrackAnalyzer.localRhythm(noise,rate,0.0,true).isEmpty())
        assertTrue(TrackAnalyzer.localRhythm(tone,rate,0.0,false).isEmpty())
    }
    @Test fun localRecoveryIgnoresSilentTailAndRejectsSilence() {
        val rate=8000; val pcm=FloatArray(rate*32){i -> if(i<rate*26){val t=(i%4000)/8000.0;(.8*sin(2*PI*75*t)*exp(-t*60)).toFloat()}else 0f}
        val ev=TrackAnalyzer.localRhythm(pcm,rate,0.0,true)
        assertTrue(ev.isNotEmpty());assertTrue(ev.any{abs(it.grid.bpm-120)<2})
        assertTrue(TrackAnalyzer.localRhythm(FloatArray(rate*20),rate,0.0,true).isEmpty())
    }
}
