package com.lastwave.app.playback.neuralfuse

import com.lastwave.app.playback.automix.analysis.BeatGrid
import com.lastwave.app.playback.automix.engine.MixPlan
import kotlin.math.*

/** Local timing is usable only inside the decoded interval; never extrapolate across a long outro. */
internal data class RhythmEvidence(val grid: BeatGrid, val startMs: Long, val endMs: Long) {
    fun covers(start: Long, end: Long): Boolean = grid.bpm in 70f..180f &&
        grid.confidence >= .60f && grid.downbeatMs.isFinite() && end > start &&
        start >= startMs - 100 && end <= endMs + 100
}

internal enum class RhythmKind(val label: String) {
    SOURCE("Source rhythm loop"), TRANSIENT("Source percussion accents"), ADAPTIVE("Source-adaptive rhythm")
}
internal enum class RhythmDeck { OUTGOING, INCOMING }
internal data class RhythmChoice(val deck: RhythmDeck, val kind: RhythmKind, val grid: BeatGrid,
    val startMs: Long, val endMs: Long, val ratio: Float, val crossDeck: Boolean = false)
internal data class RhythmDecision(val choice: RhythmChoice? = null, val reason: String)

/** Does not change the transport plan. Unmatched tracks use only a short, one-sided accent;
 * never lay an outgoing periodic beat over an unverified incoming beat grid. */
internal object RhythmPolicy {
    fun choose(plan: MixPlan, out: RhythmEvidence?, inc: RhythmEvidence?,
               source: Boolean, transient: Boolean, sourceSafe: Boolean, adaptive: Boolean,
               outRoute: Boolean, inRoute: Boolean, allowMatched: Boolean = true): RhythmDecision {
        if (plan.overlapMs < 3000) return RhythmDecision(reason = "Overlap too short for rhythm")
        if (!outRoute && !inRoute) return RhythmDecision(reason = "Processed PCM route unavailable")
        val oStart = plan.cueOutMs; val oEnd = plan.endOutMs
        val iStart = plan.cueInMs; val iEnd = plan.incomingTimeFor(oEnd)
        val matched = allowMatched && plan.beatLocked && abs(plan.tempoRatio - 1f) <= .06f &&
            out?.covers(oStart, oEnd) == true && inc?.covers(iStart, iEnd) == true &&
            agrees(out.grid,plan.outGrid,oStart,oEnd) && agrees(inc.grid,plan.inGrid,iStart,iEnd)
        if (matched && inRoute && outRoute) {
            val kind = when {
                source && sourceSafe && abs(plan.tempoRatio-1f) <= .01f -> RhythmKind.SOURCE
                adaptive -> RhythmKind.ADAPTIVE
                transient -> RhythmKind.TRANSIENT
                else -> null
            }
            if (kind != null) return RhythmDecision(RhythmChoice(RhythmDeck.INCOMING, kind, inc!!.grid,
                iStart, iEnd, plan.tempoRatio, crossDeck = true), "Matched rhythm prepared")
        }
        // With unverified cross-deck timing, keep the original song's rhythm on
        // its own deck. Never substitute the incoming song or a generic beat.
        val early = oStart + (plan.overlapMs*.55).roundToLong()
        if (outRoute && out?.covers(oStart, early) == true && early-oStart >= 1500 && (transient || adaptive)) {
            return RhythmDecision(RhythmChoice(RhythmDeck.OUTGOING,
                if (adaptive) RhythmKind.ADAPTIVE else RhythmKind.TRANSIENT, out.grid,
                oStart, early, 1f), "Outgoing source rhythm (not beatmatched across tracks)")
        }
        return RhythmDecision(reason = when {
            out == null -> "No reliable outgoing rhythm at this cue"
            !adaptive && !transient -> "No prepared outgoing rhythm buffer"
            else -> "No verified rhythm within this cue or supported deck"
        })
    }
    private fun agrees(local: BeatGrid, planned: BeatGrid?, start: Long, end: Long): Boolean {
        if (planned == null || planned.bpm !in 70f..180f || !planned.downbeatMs.isFinite()) return false
        if (abs(local.bpm/planned.bpm-1f)>.01f) return false
        return listOf(start,end).all { t ->
            val plannedBeat=planned.downbeatMs+round((t-planned.downbeatMs)/planned.beatMs)*planned.beatMs
            val phase=(plannedBeat-local.downbeatMs)/local.beatMs
            abs(phase-round(phase))*local.beatMs <= 40.0
        }
    }
}

