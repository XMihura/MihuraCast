package dev.luma.cast.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.luma.cast.R
import dev.luma.cast.media.*
import dev.luma.cast.playback.Controller
import dev.luma.cast.playback.PlayerState
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

private fun Profile.title() = when (this) {
    Profile.STANDARD -> R.string.standard
    Profile.SMOOTH -> R.string.smooth
    Profile.COMPATIBLE -> R.string.compatibility
}

@Composable
internal fun ProfileControl(video: Video, profile: Profile, suggested: Profile, rotation: Int, choose: (Profile) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    @Composable
    fun detail(option: Profile) = when (option) {
        Profile.STANDARD -> stringResource(R.string.standard_detail)
        Profile.SMOOTH -> stringResource(if (rotation == 0) R.string.smooth_detail else R.string.smooth_rotated,
            video.frameRate.roundToInt())
        Profile.COMPATIBLE -> stringResource(R.string.compat_detail)
    }
    HorizontalDivider(color = Rule)
    Column(Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(profile.title()), Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.change_profile), color = Cyan, fontWeight = FontWeight.Bold)
        }
        Text(detail(profile), color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.profiles)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                for (option in Profile.entries) {
                    if (option == Profile.SMOOTH && !video.supportsSmoothPlayback) continue
                    val title = stringResource(option.title())
                    Choice(if (option == suggested) stringResource(R.string.suggested, title) else title,
                        profile == option, Cyan, detail(option), lines = 6) {
                        choose(option)
                        open = false
                    }
                }
            }
        },
        confirmButton = { TextButton({ open = false }) { Text(stringResource(R.string.done)) } }
    )
}

private enum class Tool(val title: Int, val tint: Color) {
    CAPTIONS(R.string.subtitles, Cyan), ROTATE(R.string.rotation, Pink), SPEED(R.string.speed, Signal),
    AUDIO(R.string.audio_track, Green)
}

@Composable
private fun RowScope.Key(
    title: Int, color: Color, value: String? = null, enabled: Boolean = true,
    action: String? = null, status: String? = null, click: () -> Unit,
) {
    val tint = if (enabled) color else Muted
    Surface(onClick = click, enabled = enabled, modifier = Modifier.weight(1f).semantics {
        if (action != null) onClick(label = action, action = null)
        if (status != null) stateDescription = status
    },
        shape = KeyShape, color = Panel, border = BorderStroke(1.dp, Rule)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.fillMaxWidth().height(3.dp).background(tint))
            Spacer(Modifier.height(10.dp))
            if (value == null) Glyph(Symbol.Stop, tint, Modifier.size(24.dp))
            else Text(value, fontFamily = Mono, color = tint, fontWeight = FontWeight.Bold,
                maxLines = 1, fontSize = 18.sp, lineHeight = 24.sp)
            Text(stringResource(title), Modifier.padding(horizontal = 3.dp), color = Light,
                fontWeight = FontWeight.Medium, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(11.dp))
        }
    }
}

@Composable
private fun Choice(text: String, checked: Boolean, tint: Color, detail: String? = null, lines: Int = 2, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(checked, role = Role.RadioButton, onClick = choose)
        .background(if (checked) tint.copy(alpha = .11f) else Color.Transparent, KeyShape)
        .heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(text, color = if (checked) tint else Light, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            detail?.let { Text(it, fontSize = 13.sp, lineHeight = 18.sp, color = Muted, maxLines = lines, overflow = TextOverflow.Ellipsis) }
        }
        if (checked) Icon(Icons.Filled.Check, null, tint = tint)
    }
}

