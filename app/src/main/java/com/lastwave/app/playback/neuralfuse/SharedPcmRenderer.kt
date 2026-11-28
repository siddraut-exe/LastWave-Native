package com.lastwave.app.playback.neuralfuse

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.exp

/** Offline/shared-clock reference. Inputs are pre-aligned stereo float PCM at one sample rate.
 * No Android sink integration. The render callback owns one instance; callers prepare arrays off-thread.
 */
class SharedPcmRenderer(private val sampleRate: Int, private val totalFrames: Int,
                        private val rhythm: FloatArray? = null,
                        private val ceiling: Float = .90f) {
    init {
        require(sampleRate in 8000..192000 && totalFrames > 1 && ceiling in .1f..1f)
        require(rhythm == null || rhythm.size >= 8 && rhythm.size % 2 == 0 && rhythm.size.toLong() <= sampleRate * 2L * 16L)
    }
    private val loop = rhythm?.copyOf()?.also { data ->
        val frames = data.size / 2
        val seam = minOf(frames / 2, (sampleRate * .003).toInt().coerceAtLeast(2))
        for (i in 0 until seam) {
            val gain = i.toFloat() / (seam - 1)
            for (channel in 0..1) {
                data[i * 2 + channel] *= gain
                data[(frames - 1 - i) * 2 + channel] *= gain
            }
        }
    }
    private var frame = 0
    private var limiter = 1f
    private val release = (1 - exp(-1.0 / (sampleRate * .075))).toFloat()
    var peak: Float = 0f
        private set
    val renderedFrames: Int get() = frame
    // One gain per stereo frame, instant attenuation and slow release. Not lookahead/true-peak.
    fun render(outgoing: FloatArray, incoming: FloatArray, output: FloatArray, frames: Int) {
        require(frames in 0..(totalFrames-frame) && frames <= outgoing.size/2 && frames <= incoming.size/2 && frames <= output.size/2)
        for (i in 0 until frames) {
            val t = frame.toDouble() / (totalFrames - 1)
            val s = t*t*(3-2*t)
            val a = cos(s*PI/2).toFloat()
            val b = sin(s*PI/2).toFloat()
            val r = if (loop != null) (.45 * sin(t*PI)*sin(t*PI)).toFloat() else 0f
            // Avoid full-level duplication of the outgoing sample loop.
            val aGain = a * (1-r)
            val bGain = b * (1-r*.45f)
            val j = i*2
            val k = if (loop == null) 0 else (frame % (loop.size/2))*2
            val left = safe(outgoing[j])*aGain + safe(incoming[j])*bGain + (loop?.get(k)?.let(::safe) ?: 0f)*r
            val right = safe(outgoing[j+1])*aGain + safe(incoming[j+1])*bGain + (loop?.get(k+1)?.let(::safe) ?: 0f)*r
            val samplePeak = maxOf(abs(left),abs(right))
            val wanted = if (samplePeak > ceiling) ceiling/samplePeak else 1f
            limiter = if (wanted < limiter) wanted else minOf(wanted, limiter + (wanted-limiter)*release)
            output[j] = left*limiter
            output[j+1] = right*limiter
            peak = maxOf(peak, abs(output[j]), abs(output[j+1]))
            frame++
        }
    }
    private fun safe(sample: Float): Float = if(sample.isFinite()) sample.coerceIn(-1f,1f) else 0f
}
