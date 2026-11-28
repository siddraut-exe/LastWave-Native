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
    SOURCE("Source rhythm loop"), TRANSIENT("Source percussion accents"), GENERATED("Generated percussion")
}
internal enum class RhythmDeck { OUTGOING, INCOMING }
internal data class RhythmChoice(val deck: RhythmDeck, val kind: RhythmKind, val grid: BeatGrid,
    val startMs: Long, val endMs: Long, val ratio: Float, val crossDeck: Boolean = false)
internal data class RhythmDecision(val choice: RhythmChoice? = null, val reason: String)

/** Does not change the transport plan. Unmatched tracks use only a short, one-sided accent;
 * never lay an outgoing periodic beat over an unverified incoming beat grid. */
internal object RhythmPolicy {
    fun choose(plan: MixPlan, out: RhythmEvidence?, inc: RhythmEvidence?,
               source: Boolean, transient: Boolean, sourceSafe: Boolean, generated: Boolean,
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
                transient -> RhythmKind.TRANSIENT
                generated -> RhythmKind.GENERATED
                else -> null
            }
            if (kind != null) return RhythmDecision(RhythmChoice(RhythmDeck.INCOMING, kind, inc!!.grid,
                iStart, iEnd, plan.tempoRatio, crossDeck = true), "Matched rhythm prepared")
        }
        // For a non-locked blend, prefer the late incoming accent over the quiet outro.
        // Accent timing is derived from the selected deck, not the opposite track.
        val late = iStart + ((iEnd - iStart)*.58).roundToLong()
        if (inRoute && inc?.covers(late, iEnd) == true && generated && iEnd-late >= 1500) {
            return RhythmDecision(RhythmChoice(RhythmDeck.INCOMING, RhythmKind.GENERATED, inc.grid,
                late, iEnd, plan.tempoRatio), "Incoming rhythm accent (not beatmatched across tracks)")
        }
        val early = oStart + (plan.overlapMs*.55).roundToLong()
        if (outRoute && out?.covers(oStart, early) == true && early-oStart >= 1500 && (transient || generated)) {
            return RhythmDecision(RhythmChoice(RhythmDeck.OUTGOING,
                if (transient) RhythmKind.TRANSIENT else RhythmKind.GENERATED, out.grid,
                oStart, early, 1f), "Outgoing rhythmic exit (not beatmatched across tracks)")
        }
        return RhythmDecision(reason = when {
            out == null && inc == null -> "No reliable local beat timing"
            !generated && !transient && !sourceSafe -> "No verified source rhythm; generated beats disabled"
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

/** Original, synthesized short kick/hat accents. No copyrighted samples or stems. */
internal object RhythmPercussion {
    fun generate(beatMs: Double): RhythmLoop? {
        if (!beatMs.isFinite() || beatMs !in 333.0..858.0) return null
        val rate = 24000
        val beatFrames = (rate * beatMs / 1000).roundToInt()
        val frames = beatFrames * 2
        val samples = FloatArray(frames * 2)
        var noise = 0x12345678
        var prev = 0.0
        for (i in 0 until frames) {
            val t = (i % beatFrames).toDouble()/rate
            val kick = sin(2*PI*(48*t+1.7*(1-exp(-t*45)))) * exp(-t*24) * min(1.0,t*600) * .84
            val hatT = ((i % beatFrames) % (beatFrames/2)).toDouble()/rate
            noise = noise * 1664525 + 1013904223
            val n = (noise ushr 8)/8388608.0-1.0
            val high = n-prev; prev=n
            val hat = high * exp(-hatT*110) * min(1.0,hatT*1000) * .09
            val v = (kick+hat).coerceIn(-1.0,1.0).toFloat()
            samples[i*2]=v; samples[i*2+1]=v
        }
        return RhythmLoop.create(samples,rate,frames)
    }
}
