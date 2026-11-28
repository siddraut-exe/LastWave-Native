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
        telemetry.beatSyncLost -> "Sync lost · fade continues"
        view.echoDelayUs != null -> "Echo Out"
        view.style == TransitionStyle.HARMONIC_BEATMIX -> "Beat-aware blend"
        view.style == TransitionStyle.SPECTRAL_SWEEP -> "Bass exchange"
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
                    FusionBar(progress, From)
                    Text("${(progress * view.overlapMs / 1000).toInt()} / ${view.overlapMs / 1000} s", color = StudioContent)
                    Text("Transition sequence", color = StudioContent, style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((label, enabled) in listOf("Prepare" to true, "Sync" to (view.downbeatMs != null && !telemetry.beatSyncLost),
                            (if (view.echoDelayUs != null) "Echo" else "Bass") to ((view.bassSwapAtMs != null || view.echoDelayUs != null) && (!live || telemetry.effectsAvailable)), "Fade" to true)) {
                            Box(Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(Panel).padding(8.dp), contentAlignment = Alignment.Center) {
                                Text(label, color = if (enabled) From else StudioContent.copy(alpha = .4f), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    Text("Two-deck preview · Rhythm Bridge is not enabled on this backend", color = StudioContent.copy(alpha = .65f), style = MaterialTheme.typography.bodySmall)
                }
                1 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Transition journey", color = From, style = MaterialTheme.typography.titleMedium)
                    JourneyLine("Prepare audio", "Actual next track, queue unchanged", live || complete)
                    JourneyLine("Tempo alignment", if (telemetry.beatSyncLost) "Lost synchronization" else if (view.downbeatMs != null) "Requested; not a measured lock" else "Not required", false)
                    val swap = view.bassSwapAtMs
                    if (swap != null) JourneyLine("Bass exchange", if (live && !telemetry.effectsAvailable) "Unavailable" else "Planned at ${(swap - view.cueOutMs) / 1000.0}s", complete)
                    if (view.echoDelayUs != null) JourneyLine("Echo tail", "Planned delay ${view.echoDelayUs / 1000} ms", complete)
                    JourneyLine("Gain handover", "${view.overlapMs / 1000.0}s planned overlap", complete)
                    JourneyLine("Restore", "Return normal playback parameters", false)
                    Text("Rhythm layer: unavailable on two-deck backend", color = StudioContent.copy(alpha=.65f))
                }
                else -> Column(Modifier.fillMaxSize().padding(8.dp)) {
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
                    Text("BPM ${view.outgoing.bpm?.let { "%.1f".format(it) } ?: "Unavailable"} → ${view.incoming.bpm?.let { "%.1f".format(it) } ?: "Unavailable"}", color = StudioContent)
                    AutoMixDeckView(view, head, Modifier.weight(1f).fillMaxWidth(), status, preview.outgoingStatus, preview.incomingStatus)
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
