package com.lastwave.app.playback.neuralfuse

import com.lastwave.app.playback.automix.engine.MixPlan
import kotlin.math.*

/** Temporary, source-derived material; no generated oscillator, stem claim or disk cache. */
internal data class BridgeRhythm(val loop: RhythmLoop, val evidence: RhythmEvidence)
internal data class BridgeTexture(val loop: RhythmLoop, val sourceStartMs: Long, val sourceEndMs: Long)
internal data class IncomingBridge(val rhythm: BridgeRhythm?, val textures: List<BridgeTexture>)
internal enum class BridgeMode(val label: String) {
    RHYTHM("Incoming source rhythm"), TEXTURE("Incoming filtered motif"), VOCAL_MOTIF("Incoming mixed vocal motif")
}
internal data class BridgePlacement(val material: RhythmLoop, val mode: BridgeMode,
    val deck: RhythmDeck, val startMs: Long, val endMs: Long, val anchorMs: Double,
    val periodRatio: Double, val monitorPair: Boolean)

internal object IncomingBridgeComposer {
    /** Called only on the decoder worker. Evidence must refer to this exact PCM. */
    fun prepare(pcm: FloatArray, rate: Int, startMs: Double, evidence: List<RhythmEvidence>, checkActive: ()->Unit = {}): IncomingBridge? {
        if (rate !in 8000..48000 || !startMs.isFinite() || startMs < 0 ||
            pcm.size < rate * 3 || pcm.size > rate * 41 || pcm.any { !it.isFinite() }) return null
        val end = startMs + pcm.size * 1000.0 / rate
        var rhythm: BridgeRhythm? = null
        for (ev in evidence.sortedByDescending { it.grid.confidence }) {
            checkActive()
            if (!ev.covers(ev.startMs,ev.endMs) || ev.startMs < startMs - 1 || ev.endMs > end + 1) continue
            val lo = ((ev.startMs-startMs)*rate/1000).roundToInt().coerceIn(0,pcm.size)
            val hi = ((ev.endMs-startMs)*rate/1000).roundToInt().coerceIn(lo,pcm.size)
            val slice = pcm.copyOfRange(lo,hi)
            val loop = RhythmPercussion.adapt(slice, rate, startMs+lo*1000.0/rate, ev.grid)
            if (loop != null) { rhythm=BridgeRhythm(loop,ev); break }
        }
        val textures = (0 until pcm.size step rate*10).mapNotNull { lo ->
            checkActive()
            val hi=min(lo+rate*10,pcm.size)
            motif(pcm.copyOfRange(lo,hi),rate,startMs+lo*1000.0/rate,checkActive)
        }
        return if (rhythm == null && textures.isEmpty()) null else IncomingBridge(rhythm,textures)
    }

    /** Pick an audible contiguous source fragment, not arbitrary synthetic sound.
     * Band-limit and add a quiet, decaying echo. Mixed audio can retain vocals;
     * the placement policy requires compatible keys and conservative lyric timing.
     */
    private fun motif(pcm: FloatArray, rate: Int, startMs: Double, checkActive: ()->Unit): BridgeTexture? {
        val length = rate * 5
        if (pcm.size < length) return null
        var best = -1; var bestScore = 0.0
        // Prefer a sustained, moderately dynamic fragment, not silence or a single impulse.
        for (offset in 0..pcm.size-length step rate/2) {
            checkActive()
            var sum=0.0; var quiet=0; var peak=0.0
            val block=rate/10
            for (j in 0 until length step block) {
                var e=0.0
                for (i in j until min(j+block,length)) { val x=pcm[offset+i].toDouble(); e+=x*x; peak=max(peak,abs(x)) }
                e/=block; sum+=e
                if(e<.0001) quiet++
            }
            val mean=sum/(length/block)
            if (quiet>10 || mean<.0002 || peak<.03) continue
            val score=sqrt(mean)/(1+quiet*.15+peak*.5)
            if(score>bestScore){best=offset;bestScore=score}
        }
        if(best<0) return null
        val frames=rate*8
        val data=FloatArray(frames*2)
        var low=0.0; var high=0.0
        val loA=1-exp(-2*PI*240/rate);val hiA=1-exp(-2*PI*2300/rate)
        val echo= (rate*.31).roundToInt()
        for(i in 0 until frames){
            val x=if(i<length) pcm[best+i].toDouble() else 0.0
            low+=loA*(x-low);high+=hiA*(x-high)
            val edge=if(i<length) min(1.0,i/(rate*.18))*min(1.0,(length-1-i)/(rate*.5)) else 0.0
            val dry=(high-low)*edge
            val previous=if(i>=echo) data[(i-echo)*2]*.38 else 0.0
            val fade=min(1.0,(frames-1-i)/(rate*.25))
            val v=((dry+previous)*fade).toFloat()
            data[i*2]=v;data[i*2+1]=v
        }
        val peak=data.maxOf { abs(it) }
        if(peak<.012f) return null
        val scale=min(2f,.75f/peak)
        for(i in data.indices) data[i]*=scale
        val loop=RhythmLoop.create(data,rate,frames) ?: return null
        val at=(startMs+best*1000.0/rate).roundToLong()
        return BridgeTexture(loop,at,at+5000)
    }
}