@Composable
private fun AudioChoices(video: Video, controller: Controller, dismiss: () -> Unit) {
    video.audioTracks.forEachIndexed { n, track ->
        val language = if (track.language == "und") "" else Locale.forLanguageTag(track.language).displayName
        val name = language.ifBlank { track.title.ifBlank { stringResource(R.string.captions_track, n + 1) } }
        val details = listOfNotNull(track.title.takeIf { it.isNotBlank() && it != name },
            track.codec.uppercase(), if (track.channels > 0) stringResource(R.string.channels, track.channels) else null,
            "#${n + 1}").joinToString(" · ")
        Choice(name.replaceFirstChar { it.titlecase() }, track == video.selectedAudio, Green, details) {
            controller.chooseAudio(track)
            dismiss()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CaptionChoices(state: PlayerState, controller: Controller, dismiss: () -> Unit) {
    var styling by rememberSaveable { mutableStateOf(false) }
    PrimaryTabRow(selectedTabIndex = if (styling) 1 else 0, containerColor = Panel, contentColor = Cyan) {
        Tab(selected = !styling, onClick = { styling = false }, unselectedContentColor = Muted,
            text = { Text(stringResource(R.string.subtitle_tracks)) })
        Tab(selected = styling, onClick = { styling = true }, unselectedContentColor = Muted,
            text = { Text(stringResource(R.string.subtitle_style)) })
    }
    Spacer(Modifier.height(14.dp))
    if (styling) {
        SubtitleStylePicker(state.options.subtitleStyle, state.canChangeTracks, controller::setSubtitleStyle)
    } else {
        Column(Modifier.selectableGroup()) { CaptionTracks(state, controller, dismiss) }
    }
}

@Composable
private fun CaptionTracks(state: PlayerState, controller: Controller, dismiss: () -> Unit) {
    val video = state.video ?: return
    val selected = state.options.captions?.track
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null && controller.states.value.video?.uri == video.uri) {
            controller.chooseCaptions(file = uri)
            dismiss()
        }
    }
    val visible = selected != null && state.options.showCaptions
    Choice(stringResource(R.string.captions_off), !visible, Cyan) {
        controller.chooseCaptions()
        dismiss()
    }
    video.subtitles.forEachIndexed { n, track ->
        val lang = if (track.language == "und") "" else Locale.forLanguageTag(track.language).displayName
        val name = lang.ifBlank { track.title.ifBlank { stringResource(R.string.captions_track, n + 1) } }
        val detail = listOfNotNull(track.title.takeIf { it.isNotBlank() && it != name },
            track.codec.uppercase(), "#${n + 1}").joinToString(" · ")
        Choice(name.replaceFirstChar { it.titlecase() }, visible && track == selected, Cyan, detail) {
            if (track != selected) controller.chooseCaptions(track)
            else if (!visible) controller.toggleCaptions()
            dismiss()
        }
    }
    if (selected != null && selected.index == null) {
        Choice(selected.title, visible, Cyan) {
            if (!visible) controller.toggleCaptions()
            dismiss()
        }
    }
    if (video.subtitles.isEmpty() || video.hasBitmapSubtitles) {
        Text(stringResource(if (video.hasBitmapSubtitles) R.string.captions_pictures else R.string.captions_empty),
            Modifier.padding(14.dp), color = Muted, fontSize = 14.sp)
    }
    Spacer(Modifier.height(14.dp))
    Primary(stringResource(R.string.captions_file), Symbol.Folder) {
        // Many document providers use application/octet-stream for .srt and .ass.
        file.launch(arrayOf("*/*"))
    }
    Text(stringResource(R.string.captions_formats), Modifier.padding(vertical = 10.dp), color = Muted, fontSize = 13.sp)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaybackKeys(state: PlayerState, controller: Controller, enabled: Boolean = true) {
    val video = state.video ?: return
    val options = state.options
    val selected = options.captions?.track?.takeIf { options.showCaptions }
    var open by rememberSaveable { mutableStateOf<Tool?>(null) }
    val numbers = remember(Locale.getDefault()) { NumberFormat.getNumberInstance() }
    fun speed(rate: Double) = numbers.format(rate) + "×"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (video.audioTracks.size > 1) {
            val track = checkNotNull(video.selectedAudio)
            val label = when {
                state.switchingAudio -> "…"
                track.language != "und" -> track.language.substringBefore('-').uppercase()
                else -> "#${video.audioTracks.indexOf(track) + 1}"
            }
            Key(R.string.audio_track, Green, label, enabled && state.canChangeTracks && !state.loadingCaptions,
                status = track.title.ifBlank { label }) { open = Tool.AUDIO }
        }
        val cc = when {
            state.loadingCaptions -> "…"
            selected == null -> "—"
            selected.language != "und" -> selected.language.substringBefore('-').uppercase()
            selected.index == null -> selected.codec.uppercase()
            else -> "#${video.subtitles.indexOf(selected) + 1}"
        }
        val status = when {
            state.loadingCaptions -> stringResource(R.string.captions_load)
            selected == null -> stringResource(R.string.captions_off)
            else -> selected.title.ifBlank { cc }
        }
        Key(R.string.subtitles, Cyan, if (video.audioTracks.size > 1) cc else "CC $cc",
            enabled && state.canChangeTracks, status = status) { open = Tool.CAPTIONS }
        if (!state.active) Key(R.string.rotation, Pink, "${options.rotation}°") { open = Tool.ROTATE }
        Key(R.string.speed, Signal, speed(options.speed), enabled) { open = Tool.SPEED }
        if (state.active) Key(R.string.stop, Coral) { controller.stop() }
    }
    val tool = open ?: return
    if (state.active && tool == Tool.ROTATE) return
    val close = { open = null }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Panel, contentColor = Light, shape = KeyShape, dragHandle = null) {
        Column(Modifier.widthIn(max = 540.dp).fillMaxWidth().align(Alignment.CenterHorizontally)
            .verticalScroll(rememberScrollState()).padding(18.dp, 16.dp, 18.dp, 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Section("20${tool.ordinal + 1}", tool.title, tool.tint, Modifier.weight(1f))
                IconButton(close) { Icon(Icons.Filled.Close, stringResource(R.string.dismiss)) }
            }
            if (tool != Tool.CAPTIONS) {
                HorizontalDivider(color = Rule)
                Spacer(Modifier.height(10.dp))
            }
            Column(if (tool == Tool.CAPTIONS) Modifier else Modifier.selectableGroup()) {
                when (tool) {
                    Tool.AUDIO -> AudioChoices(video, controller, close)
                    Tool.CAPTIONS -> CaptionChoices(state, controller, close)
                    Tool.SPEED -> {
                        playbackSpeeds.forEach { rate ->
                            val text = if (rate == 1.0) "1×  ·  " + stringResource(R.string.normal) else speed(rate)
                            Choice(text, rate == options.speed, Signal) { controller.setSpeed(rate); close() }
                        }
                        Text(stringResource(R.string.rate_increase), Modifier.padding(12.dp), color = Muted)
                    }
                    Tool.ROTATE -> {
                        listOf(0, 90, 180, 270).forEach { degrees ->
                            val text = if (degrees == 0) "0°  ·  " + stringResource(R.string.source_angle) else "$degrees°"
                            Choice(text, degrees == options.rotation, Pink) { controller.setRotation(degrees); close() }
                        }
                        Text(stringResource(R.string.rotation_hint), Modifier.padding(12.dp), color = Muted)
                    }
                }
            }
        }
    }
}
