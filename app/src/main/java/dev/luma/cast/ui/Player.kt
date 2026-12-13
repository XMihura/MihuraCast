package dev.luma.cast.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.luma.cast.R
import dev.luma.cast.media.*
import dev.luma.cast.network.WifiBand
import dev.luma.cast.network.observeWifiBand
import dev.luma.cast.playback.*
import kotlin.math.roundToInt

@Composable
internal fun Player(state: PlayerState, controller: Controller, connect: () -> Unit, notify: () -> Unit) {
    val video = state.video ?: return
    var selected by rememberSaveable(video.uri) { mutableStateOf<Profile?>(null) }
    val suggested = video.recommendedProfile(state.receiver)
    val profile = selected ?: suggested
    var confirmBrowser by rememberSaveable { mutableStateOf(false) }
    val tv = state.tv ?: stringResource(R.string.tv)
    val mode = state.mode.takeIf { state.active } ?: video.playbackMode(Destination.CAST, profile, state.options.rotation)
    fun start(destination: Destination, resume: Boolean = false) {
        controller.start(destination, profile, resume)
        notify()
    }
    Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).border(1.dp, Rule, KeyShape).padding(2.dp)) {
        Preview(controller.reader, video.uri, Modifier.fillMaxSize(), true, state.options.rotation)
        if (video.durationMs > 0) {
            Text(
                clockTime(video.durationMs),
                Modifier.align(Alignment.BottomEnd).padding(12.dp)
                    .background(Ink.copy(.86f), KeyShape).padding(9.dp, 4.dp),
                fontFamily = Mono, fontSize = 13.sp, fontWeight = FontWeight.Bold
            )
        }
    }
    Spacer(Modifier.height(15.dp))
    Text(video.title, Modifier.fillMaxWidth(), maxLines = 2, overflow = TextOverflow.Ellipsis,
        fontSize = 22.sp, lineHeight = 27.sp, letterSpacing = (-.5).sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(6.dp))
    val context = LocalContext.current
    val attributes = listOfNotNull(
        video.extension.uppercase().takeIf { it.length in 1..6 },
        "${video.width} × ${video.height}".takeIf { video.width > 0 },
        video.frameRate.takeIf { it > 0 }?.let { stringResource(R.string.frame_rate, it.roundToInt()) },
        Formatter.formatFileSize(context, video.size)
    )
    Text(attributes.joinToString("  ·  ") { it.replace(' ', '\u00A0') },
        Modifier.fillMaxWidth(), fontSize = 14.sp, color = Muted)
    val band by remember(context) { observeWifiBand(context.applicationContext) }
        .collectAsStateWithLifecycle(initialValue = null)
    val rates = listOfNotNull(
        video.sourceMbps?.let { stringResource(R.string.source_bitrate, it) },
        when (band) {
            WifiBand.GHZ_2_4 -> stringResource(R.string.wifi_24)
            WifiBand.GHZ_5 -> stringResource(R.string.wifi_5)
            WifiBand.GHZ_6 -> stringResource(R.string.wifi_6)
            null -> null
        }
    )
    if (rates.isNotEmpty()) {
        Text(rates.joinToString("   ·   "), Modifier.fillMaxWidth().padding(top = 4.dp),
            fontSize = 14.sp, color = Muted)
    }
    Spacer(Modifier.height(17.dp))

    when (state.phase) {
        Phase.IDLE -> {
            if (state.link == Link.CONNECTED && state.receiver == Receiver.AUDIO_ONLY) {
                Text(stringResource(R.string.audio_only), color = Signal)
                TextButton(onClick = connect) { Text(stringResource(R.string.connect_tv)) }
            } else if (state.link == Link.CONNECTED && state.resumeFromMs != null) {
                Primary(stringResource(R.string.resume_at, clockTime(state.resumeFromMs)), Symbol.Cast) {
                    start(Destination.CAST, resume = true)
                }
                TextButton({ start(Destination.CAST) }) { Text(stringResource(R.string.from_start)) }
            } else if (state.link == Link.CONNECTED) {
                Primary(stringResource(R.string.watch, tv), Symbol.Cast) { start(Destination.CAST) }
            } else if (state.link == Link.CONNECTING || state.link == Link.RECONNECTING) {
                Row(Modifier.heightIn(min = 58.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(if (state.link == Link.CONNECTING) R.string.connecting else R.string.reconnecting))
                }
            } else if (state.link == Link.UNAVAILABLE) {
                Text(stringResource(R.string.no_cast), color = Muted)
                Spacer(Modifier.height(12.dp))
                Primary(stringResource(R.string.open_browser), Symbol.Browser, enabled = !state.loadingCaptions) { confirmBrowser = true }
            } else {
                Primary(stringResource(R.string.connect_tv), Symbol.Cast, onClick = connect)
            }
            if (state.loadingCaptions) {
                Text(stringResource(R.string.captions_load), Modifier.padding(top = 8.dp), color = Muted)
                TextButton({ controller.chooseCaptions() }) { Text(stringResource(R.string.cancel_cc)) }
            } else if (state.link != Link.UNAVAILABLE) {
                Spacer(Modifier.height(6.dp))
                TextButton({ confirmBrowser = true }) {
                    Glyph(Symbol.Browser, modifier = Modifier.size(19.dp))
                    Spacer(Modifier.width(9.dp))
                    Text(stringResource(R.string.open_browser), fontSize = 15.sp)
                }
            }
            Spacer(Modifier.height(10.dp))
            PlaybackKeys(state, controller)
            if (state.options.rotation != 0 && mode == Mode.TRANSCODE) {
                Text(stringResource(R.string.rotation_info), Modifier.fillMaxWidth().padding(top = 10.dp),
                    color = Pink, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Spacer(Modifier.height(16.dp))
            ProfileControl(video, profile, suggested, state.options.rotation) { selected = it }
        }
        Phase.READING -> Unit
        Phase.PREPARING -> {
            Text(stringResource(if (mode == Mode.MP4 || mode == Mode.WEBM) R.string.preparing else mode.text()),
                fontSize = 18.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(15.dp))
            val progress = state.fraction
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("${(progress * 100).toInt()}%", color = Muted)
            } else LinearProgressIndicator(Modifier.fillMaxWidth())
            Spacer(Modifier.height(16.dp))
            TextButton({ controller.stop() }) { Text(stringResource(R.string.cancel)) }
        }
        Phase.SHARING -> {
            var direct by rememberSaveable { mutableStateOf(false) }
            val url = (if (direct) state.directUrl else state.browserUrl) ?: return
            Text(stringResource(R.string.sharing), fontWeight = FontWeight.SemiBold, fontSize = 21.sp)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (player in listOf(false, true)) {
                    val active = direct == player
                    Surface(onClick = { direct = player }, modifier = Modifier.weight(1f),
                        shape = KeyShape, color = if (active) Cyan else Panel) {
                        Text(stringResource(if (player) R.string.external_player else R.string.web_player),
                            Modifier.padding(10.dp).heightIn(min = 28.dp), textAlign = TextAlign.Center,
                            color = if (active) Ink else Light, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(url, Modifier.fillMaxWidth().background(Panel, KeyShape).padding(14.dp),
                fontFamily = FontFamily.Monospace, fontSize = 17.sp, color = Cyan, textAlign = TextAlign.Center)
            TextButton({
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(context.getString(R.string.app_name), url))
                if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
            }) { Text(stringResource(R.string.copy)) }
            Text(stringResource(if (direct) R.string.direct_info else R.string.link_info),
                color = Muted, lineHeight = 21.sp, fontSize = 15.sp)
            Spacer(Modifier.height(20.dp))
            Primary(stringResource(R.string.stop_link), Symbol.Stop) { controller.stop() }
        }
        else -> Controls(state, mode, tv, controller)
    }
    if (confirmBrowser) {
        AlertDialog(
            onDismissRequest = { confirmBrowser = false },
            title = { Text(stringResource(R.string.browser)) },
            text = { Text(stringResource(R.string.browser_confirm), color = Muted, lineHeight = 23.sp) },
            confirmButton = {
                TextButton({ confirmBrowser = false; start(Destination.BROWSER) }) { Text(stringResource(R.string.start_link)) }
            },
            dismissButton = {
                TextButton({ confirmBrowser = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}

private fun Mode.text() = when (this) {
    Mode.MP4, Mode.WEBM -> R.string.direct
    Mode.REMUX -> R.string.remux
    Mode.AUDIO -> R.string.audio
    Mode.TRANSCODE -> R.string.convert
    Mode.COMPATIBLE -> R.string.compatibility
    Mode.SMOOTH -> R.string.smooth
}

@Composable
private fun Controls(state: PlayerState, mode: Mode, tv: String, controller: Controller) {
    val waiting = state.recovering || state.phase == Phase.BUFFERING || state.link != Link.CONNECTED
    val paused = state.phase == Phase.PAUSED
    val label = when {
        state.recovering || state.link == Link.RECONNECTING -> stringResource(R.string.reconnecting)
        waiting -> stringResource(R.string.buffering)
        paused -> stringResource(R.string.paused, tv)
        else -> stringResource(R.string.playing, tv)
    }
    Text(label, color = Cyan, fontWeight = FontWeight.Medium, fontSize = 17.sp, textAlign = TextAlign.Center)
    Spacer(Modifier.height(5.dp))
    val detail = when {
        state.switchingAudio -> R.string.switch_audio
        state.loadingCaptions -> R.string.captions_load
        mode == Mode.AUDIO -> R.string.aac_stereo
        mode == Mode.REMUX -> R.string.original_video
        mode == Mode.TRANSCODE -> R.string.h264_video
        else -> mode.text()
    }
    val detailText = if (state.switchingAudio && state.fraction != null) {
        "${stringResource(detail)} ${(state.fraction * 100).toInt()}%"
    } else {
        stringResource(detail)
    }
    Text(detailText, fontSize = 13.sp, color = Muted)
    if (state.switchingAudio) {
        TextButton({ controller.cancelAudioSwitch() }) { Text(stringResource(R.string.cancel)) }
    }
    var scrub by remember { mutableStateOf<Float?>(null) }
    val duration = state.duration.coerceAtLeast(1)
    val fraction = scrub ?: (state.position.toFloat() / duration).coerceIn(0f, 1f)
    Slider(
        value = fraction, onValueChange = { scrub = it },
        onValueChangeFinished = {
            scrub?.let { controller.seek((duration * it).toLong()) }
            scrub = null
        },
        enabled = !waiting && state.duration > 0, modifier = Modifier.fillMaxWidth()
    )
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(clockTime((duration * fraction).toLong()), fontFamily = Mono, color = Cyan, fontSize = 14.sp)
        Text(clockTime(state.duration), fontFamily = Mono, color = Muted, fontSize = 14.sp)
    }
    Spacer(Modifier.height(10.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(25.dp)) {
        val rewind = stringResource(R.string.rewind)
        IconButton({ controller.seek(state.position - 10_000) }, enabled = !waiting && state.duration > 0,
            modifier = Modifier.semantics { contentDescription = rewind }) {
            Glyph(Symbol.ArrowLeft10, modifier = Modifier.size(30.dp))
        }
        val toggle = stringResource(if (paused) R.string.play else R.string.pause)
        Surface(onClick = controller::toggle, enabled = !waiting, color = Signal, shape = KeyShape,
            modifier = Modifier.size(78.dp, 60.dp).semantics { contentDescription = toggle }) {
            Box(contentAlignment = Alignment.Center) {
                when {
                    waiting -> CircularProgressIndicator(Modifier.size(29.dp), color = Ink, strokeWidth = 3.dp)
                    paused -> Icon(Icons.Default.PlayArrow, null, Modifier.size(42.dp), tint = Ink)
                    else -> Glyph(Symbol.Pause, Ink, Modifier.size(33.dp))
                }
            }
        }
        val forward = stringResource(R.string.forward)
        IconButton({ controller.seek(state.position + 10_000) }, enabled = !waiting && state.duration > 0,
            modifier = Modifier.semantics { contentDescription = forward }) {
            Glyph(Symbol.ArrowRight10, modifier = Modifier.size(30.dp))
        }
    }
    Spacer(Modifier.height(16.dp))
    PlaybackKeys(state, controller, enabled = !waiting)
}
