package com.lastwave.app.playback.neuralfuse

import com.lastwave.app.playback.automix.analysis.BeatGrid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.*

internal data class LoopCandidate(val startMs: Double, val lengthMs: Double)

/** Conservative percussion-rich full-audio candidate, NOT stem separation. */
internal object RhythmLoopFinder {
    fun find(pcm: FloatArray, rate: Int, startMs: Double, grid: BeatGrid): LoopCandidate? {
        if (rate !in 8000..192000 || grid.bpm !in 70f..180f || grid.confidence < .75f || grid.barConfidence < .45f) return null
        val beat = (grid.beatMs * rate / 1000).roundToInt()
        if (beat < 100) return null
        var pos = grid.downbeatAtOrAfter(startMs + 100)
        val end = startMs + pcm.size * 1000.0 / rate
        var best: LoopCandidate? = null
        var bestScore = 0.0
        while (pos + grid.barMs + 100 < end) {
            val offset = ((pos - startMs) * rate / 1000).roundToInt()
            if (offset >= 0 && offset + 4 * beat <= pcm.size) {
                var score = 0.0
                var accepted = true
                for (b in 0..3) {
                    val s = offset + b * beat
                    var attack = 0.0; var tail = 0.0
                    val split = (beat * .30).toInt()
                    for (i in 0 until beat) {
                        val x = pcm[s+i].toDouble()
                        if (i < split) attack += x*x else tail += x*x
                    }
                    val a = attack / split
                    val t = tail / (beat-split)
                    val contrast = a / (t + 1e-8)
                    if (!contrast.isFinite() || a < .00015 || contrast < 5.0) { accepted = false; break }
                    score += minOf(contrast, 40.0)
                }
                if (accepted && score > bestScore) { bestScore = score; best = LoopCandidate(pos, grid.barMs) }
            }
            pos += grid.barMs
        }
        return best
    }
}

/** Immutable bounded native-rate stereo loop. Prepare off the audio thread. */
class RhythmLoop private constructor(val sampleRate: Int, val frames: Int, internal val pcm: FloatArray) {
    companion object {
        fun create(source: FloatArray, sampleRate: Int, frames: Int): RhythmLoop? {
            if (sampleRate !in 8000..192000 || frames !in sampleRate/2..sampleRate*8 || source.size < frames*2) return null
            val data = source.copyOf(frames*2)
            if (data.any { !it.isFinite() }) return null
            val seam = (sampleRate / 1000).coerceAtLeast(2)
            for (i in 0 until seam) {
                val gain = i.toFloat() / (seam-1)
                for (c in 0..1) { data[i*2+c] *= gain; data[(frames-1-i)*2+c] *= gain }
            }
            return RhythmLoop(sampleRate,frames,data)
        }
    }
}

/** Renders a real, time-mapped source loop into incoming processed PCM. This is not a
 * shared output mixer. The incoming deck's downstream tempo and gain also affect the loop.
 * Strict near-unity ratio avoids significant pitch error. No per-buffer heap allocations.
 */
class NeuralFuseRhythmStage {
    private class Command(val loop: RhythmLoop, val startUs: Long, val lengthUs: Long, val ratio: Float) {
        @Volatile var rendered = false
    }
    private val command = AtomicReference<Command?>(null)
    val rendered: Boolean get() = command.get()?.rendered == true
    fun schedule(loop: RhythmLoop, startUs: Long, lengthUs: Long, ratio: Float): Boolean {
        clear()
        if (startUs < 0 || lengthUs !in 2_000_000L..30_000_000L || !ratio.isFinite() || abs(ratio-1f) > .01f) return false
        command.set(Command(loop,startUs,lengthUs,ratio)); return true
    }
    fun clear() { command.set(null) }
    fun process(output: ByteBuffer, channels: Int, rate: Int, mediaUs: Long) {
        val cmd = command.get() ?: return
        if (channels !in 1..2 || rate !in 8000..384000 || mediaUs < 0) return
        val original = output.order()
        output.order(ByteOrder.nativeOrder())
        try {
            val frames = output.remaining() / (4*channels)
            val base = output.position()
            for (i in 0 until frames) {
                val rel = mediaUs - cmd.startUs + i * 1_000_000.0 / rate
                if (rel <= 0.0 || rel >= cmd.lengthUs) continue
                val t = rel / cmd.lengthUs
                // Audible only across the middle of the handover; ramp both edges.
                val envelope = t * (1.0-t)
                val wet = (5.12 * envelope * envelope).toFloat()
                val phase = (rel / cmd.ratio * cmd.loop.sampleRate / 1_000_000.0) % cmd.loop.frames
                val k = phase.toInt(); val next = (k+1) % cmd.loop.frames; val f = (phase-k).toFloat()
                for (ch in 0 until channels) {
                    val index = base + (i*channels+ch)*4
                    val x = output.getFloat(index).let { if (it.isFinite()) it.coerceIn(-1f,1f) else 0f }
                    val loopCh = if (channels == 1) 0 else ch
                    val a = cmd.loop.pcm[k*2+loopCh]; val b = cmd.loop.pcm[next*2+loopCh]
                    val r = (a+(b-a)*f).coerceIn(-1f,1f)
                    // Convex local mix limits this sink's sample magnitude; not a master limiter.
                    output.putFloat(index,x*(1f-wet)+r*wet)
                }
                if (wet > .02f) cmd.rendered = true
            }
        } finally { output.order(original) }
    }
}