/** Source-conditioned four-beat texture. No synthetic drum oscillator, noise or
 * incoming-song audio. Keep the actual accents, including offbeats and their
 * relative levels. Frequency shaping reduces (but cannot isolate) melodic content.
 * Run only on the analysis worker, never during the transition or audio callback.
 */
internal object RhythmPercussion {
    fun adapt(pcm: FloatArray, rate: Int, startMs: Double, grid: BeatGrid): RhythmLoop? {
        if (rate !in 8000..48000 || grid.bpm !in 70f..180f || !(grid.confidence >= .60f) ||
            !startMs.isFinite() || !grid.downbeatMs.isFinite() || pcm.any { !it.isFinite() }) return null
        val beat = (grid.beatMs*rate/1000).roundToInt()
        val frames = beat*4
        if (pcm.size < frames || frames > rate*8) return null
        val end = startMs + pcm.size*1000.0/rate
        // Try verified four-beat sections; no assumed accent at every beat.
        var pos = grid.downbeatAtOrAfter(startMs+30)
        var best: FloatArray? = null
        var bestScore = 0.0
        while (pos+4*grid.beatMs+30 <= end) {
            val offset = ((pos-startMs)*rate/1000).roundToInt()
            if (offset >= 0 && offset+frames <= pcm.size) {
                val pattern = FloatArray(frames*2)
                var score = 0.0
                var hits = 0
                for (slot in 0 until 8) {
                    val local = (slot*beat/2.0).roundToInt()
                    val available = min(beat/2, frames-local)
                    val attack = min((rate*.055).roundToInt(),available/3)
                    val tailStart = min(available-1,(rate*.11).roundToInt())
                    val tailEnd = min(available,(rate*.23).roundToInt())
                    if (attack < 1 || tailEnd <= tailStart) continue
                    var a = 0.0; var b = 0.0
                    for (i in 0 until attack) { val x=pcm[offset+local+i].toDouble(); a+=x*x }
                    for (i in tailStart until tailEnd) { val x=pcm[offset+local+i].toDouble(); b+=x*x }
                    a/=attack; b/=(tailEnd-tailStart)
                    val contrast=a/(b+1e-8)
                    if (a < .00008 || contrast < 1.8) continue
                    hits++
                    score += sqrt(a)*min(contrast,12.0)
                    val n = min(available,(rate*.19).roundToInt())
                    // Keep original bass/transient tone and high-frequency detail;
                    // attenuate sustained mids. Not a separated percussion stem.
                    var low=0.0; var mid=0.0
                    val loAlpha=1-exp(-2*PI*210/rate)
                    val midAlpha=1-exp(-2*PI*1800/rate)
                    for (i in 0 until n) {
                        val x=pcm[offset+local+i].toDouble()
                        low+=loAlpha*(x-low); mid+=midAlpha*(x-mid)
                        val edge=min(1.0,i/(rate*.004))*min(1.0,(n-1-i)/(rate*.025))
                        val decay=exp(-i/(rate*.11))
                        val v=((low*.8+(x-mid)*.55+(mid-low)*.12)*edge*decay).toFloat()
                        pattern[(local+i)*2]=v; pattern[(local+i)*2+1]=v
                    }
                }
                val peak=pattern.maxOf { abs(it) }
                if (hits >= 3 && peak >= .012f && score > bestScore) {
                    val gain=min(4f,.82f/peak)
                    for (i in pattern.indices) pattern[i]*=gain
                    best=pattern; bestScore=score
                }
            }
            pos += grid.barMs
        }
        return best?.let { RhythmLoop.create(it,rate,frames) }
    }
}
