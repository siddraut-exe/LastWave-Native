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

class IncomingBridgeTest {
    private val rate=8000
    private val grid=BeatGrid(120f,0.0,.9f,.8f)
    private val evidence=RhythmEvidence(grid,0,30000)
    private val plan=MixPlan(168000,0,12000,MixShape.CINEMATIC,TransitionStyle.PERCEPTUAL_FADE)
    private fun rhythm(hz: Double=80.0)=FloatArray(rate*30){i->
        val slot=(i/(rate/4));val t=(i%(rate/4)).toDouble()/rate
        val amp=doubleArrayOf(1.0,.0,.55,.0,.8,.3,.7,.0)[slot%8]
        (amp*sin(2*PI*hz*t)*exp(-t*55)).toFloat()
    }
    private fun tone(hz:Double=440.0)=FloatArray(rate*30){(.35*sin(2*PI*hz*it/rate)).toFloat()}
    private fun choose(b:IncomingBridge?,outHas:Boolean=false, out:Boolean=true,inc:Boolean=true, harmonic:Boolean=false,
                       source:Boolean?=false,outVoc:Boolean?=false,inVoc:Boolean?=false,timing:Boolean=true,p:MixPlan=plan)=
        IncomingBridgePolicy.choose(p,b,outHas,out,inc,harmonic,{_,_->source},{_,_->outVoc},{_,_->inVoc},timing)
    @Test fun beatlessOutroUsesIncomingSourceOnOutgoingDeck(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence))!!
        val c=choose(b)!!
        assertEquals(BridgeMode.RHYTHM,c.mode);assertEquals(RhythmDeck.OUTGOING,c.deck)
        assertTrue(c.monitorPair);assertEquals(168000.0,c.anchorMs,.001)
        assertTrue(c.endMs-c.startMs>8000);assertTrue(c.endMs<=plan.endOutMs)
    }
    @Test fun sameBpmDifferentMusicProducesDifferentPcm(){
        val a=IncomingBridgeComposer.prepare(rhythm(80.0),rate,0.0,listOf(evidence))!!.rhythm!!.loop
        val b=IncomingBridgeComposer.prepare(rhythm(125.0),rate,0.0,listOf(evidence))!!.rhythm!!.loop
        assertFalse(a.pcm.contentEquals(b.pcm));assertEquals(a.frames,b.frames)
    }
    @Test fun invalidSourceAndSilenceDoNotGenerate(){
        assertNull(IncomingBridgeComposer.prepare(FloatArray(rate*30),rate,0.0,listOf(evidence)))
        assertNull(IncomingBridgeComposer.prepare(floatArrayOf(Float.NaN),rate,0.0,listOf(evidence)))
        assertNull(IncomingBridgeComposer.prepare(rhythm(),0,0.0,listOf(evidence)))
    }
    @Test fun differentOutgoingRhythmUsesLateIncomingDeck(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence))!!
        val c=choose(b,outHas=true)!!
        assertEquals(RhythmDeck.INCOMING,c.deck);assertFalse(c.monitorPair);assertTrue(c.startMs>=6600)
    }
    @Test fun noRouteNoOverlayAndShortFallback(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence))!!
        assertNull(choose(b,out=false,inc=false));assertNull(choose(b,p=plan.copy(overlapMs=6000)))
    }
    @Test fun uncertainPairTimingOnlyUsesIncomingClock(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence))!!
        val c=choose(b,timing=false)!!;assertEquals(RhythmDeck.INCOMING,c.deck);assertFalse(c.monitorPair)
    }
    @Test fun tonalMotifRequiresHarmonyAndKnownSourceLyrics(){
        val b=IncomingBridgeComposer.prepare(tone(),rate,0.0,emptyList())!!
        assertNull(b.rhythm);assertNull(choose(b));assertNull(choose(b,harmonic=true,source=null))
        val c=choose(b,harmonic=true,outVoc=true)!!
        assertEquals(BridgeMode.TEXTURE,c.mode);assertEquals(RhythmDeck.OUTGOING,c.deck)
        assertEquals(8000L,c.endMs-c.startMs)
    }
    @Test fun vocalMotifOnlyWhenBothLiveVocalsAreAbsent(){
        val b=IncomingBridgeComposer.prepare(tone(),rate,0.0,emptyList())!!
        assertNull(choose(b,harmonic=true,source=true,outVoc=true));assertNull(choose(b,harmonic=true,source=true,inVoc=null))
        assertEquals(BridgeMode.VOCAL_MOTIF,choose(b,harmonic=true,source=true)!!.mode)
    }
    @Test fun overlappingSourceMotifIsRejected(){
        val b=IncomingBridgeComposer.prepare(tone(),rate,0.0,emptyList())!!
        val same=b.copy(textures=listOf(b.textures.first().copy(sourceStartMs=1000,sourceEndMs=6000)))
        assertNull(choose(same,harmonic=true))
    }
    @Test fun noInventedRhythmFromSustainedTone(){
        val b=IncomingBridgeComposer.prepare(tone(),rate,0.0,listOf(evidence))!!
        assertNull(b.rhythm);assertTrue(b.textures.isNotEmpty())
    }
    @Test fun rhythmRenderBoundariesAndChunkInvariant(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence))!!
        val c=choose(b)!!; val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleBridge(c))
        val n=rate*12; val all=ByteBuffer.allocate(n*8).order(ByteOrder.nativeOrder())
        stage.process(all,2,rate,plan.cueOutMs*1000);assertTrue(stage.rendered);assertTrue(stage.peak>.02f)
        val a=FloatArray(n*2);all.asFloatBuffer().get(a)
        assertTrue(a.take(rate*2/2).all{it==0f});assertTrue(a.takeLast(rate*2).all{it==0f})
        val chunk=FloatArray(n*2);assertTrue(stage.scheduleBridge(c))
        for(i in 0 until n step 800){val q=ByteBuffer.allocate(800*8).order(ByteOrder.nativeOrder());stage.process(q,2,rate,plan.cueOutMs*1000+i*125L);q.asFloatBuffer().get(chunk,i*2,1600)}
        assertTrue(a.indices.all{abs(a[it]-chunk[it])<1e-6f})
        stage.clear();assertFalse(stage.rendered);assertFalse(stage.armed)
    }
    @Test fun oneShotMotifDoesNotRepeatOrClip(){
        val b=IncomingBridgeComposer.prepare(tone(),rate,0.0,emptyList())!!
        val c=choose(b,harmonic=true)!!;val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleBridge(c))
        val n=rate*10;val all=ByteBuffer.allocate(n*8).order(ByteOrder.nativeOrder());val f=all.asFloatBuffer()
        for(i in 0 until f.capacity()) f.put(i,if(i%2==0)1f else -1f)
        stage.process(all,2,rate,c.startMs*1000)
        assertTrue(stage.rendered);assertTrue((0 until f.capacity()).all{abs(f.get(it))<=1f})
        assertTrue((rate*8*2 until f.capacity()).all{f.get(it)==if(it%2==0)1f else -1f})
        assertFalse(stage.scheduleBridge(c.copy(endMs=c.startMs+10000)))
    }
    @Test fun evidenceOutsideIncomingWindowCannotAuthorizeRhythm(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence.copy(endMs=40000)))
        assertNull(b?.rhythm)
    }
    @Test fun releaseStopsWithinFiftyMillisecondsAndCannotResume(){
        val b=IncomingBridgeComposer.prepare(rhythm(),rate,0.0,listOf(evidence))!!
        val c=choose(b)!!;val stage=NeuralFuseRhythmStage();assertTrue(stage.scheduleBridge(c))
        val before=ByteBuffer.allocate(rate*8).order(ByteOrder.nativeOrder());stage.process(before,2,rate,(c.startMs+2000)*1000)
        stage.fadeOut()
        val after=ByteBuffer.allocate(rate*8).order(ByteOrder.nativeOrder());stage.process(after,2,rate,(c.startMs+3000)*1000)
        assertFalse(stage.armed);val f=after.asFloatBuffer();assertTrue((rate/20*2 until f.capacity()).all{f.get(it)==0f})
        val later=ByteBuffer.allocate(rate*8).order(ByteOrder.nativeOrder());stage.process(later,2,rate,(c.startMs+4000)*1000)
        assertTrue((0 until later.asFloatBuffer().capacity()).all{later.asFloatBuffer().get(it)==0f})
    }
    @Test fun analysisCanBeCancelledBeforeFurtherComposition(){
        var checked=0;var stopped=false
        try{IncomingBridgeComposer.prepare(tone(),rate,0.0,emptyList()){if(++checked==3)throw java.util.concurrent.CancellationException()}}
        catch(e:java.util.concurrent.CancellationException){stopped=true}
        assertTrue(stopped);assertEquals(3,checked)
    }

}
