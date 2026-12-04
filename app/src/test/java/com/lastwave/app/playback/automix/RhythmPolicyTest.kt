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
        assertEquals(RhythmDeck.OUTGOING,c.deck); assertEquals(RhythmKind.ADAPTIVE,c.kind)
        assertTrue(c.endMs < fade.endOutMs)
    }
    @Test fun missingOutgoingGridDoesNotSubstituteIncomingRhythm() {
        assertNull(RhythmPolicy.choose(fade,null,b,false,false,false,true,true,true).choice)
    }
    @Test fun noEvidenceOrUnsupportedRouteNeverGenerates() {
        assertNull(RhythmPolicy.choose(fade,null,null,false,false,false,true,true,true).choice)
        assertNull(RhythmPolicy.choose(fade,a,b,true,true,true,true,false,false).choice)
        assertNull(RhythmPolicy.choose(fade,a,b,false,false,false,false,true,true).choice)
        assertNull(RhythmPolicy.choose(fade,a.copy(endMs=172500),b.copy(endMs=1000),false,false,false,true,true,true).choice)
    }
    @Test fun matchedPercussionDoesNotDependOnKeyLyricsOrBar() {
        val c=RhythmPolicy.choose(locked,a,b,true,true,false,true,true,true).choice!!
        assertEquals(RhythmKind.ADAPTIVE,c.kind); assertEquals(RhythmDeck.INCOMING,c.deck)
        assertEquals(0L,c.startMs); assertEquals(locked.incomingTimeFor(locked.endOutMs),c.endMs)
    }
    @Test fun fullMelodicLoopStillNeedsVerifiedCompatibility() {
        val inc=a.copy(grid=a.grid.copy(downbeatMs=0.0),startMs=0,endMs=30000)
        val identical=locked.copy(tempoRatio=1f,inGrid=inc.grid)
        assertEquals(RhythmKind.SOURCE,RhythmPolicy.choose(identical,a,inc,true,true,true,true,true,true).choice!!.kind)
        assertEquals(RhythmKind.ADAPTIVE,RhythmPolicy.choose(identical,a,inc,true,true,false,true,true,true).choice!!.kind)
    }
    @Test fun unsafeCrossDeckCueStillAllowsOneSidedRhythm() {
        val choice=RhythmPolicy.choose(locked,a,b,true,true,true,true,true,true,allowMatched=false).choice!!
        assertFalse(choice.crossDeck);assertEquals(RhythmDeck.OUTGOING,choice.deck)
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
        assertNull(RhythmPolicy.choose(plan,out,inc,true,true,true,true,false,true).choice)
    }
    private fun texture(grid: BeatGrid, frequency: Double = 80.0, pattern: DoubleArray = doubleArrayOf(1.0,.0,.5,.0,.85,.35,.6,.0)): RhythmLoop? {
        val rate=8000; val half=grid.beatMs*rate/2000
        val pcm=FloatArray(rate*12){i ->
            val slot=floor(i/half).toInt();val t=(i-slot*half)/rate
            (pattern[slot%8]*sin(2*PI*frequency*t)*exp(-t*55)).toFloat()
        }
        return RhythmPercussion.adapt(pcm,rate,grid.downbeatMs,grid)
    }
    @Test fun actualAdaptivePcmIsAudibleAndEnds() {
        val choice=RhythmPolicy.choose(fade,a,null,false,false,false,true,true,true).choice!!
        val loop=texture(choice.grid)!!
        val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleChoice(loop,choice,choice.grid.beatMs))
        val rate=8000; val buf=ByteBuffer.allocate(rate*8*8).order(ByteOrder.nativeOrder())
        stage.process(buf,2,rate,choice.startMs*1000)
        val samples=buf.asFloatBuffer(); assertTrue(stage.rendered);assertTrue(stage.peak>.1f)
        assertTrue(stage.peakBins().any { it>100 });assertTrue((rate*5*2 until samples.capacity()).all{samples.get(it)==0f})
        assertTrue((0 until samples.capacity()).all{abs(samples.get(it))<=1f});assertEquals(0f,samples.get(0),0f)
        stage.clear();assertFalse(stage.rendered);assertTrue(stage.peakBins().isEmpty())
    }
    @Test fun sameBpmDifferentSourceProducesDifferentRhythm() {
        val x=texture(b.grid,75.0)!!;val y=texture(b.grid,125.0,doubleArrayOf(.5,.2,1.0,.0,.3,.0,.9,.6))!!
        assertEquals(x.frames,y.frames)
        val mse=x.pcm.indices.map { (x.pcm[it]-y.pcm[it]).pow(2) }.average()
        assertTrue(mse>.001)
        assertTrue(x.pcm.contentEquals(texture(b.grid,75.0)!!.pcm))
    }
    @Test fun adaptivePatternPreservesSourceOffbeats() {
        val loop=texture(b.grid)!!;val half=loop.frames/8
        fun rms(slot:Int) = (slot*half*2 until (slot+1)*half*2).map { loop.pcm[it]*loop.pcm[it] }.average()
        assertTrue(rms(0)>rms(1)+.001);assertTrue(rms(5)>rms(7)+.001)
        assertTrue(rms(2)<rms(0))
    }
    @Test fun adaptiveRejectsSilenceAndSteadyTone() {
        assertNull(RhythmPercussion.adapt(FloatArray(8000*12),8000,0.0,b.grid))
        assertNull(RhythmPercussion.adapt(FloatArray(8000*12){(.4*sin(2*PI*440*it/8000)).toFloat()},8000,0.0,b.grid))
    }
    @Test fun preparedSourceNeverPlaysBeforeItsCue() {
        val choice=RhythmChoice(RhythmDeck.OUTGOING,RhythmKind.ADAPTIVE,b.grid,5000,9000,1f)
        val stage=NeuralFuseRhythmStage();val rate=8000
        assertTrue(stage.scheduleChoice(texture(b.grid)!!,choice,b.grid.beatMs))
        val before=ByteBuffer.allocate(rate*4*8).order(ByteOrder.nativeOrder())
        stage.process(before,2,rate,0L)
        assertFalse(stage.rendered)
        assertTrue((0 until before.asFloatBuffer().capacity()).all { before.asFloatBuffer().get(it)==0f })
        val during=ByteBuffer.allocate(rate*4*8).order(ByteOrder.nativeOrder())
        stage.process(during,2,rate,5000000L)
        assertTrue(stage.rendered)
        assertTrue(stage.peak>.1f)
    }
    @Test fun matchedAdaptiveUsesOutgoingTempoMapping() {
        val choice=RhythmPolicy.choose(locked,a,b,false,false,false,true,true,true).choice!!
        assertTrue(choice.crossDeck);assertEquals(RhythmKind.ADAPTIVE,choice.kind)
        val stage=NeuralFuseRhythmStage(); val loop=texture(a.grid)!!
        assertFalse(stage.scheduleChoice(loop,choice));assertTrue(stage.scheduleChoice(loop,choice,a.grid.beatMs))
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
        val choice=RhythmChoice(RhythmDeck.INCOMING,RhythmKind.ADAPTIVE,b.grid.copy(downbeatMs=217.0),1000,4000,1f)
        val loop=texture(b.grid)!!;val rate=8000
        val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleChoice(loop,choice,500.0))
        val one=ByteBuffer.allocate(rate*4*8).order(ByteOrder.nativeOrder());stage.process(one,2,rate,0)
        stage.scheduleChoice(loop,choice,500.0)
        val two=FloatArray(rate*4*2)
        for(i in 0 until rate*4 step 800){val part=ByteBuffer.allocate(800*8).order(ByteOrder.nativeOrder());stage.process(part,2,rate,i*125L);part.asFloatBuffer().get(two,i*2,1600)}
        assertTrue(two.indices.all { abs(two[it]-one.asFloatBuffer().get(it))<1e-6f })
    }
    @Test fun adaptiveAccentsHaveNoClippingWithLoudAudio() {
        val c=RhythmChoice(RhythmDeck.INCOMING,RhythmKind.ADAPTIVE,b.grid,0,4000,1f)
        val s=NeuralFuseRhythmStage();assertTrue(s.scheduleChoice(texture(b.grid)!!,c,500.0))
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
