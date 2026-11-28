package com.lastwave.app.playback.automix

import com.lastwave.app.playback.neuralfuse.*
import com.lastwave.app.playback.automix.analysis.BeatGrid
import org.junit.Test
import org.junit.Assert.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class NeuralFuseTest {
    @Test fun continuityPolicyAllCombinations() {
        for (handed in listOf(false,true)) {
            assertEquals(ContinuityAction.HOLD_OUTGOING, ContinuityPolicy.action(false,false,handed,false))
            assertEquals(ContinuityAction.MIX, ContinuityPolicy.action(true,false,handed,false))
            assertEquals(ContinuityAction.WAIT_INCOMING, ContinuityPolicy.action(false,true,handed,false))
            assertEquals(ContinuityAction.FINISH, ContinuityPolicy.action(true,true,handed,false))
            assertEquals(ContinuityAction.FINISH, ContinuityPolicy.action(false,true,handed,true))
            assertEquals(if(handed) ContinuityAction.FINISH else ContinuityAction.ABORT,ContinuityPolicy.action(false,false,handed,true))
        }
    }
    @Test fun loopFinderAcceptsDrumsAndRejectsSustainedTone() {
        val rate=8000; val n=rate*8
        val grid=BeatGrid(120f,0.0,.9f,.9f)
        val drums=FloatArray(n) { i -> val t=(i%4000)/8000.0; (.8*sin(2*PI*75*t)*exp(-t*60)).toFloat() }
        val tone=FloatArray(n) { (.5*sin(2*PI*440*it/rate)).toFloat() }
        assertTrue(RhythmLoopFinder.find(drums,rate,0.0,grid)!=null)
        assertTrue(RhythmLoopFinder.find(tone,rate,0.0,grid)==null)
        assertTrue(RhythmLoopFinder.find(FloatArray(n),rate,0.0,grid)==null)
        assertTrue(RhythmLoopFinder.find(drums,rate,0.0,grid.copy(confidence=.2f))==null)
    }
    private fun loop(): RhythmLoop = RhythmLoop.create(FloatArray(16000*2){ i -> if(i%2==0) .7f else -.7f },8000,16000)!!
    private fun buf(n:Int)=ByteBuffer.allocate(n*8).order(ByteOrder.nativeOrder())
    @Test fun actualOverlayAndBoundedSamples() {
        val stage=NeuralFuseRhythmStage();assertTrue(stage.schedule(loop(),0,4_000_000,1f))
        val buffer=buf(32000); stage.process(buffer,2,8000,0)
        val f=buffer.asFloatBuffer();assertTrue(stage.rendered); assertTrue((0 until f.capacity()).any{abs(f.get(it))>.1f})
        assertEquals(0f,f.get(0),0f); assertTrue((0 until f.capacity()).all{abs(f.get(it))<=1f})
        stage.clear();val fresh=buf(800);stage.process(fresh,2,8000,1_000_000);assertFalse(stage.rendered);assertTrue((0 until 1600).all{fresh.asFloatBuffer().get(it)==0f})
    }
    @Test fun overlayChunkIndependent() {
        val stage=NeuralFuseRhythmStage(); stage.schedule(loop(),1000,4_000_000,1f)
        val one=buf(32000);stage.process(one,2,8000,0)
        val two=FloatArray(64000);stage.schedule(loop(),1000,4_000_000,1f)
        for(i in 0 until 32000 step 800){ val part=buf(800);stage.process(part,2,8000,i*125L);part.asFloatBuffer().get(two,i*2,1600) }
        assertTrue((0 until 64000).all{abs(one.asFloatBuffer().get(it)-two[it])<1e-6f})
    }
    @Test fun unsupportedRatioAndInvalidLoopRejected() {
        val stage=NeuralFuseRhythmStage();assertFalse(stage.schedule(loop(),0,4_000_000,1.06f));assertFalse(stage.schedule(loop(),0,4_000_000,Float.NaN))
        assertTrue(RhythmLoop.create(FloatArray(8000){Float.NaN},8000,4000)==null)
        assertTrue(RhythmLoop.create(FloatArray(100),8000,4000)==null)
    }
    @Test fun overlayResamplesAndPreservesBufferPosition() {
        val stage=NeuralFuseRhythmStage();assertTrue(stage.schedule(loop(),0,4_000_000,1f));val b=ByteBuffer.allocate(10000*4).order(ByteOrder.BIG_ENDIAN);b.position(4);stage.process(b,1,16000,1_000_000)
        assertEquals(4,b.position());assertEquals(ByteOrder.BIG_ENDIAN,b.order());assertTrue(stage.rendered)
    }
}
