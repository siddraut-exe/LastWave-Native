package com.lastwave.app.ui.player.automix

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lastwave.app.playback.automix.api.*
import com.lastwave.app.playback.automix.engine.MixCurve

private val From = Color(0xFFB9D6A3)
private val To = Color(0xFFA0BBF2)
private val Panel = Color(0xFF202724)

/** One pager, one immutable execution snapshot; no demo measurements. */
@Composable
internal fun FusionStudio(telemetry: DeckBlendTelemetry, preview: AutoMixWaveformPreview,
                          head: Double, status: String, modifier: Modifier = Modifier) {
    val view = preview.view
    val pager = rememberPagerState(pageCount = { 3 })
    val progress = telemetry.clampedProgress
    val live = telemetry.phase == BlendPhase.BLENDING
    val complete = telemetry.phase == BlendPhase.MIX_COMPLETED
    val name = when {
        telemetry.rhythmActive && live -> telemetry.rhythmKind ?: "Rhythm · PCM rendered"
        telemetry.beatSyncLost -> "Sync lost · fade continues"
        view.echoDelayUs != null -> "Echo Out"
        view.style == TransitionStyle.HARMONIC_BEATMIX -> "Beat-aware blend"
        view.style == TransitionStyle.SPECTRAL_SWEEP -> "Filter fade"
        else -> "Cinematic fade"
    }
    Column(modifier.background(Brush.verticalGradient(listOf(Color(0xFF151E18), StudioSurface)))) {
        HorizontalPager(state = pager, modifier = Modifier.weight(1f).fillMaxWidth()) { page ->
            when (page) {
                0 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(name, color = From, style = MaterialTheme.typography.titleMedium)
                    Text(if (complete) "Complete" else if (live) "Mixing" else status, color = StudioContent)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        FusionCover(view.outgoing, "Outgoing", telemetry.outgoingGain, From, Modifier.weight(1f))
                        FusionCover(view.incoming, "Incoming", telemetry.incomingGain, To, Modifier.weight(1f))
                    }
                    FusionWaveform(view, progress)
                    if (telemetry.rhythmRendered || telemetry.rhythmPrepared) {
                        Text(telemetry.rhythmKind ?: "Rhythm", color = Color(0xFFDFBA76), style = MaterialTheme.typography.labelMedium)
                        if (telemetry.rhythmPeaks.isNotEmpty()) {
                            Canvas(Modifier.fillMaxWidth().height(38.dp)) {
                                val n=telemetry.rhythmPeaks.size
                                telemetry.rhythmPeaks.forEachIndexed { index, peak ->
                                    val x=size.width*(index+.5f)/n
                                    val h=(peak/1000f).coerceIn(0f,1f)*size.height/2
                                    drawLine(Color(0xFFDFBA76),Offset(x,size.height/2-h),Offset(x,size.height/2+h),
                                        strokeWidth=(size.width/n*.7f).coerceAtLeast(1f))
                                }
                            }
                            Text("Measured rhythm peaks · accent window", color = StudioContent, style = MaterialTheme.typography.labelSmall)
                        } else FusionBar(0f, Color(0xFFDFBA76))
                        Text("Rendered overlay peak · ${"%.1f".format(telemetry.rhythmPeak*100)}% (before deck gain)", color = StudioContent, style = MaterialTheme.typography.labelSmall)
                    }
                    FusionBar(progress, From)
                    Text("${(progress * view.overlapMs / 1000).toInt()} / ${view.overlapMs / 1000} s", color = StudioContent)
                    Text("Transition sequence", color = StudioContent, style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((label, enabled) in listOf("Prep" to true, "Sync" to (view.downbeatMs != null && !telemetry.beatSyncLost),
                            (if (view.echoDelayUs != null) "Echo" else "Bass") to ((view.bassSwapAtMs != null || view.echoDelayUs != null) && (!live || telemetry.effectsAvailable)), "Beat" to telemetry.rhythmActive, "Fade" to true)) {
                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(Panel).padding(8.dp), contentAlignment = Alignment.Center) {
                                Text(label, color = if (enabled) From else StudioContent.copy(alpha = .4f), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                    Text(when {
                        telemetry.rhythmRendered -> telemetry.rhythmStatus ?: "Rhythm PCM rendered"
                        telemetry.rhythmPrepared -> "Incoming source bridge prepared; awaiting execution"
                        else -> telemetry.rhythmStatus ?: "Waiting for rhythm analysis"
                    }, color = StudioContent.copy(alpha = .75f), style = MaterialTheme.typography.bodySmall)
                    telemetry.continuityStatus?.let { Text(it, color = From, style = MaterialTheme.typography.labelMedium) }
                }
                1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Transition journey", color = From, style = MaterialTheme.typography.titleMedium)
                    JourneyLine("Prepare audio", "Actual next track, queue unchanged", live || complete)
                    JourneyLine("Tempo alignment", if (telemetry.beatSyncLost) "Lost synchronization" else if (view.downbeatMs != null) "Requested; not a measured lock" else "Not required", false)
                    val swap = view.bassSwapAtMs
                    if (swap != null) JourneyLine(if (view.style == TransitionStyle.SPECTRAL_SWEEP) "Filter fade" else "Bass exchange", if (live && !telemetry.effectsAvailable) "Unavailable" else "Planned at ${(swap - view.cueOutMs) / 1000.0}s", complete)
                    if (view.echoDelayUs != null) JourneyLine("Echo tail", "Planned delay ${view.echoDelayUs / 1000} ms", complete)
                    JourneyLine("Gain handover", "${view.overlapMs / 1000.0}s planned overlap", complete)
                    JourneyLine("Restore", "Return normal playback parameters", false)
                    JourneyLine("Neural Source Bridge", when {
                        telemetry.rhythmRendered -> telemetry.rhythmStatus ?: "PCM overlay rendered"
                        telemetry.rhythmPrepared -> "Prepared; not yet confirmed rendered"
                        else -> telemetry.rhythmStatus ?: "Waiting for rhythm analysis"
                    }, complete && telemetry.rhythmRendered)
                    telemetry.outgoingAnalysis?.let { Text("Outgoing: $it", color = StudioContent.copy(alpha=.75f)) }
                    telemetry.incomingAnalysis?.let { Text("Incoming: $it", color = StudioContent.copy(alpha=.75f)) }
                }
                else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Engineering · planned curves", color = From, style = MaterialTheme.typography.titleSmall)
                    Canvas(Modifier.fillMaxWidth().height(55.dp)) {
                        var a = Offset(0f, size.height)
                        var b = Offset(0f, size.height)
                        for (i in 0..100) {
                            val (ga, gb) = MixCurve.gains(i/100f, view.shape)
                            val x = size.width * i/100f
                            val na = Offset(x, size.height * (1-ga))
                            val nb = Offset(x, size.height * (1-gb))
                            if(i > 0) { drawLine(From, a, na, 2.dp.toPx()); drawLine(To, b, nb, 2.dp.toPx()) }
                            a=na; b=nb
                        }
                        drawLine(Color.White, Offset(size.width*progress,0f),Offset(size.width*progress,size.height),1.dp.toPx())
                    }
                    telemetry.continuityStatus?.let { Text(it, color = From, style = MaterialTheme.typography.labelSmall) }
                    Text("BPM ${view.outgoing.bpm?.let { "%.1f".format(it) } ?: "Unavailable"} → ${view.incoming.bpm?.let { "%.1f".format(it) } ?: "Unavailable"}", color = StudioContent)
                    telemetry.rhythmStatus?.let { Text(it, color = Color(0xFFDFBA76), style = MaterialTheme.typography.labelMedium) }
                    AutoMixDeckView(view, head, Modifier.fillMaxWidth().height(340.dp), status, preview.outgoingStatus, preview.incomingStatus)
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Text(listOf("Live", "Journey", "Engineering")[pager.currentPage], color = From, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.width(12.dp))
            repeat(3) { i ->
                Box(Modifier.padding(3.dp).size(if (i == pager.currentPage) 17.dp else 6.dp, 6.dp).clip(RoundedCornerShape(50)).background(if (i == pager.currentPage) From else Color.Gray))
            }
        }
    }
}
@Composable private fun FusionCover(deck: MixDeckView, label: String, gain: Float?, color: Color, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        AutoMixArtwork(deck, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp)).background(Panel))
        Text(deck.title, color = StudioContent, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(deck.artist, color = StudioContent.copy(alpha=.65f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(label, color = color, style = MaterialTheme.typography.labelMedium)
        if (gain != null) { FusionBar(gain,color); Text("Commanded ${"%.0f".format(gain*100)}%", color = color) }
    }
}
@Composable private fun FusionBar(value: Float, color: Color) {
    Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(50)).background(Color.DarkGray)) {
        Box(Modifier.fillMaxWidth(value.coerceIn(0f,1f)).fillMaxHeight().background(color))
    }
}
@Composable private fun JourneyLine(title:String, description:String, done:Boolean) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Panel).padding(12.dp)) {
        Text((if (done) "✓  " else "·  ")+title,color=From)
        Text(description,color=StudioContent.copy(alpha=.75f),style=MaterialTheme.typography.bodySmall)
    }
}

