package com.lastwave.app.playback.neuralfuse

import com.lastwave.app.playback.automix.analysis.BeatGrid
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.math.*

internal data class LoopCandidate(val startMs: Double, val lengthMs: Double)

/** Conservative percussion-rich full-audio candidate, NOT stem separation. */
internal object RhythmLoopFinder {
    fun find(pcm: FloatArray, rate: Int, startMs: Double, grid: BeatGrid): LoopCandidate? {
        if (rate !in 8000..192000 || grid.bpm !in 70f..180f || !(grid.confidence >= .75f) || !(grid.barConfidence >= .45f)) return null
        val beat = (grid.beatMs * rate / 1000).roundToInt()
        if (beat < 100 || !grid.downbeatMs.isFinite()) return null
        val end = startMs + pcm.size * 1000.0 / rate
        // Prefer a musical four-beat loop, then two/eight beats. One-beat samples
        // are kept for the separately classified transient path.
        for (count in listOf(4, 2, 8)) {
            var pos = grid.downbeatAtOrAfter(startMs + 100)
            var best: LoopCandidate? = null
            var bestScore = 0.0
            while (pos + count * grid.beatMs + 100 < end) {
                val offset = ((pos - startMs) * rate / 1000).roundToInt()
                if (offset >= 0 && offset + count * beat <= pcm.size) {
                    var score = 0.0; var hits = 0
                    for (b in 0 until count) {
                        val s = offset + b * beat
                        var attack = 0.0; var tail = 0.0
                        val split = (beat * .30).toInt()
                        for (i in 0 until beat) {
                            val x = pcm[s+i].toDouble()
                            if (i < split) attack += x*x else tail += x*x
                        }
                        val a = attack / split; val t = tail / (beat-split)
                        val contrast = a / (t + 1e-8)
                        if (contrast.isFinite() && a >= .00015 && contrast >= 4.0) {
                            hits++; score += minOf(contrast,40.0)
                        }
                    }
                    if (hits >= (count*.75).toInt().coerceAtLeast(2) && score > bestScore) {
                        bestScore = score; best = LoopCandidate(pos, count * grid.beatMs)
                    }
                }
                pos += grid.barMs
            }
            if (best != null) return best
        }
        return null
    }
    fun transient(pcm: FloatArray, rate: Int, startMs: Double, grid: BeatGrid): RhythmLoop? {
        if (rate !in 8000..48000 || grid.bpm !in 70f..180f || !(grid.confidence >= .60f) || !grid.downbeatMs.isFinite()) return null
        val beat = (grid.beatMs * rate / 1000).roundToInt()
        val hit = (rate * .12).roundToInt()
        val search = (rate * .035).roundToInt()
        var pos = grid.downbeatMs + ceil((startMs+100-grid.downbeatMs)/grid.beatMs)*grid.beatMs
        var best = -1; var bestScore = 0.0
        while (pos + grid.beatMs < startMs + pcm.size*1000.0/rate) {
            val offset = ((pos-startMs)*rate/1000).roundToInt()
            val s = offset-search
            if (s >= 0 && offset+beat <= pcm.size) {
                var attack = 0.0; var tail = 0.0
                for (i in offset until offset+hit) attack += pcm[i]*pcm[i]
                for (i in offset+hit until offset+beat) tail += pcm[i]*pcm[i]
                val a=attack/hit; val contrast=a/(tail/(beat-hit)+1e-8)
                if (a > .0003 && contrast > 3.0 && a*min(contrast,20.0)>bestScore) {
                    bestScore=a*min(contrast,20.0); best=offset
                }
            }
            pos += grid.beatMs
        }
        if (best < 0) return null
        // Extract only a short low-passed attack, zero-pad to one beat. This is
        // a shaped source accent, not an isolated drum stem.
        val data=FloatArray(beat*2*2)
        var low=0.0; val alpha=1-exp(-2*PI*180/rate)
        var peak=0f
        for (i in 0 until hit) {
            low += alpha*(pcm[best+i]-low)
            val t=i.toDouble()/rate
            val v=(low*min(1.0,t*500)*exp(-t*18)*min(1.0,(hit-i).toDouble()/(rate*.008))).toFloat()
            data[i*2]=v;data[i*2+1]=v;peak=max(peak,abs(v))
        }
        if (peak < .025f) return null
        val gain=min(4f,.82f/peak)
        for(i in 0 until beat*2) {data[i]*=gain;data[beat*2+i]=data[i]}
        return RhythmLoop.create(data,rate,beat*2)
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

/** Renders a bounded PCM rhythm on the selected processed deck. This is not a shared
 * output mixer; deck gain and downstream time stretch still apply. No audio-thread allocations.
 */
class NeuralFuseRhythmStage {
    private class Command(val loop: RhythmLoop, val startUs: Long, val lengthUs: Long, val ratio: Float, val anchorUs: Long, val peakWet: Float, val kind: RhythmKind, val repeat: Boolean = true) {
        @Volatile var releaseRequested = false
        var releaseAtUs = Double.NaN // owned by the audio thread
        @Volatile var rendered = false
        @Volatile var peak = 0f
        val peaks = AtomicIntegerArray(48)
    }
    private val command = AtomicReference<Command?>(null)
    val rendered: Boolean get() = command.get()?.rendered == true
    val peak: Float get() = command.get()?.peak ?: 0f
    val armed: Boolean get() = command.get() != null
    /** Actual rendered peak buckets across the rhythm window, not synthetic waveform. */
    fun peakBins(): List<Int> = command.get()?.let { c -> List(c.peaks.length()) { c.peaks.get(it) } }.orEmpty()
    fun schedule(loop: RhythmLoop, startUs: Long, lengthUs: Long, ratio: Float): Boolean {
        clear()
        if (startUs < 0 || lengthUs !in 2_000_000L..30_000_000L || !ratio.isFinite() || abs(ratio-1f) > .01f) return false
        command.set(Command(loop,startUs,lengthUs,ratio,startUs,.32f,RhythmKind.SOURCE)); return true
    }
    internal fun scheduleChoice(loop: RhythmLoop, choice: RhythmChoice, sourceBeatMs: Double? = null): Boolean {
        clear()
        val lengthUs = (choice.endMs-choice.startMs)*1000
        val originalBeat = sourceBeatMs ?: return false
        if (!originalBeat.isFinite() || originalBeat <= 0 || choice.grid.bpm !in 70f..180f) return false
        val nominalRatio = choice.grid.beatMs / originalBeat
        val limit = if (choice.kind == RhythmKind.SOURCE) .01 else .065
        if (!nominalRatio.isFinite() || abs(nominalRatio-1.0)>limit) return false
        val loopMs = loop.frames*1000.0/loop.sampleRate
        val beats = (loopMs/originalBeat).roundToInt()
        if (beats !in 1..8 || abs(loopMs/beats-originalBeat)>3.0) return false
        // Correct the sub-sample rounding of the original loop to avoid accumulating drift.
        val ratio = (choice.grid.beatMs*beats/loopMs).toFloat()
        if (choice.startMs < 0 || lengthUs !in 1_500_000L..32_000_000L || !ratio.isFinite() || ratio<=0f) return false
        if (!choice.grid.downbeatMs.isFinite()) return false
        val wet = if (choice.kind == RhythmKind.SOURCE) .48f else .56f
        command.set(Command(loop,choice.startMs*1000,lengthUs,ratio,(choice.grid.downbeatMs*1000).roundToLong(),wet,choice.kind))
        return true
    }
    internal fun scheduleBridge(placement: BridgePlacement): Boolean {
        clear()
        val length = placement.endMs-placement.startMs
        if (placement.startMs < 0 || length !in 2500L..30000L ||
            !placement.anchorMs.isFinite() || !placement.periodRatio.isFinite() ||
            placement.periodRatio !in .90..1.10) return false
        val rhythmic = placement.mode == BridgeMode.RHYTHM
        if (!rhythmic && length > placement.material.frames*1000L/placement.material.sampleRate) return false
        command.set(Command(placement.material,placement.startMs*1000,length*1000,
            placement.periodRatio.toFloat(),(placement.anchorMs*1000).roundToLong(),
            if (rhythmic) .23f else .16f,RhythmKind.ADAPTIVE,repeat=rhythmic))
        return true
    }
    /** Soft release for clock drift on an otherwise live sink. Seek/flush use clear(). */
    internal fun fadeOut() { command.get()?.releaseRequested = true }
    fun clear() { command.set(null) }
    fun process(output: ByteBuffer, channels: Int, rate: Int, mediaUs: Long) {
        val cmd = command.get() ?: return
        if (channels !in 1..2 || rate !in 8000..384000 || mediaUs < 0) return
        val original = output.order()
        output.order(ByteOrder.nativeOrder())
        try {
            val frames = output.remaining() / (4*channels)
            val base = output.position()
            var localPeak = cmd.peak
            var bin = -1; var binPeak = 0
            for (i in 0 until frames) {
                val nowUs = mediaUs + i * 1_000_000.0 / rate
                if (cmd.releaseRequested && !cmd.releaseAtUs.isFinite()) {
                    if (nowUs <= cmd.startUs || nowUs >= cmd.startUs+cmd.lengthUs) {
                        command.compareAndSet(cmd,null); break
                    }
                    cmd.releaseAtUs=nowUs
                }
                val release = if(cmd.releaseAtUs.isFinite()) (1.0-(nowUs-cmd.releaseAtUs)/50_000).coerceIn(0.0,1.0) else 1.0
                if (release<=0.0) { command.compareAndSet(cmd,null); break }
                val rel = nowUs - cmd.startUs
                if (rel <= 0.0 || rel >= cmd.lengthUs) continue
                val t = rel / cmd.lengthUs
                val currentBin = (t*cmd.peaks.length()).toInt().coerceIn(0,cmd.peaks.length()-1)
                if (currentBin != bin) {
                    if (bin >= 0 && binPeak > cmd.peaks.get(bin)) cmd.peaks.set(bin,binPeak)
                    bin=currentBin; binPeak=cmd.peaks.get(bin)
                }
                // Audible only across the middle of the handover; ramp both edges.
                val envelope = t * (1.0-t)
                val wet = (16 * cmd.peakWet * envelope * envelope * release).toFloat()
                val rawPhase = ((mediaUs - cmd.anchorUs + i * 1_000_000.0 / rate) / cmd.ratio * cmd.loop.sampleRate / 1_000_000.0)
                if (!cmd.repeat && (rawPhase < 0 || rawPhase >= cmd.loop.frames)) continue
                val phase = if (cmd.repeat) ((rawPhase % cmd.loop.frames) + cmd.loop.frames) % cmd.loop.frames else rawPhase
                val k = phase.toInt(); val next = if(cmd.repeat) (k+1) % cmd.loop.frames else min(k+1,cmd.loop.frames-1); val f = (phase-k).toFloat()
                for (ch in 0 until channels) {
                    val index = base + (i*channels+ch)*4
                    val x = output.getFloat(index).let { if (it.isFinite()) it.coerceIn(-1f,1f) else 0f }
                    val loopCh = if (channels == 1) 0 else ch
                    val a = cmd.loop.pcm[k*2+loopCh]; val b = cmd.loop.pcm[next*2+loopCh]
                    val r = (a+(b-a)*f).coerceIn(-1f,1f)
                    // Convex local mix limits this sink's sample magnitude; not a master limiter.
                    // Duck only as much as needed for the added sample; preserve music between hits.
                    val added = r*wet
                    output.putFloat(index,(x*(1f-abs(added))+added).coerceIn(-1f,1f))
                    localPeak=max(localPeak,abs(added))
                    binPeak=max(binPeak,(abs(added)*1000).roundToInt())
                }
            }
            if (bin >= 0 && binPeak > cmd.peaks.get(bin)) cmd.peaks.set(bin,binPeak)
            cmd.peak=localPeak
            if (localPeak>.002f) cmd.rendered=true
        } finally { output.order(original) }
    }
}