/** The incoming song is always the material source. No queue mutations. */
internal object IncomingBridgePolicy {
    fun choose(plan: MixPlan, bridge: IncomingBridge?, outgoingHasRhythm: Boolean,
               outRoute: Boolean, inRoute: Boolean, harmonicSafe: Boolean,
               sourceVocals: (Long,Long)->Boolean?, outgoingVocals: (Long,Long)->Boolean?,
               incomingVocals: (Long,Long)->Boolean?, timingSafe: Boolean): BridgePlacement? {
        if (bridge == null || plan.overlapMs < 8000 || plan.overlapMs > 30000 ||
            plan.cueOutMs < 0 || plan.cueInMs < 0 || !plan.tempoRatio.isFinite() || plan.tempoRatio !in .94f..1.06f) return null
        val inEnd=plan.incomingTimeFor(plan.endOutMs)
        val r=bridge.rhythm
        if (r != null) {
            val g=r.evidence.grid
            // At most four beats of intentional preview before verified incoming timing.
            val start=maxOf(plan.cueInMs+500, (r.evidence.startMs-4*g.beatMs).roundToLong())
            val end=minOf(inEnd-500,r.evidence.endMs,plan.cueInMs+((inEnd-plan.cueInMs)*.80).roundToLong())
            if (r.evidence.covers(r.evidence.startMs,r.evidence.endMs) && end-start>=3000 &&
                end>=r.evidence.startMs+g.beatMs && g.bpm in 70f..180f) {
                val period=r.loop.frames*1000.0/r.loop.sampleRate
                val beats=(period/g.beatMs).roundToInt()
                if (beats in 1..8 && abs(period/beats-g.beatMs)<=3) {
                    // If no outgoing timing is verified, introduce the destination rhythm
                    // on A while A still dominates. This is preview, not cross-deck beat lock.
                    if (outRoute && !outgoingHasRhythm && !plan.beatLocked && timingSafe) {
                        val map:(Double)->Double={ plan.cueOutMs+(it-plan.cueInMs)/plan.tempoRatio }
                        return BridgePlacement(r.loop,BridgeMode.RHYTHM,RhythmDeck.OUTGOING,
                            map(start.toDouble()).roundToLong(),map(end.toDouble()).roundToLong(),
                            map(g.downbeatMs),g.beatMs*beats/(period*plan.tempoRatio),true)
                    }
                    // Otherwise use the incoming deck's actual media clock, avoiding a
                    // periodic layer on top of a known different outgoing rhythm.
                    val late=if(plan.beatLocked && timingSafe) start else maxOf(start,plan.cueInMs+((inEnd-plan.cueInMs)*.55).roundToLong(),r.evidence.startMs)
                    if(inRoute && end-late>=2500) return BridgePlacement(r.loop,BridgeMode.RHYTHM,RhythmDeck.INCOMING,
                        late,end,g.downbeatMs,g.beatMs*beats/period,false)
                }
            }
        }
        // Source motif may contain vocals. Avoid replaying the same source interval
        // against Deck B, and never authorize a vocal motif over either live vocal.
        if (!outRoute || !harmonicSafe) return null
        val start=plan.cueOutMs+500
        for(t in bridge.textures.asReversed()) {
            val end=minOf(plan.endOutMs-500,start+t.loop.frames*1000L/t.loop.sampleRate)
            if(end-start<3000) continue
            val liveStart=plan.incomingTimeFor(start)
            val liveEnd=plan.incomingTimeFor(end)
            if(t.sourceStartMs<liveEnd+250 && t.sourceEndMs>liveStart-250) continue
            val vocals=sourceVocals(t.sourceStartMs,t.sourceEndMs) ?: continue
            if(vocals && (outgoingVocals(start,end)!=false || incomingVocals(liveStart,liveEnd)!=false)) continue
            return BridgePlacement(t.loop,if(vocals) BridgeMode.VOCAL_MOTIF else BridgeMode.TEXTURE,
                RhythmDeck.OUTGOING,start,end,start.toDouble(),1.0,false)
        }
        return null
    }
}