/** Decoded spectral envelopes mapped to each deck's media cue; not a synthetic or live scope. */
@Composable private fun FusionWaveform(view: MixView, progress: Float) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Decoded transition audio", color = StudioContent, style = MaterialTheme.typography.labelMedium)
        Canvas(Modifier.fillMaxWidth().height(86.dp)) {
            val count = 96
            val lanes = listOf(view.outgoing, view.incoming)
            for (lane in 0..1) {
                val deck = lanes[lane]
                val center = size.height * (if (lane == 0) .25f else .75f)
                val color = if (lane == 0) From else To
                drawLine(color.copy(alpha=.18f), Offset(0f,center),Offset(size.width,center))
                for(i in 0 until count) {
                    val t = (i+.5) / count
                    val ms = if (lane == 0) view.cueOutMs + t*view.overlapMs else view.cueInMs + t*view.overlapMs*view.tempoRatio
                    val idx = kotlin.math.floor((ms-deck.bandsStartMs)/com.lastwave.app.playback.automix.analysis.BAND_COLUMN_MS).toInt()
                    val packed = deck.bands.getOrNull(idx) ?: continue
                    val amp = maxOf((packed ushr 16) and 255,(packed ushr 8) and 255,packed and 255)/255f
                    val x = size.width*(i+.5f)/count
                    val h = amp*size.height*.20f
                    drawLine(color,Offset(x,center-h),Offset(x,center+h),strokeWidth=(size.width/count*.65f).coerceAtLeast(1f))
                }
            }
            val x = progress.coerceIn(0f,1f)*size.width
            drawLine(Color.White.copy(alpha=.8f),Offset(x,0f),Offset(x,size.height),1.dp.toPx())
        }
        if (view.outgoing.bands.isEmpty() || view.incoming.bands.isEmpty()) {
            val missing = if(view.outgoing.bands.isEmpty() && view.incoming.bands.isEmpty()) "Both decks" else if(view.outgoing.bands.isEmpty()) "Outgoing" else "Incoming"
            Text("$missing: decoded waveform unavailable", color=StudioContent.copy(alpha=.7f),style=MaterialTheme.typography.labelSmall)
        }
    }
}
