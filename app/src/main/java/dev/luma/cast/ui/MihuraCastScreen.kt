package dev.luma.cast.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import dev.luma.cast.R
import dev.luma.cast.media.*
import dev.luma.cast.playback.*

private val palette = darkColorScheme(
    primary = Cyan, onPrimary = Ink, secondary = Signal, background = Ink, surface = Panel, onSurface = Light, onBackground = Light,
    onSurfaceVariant = Muted, surfaceContainerHigh = Panel, surfaceVariant = Rule, outline = Muted
)

@Composable
fun MihuraCastScreen(controller: Controller, choose: () -> Unit, notify: () -> Unit) {
    val state by controller.states.collectAsStateWithLifecycle()
    var routeButton by remember { mutableStateOf<MediaRouteButton?>(null) }
    var dialog by rememberSaveable { mutableIntStateOf(0) }
    val connect = {
        val opened = runCatching { routeButton?.showDialog() == true }.getOrDefault(false)
        if (!opened) dialog = if (state.link == Link.UNAVAILABLE) R.string.no_cast else R.string.no_route
    }
    val detail = state.video != null || state.phase == Phase.READING
    BackHandler(detail && !state.active) { controller.home() }
    MaterialTheme(colorScheme = palette) {
        Surface(Modifier.fillMaxSize(), color = Ink, contentColor = Light) {
            Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 540.dp).fillMaxSize().padding(horizontal = 18.dp)) {
                    Header(state, detail, controller::home, connect, onButton = { routeButton = it })
                    ColourBars()
                    Spacer(Modifier.height(14.dp))
                    key(detail, state.video?.uri) {
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            state.problem?.let { Warning(it, state, controller::dismissProblem) }
                            when {
                                state.phase == Phase.READING -> {
                                    Spacer(Modifier.height(130.dp))
                                    CircularProgressIndicator()
                                    Spacer(Modifier.height(19.dp))
                                    Text(stringResource(R.string.opening), color = Muted)
                                }
                                state.video != null -> Player(state, controller, connect, notify)
                                else -> Home(state, controller, choose, { dialog = it })
                            }
                        }
                    }
                }
            }
        }
        if (dialog != 0) {
            val browser = dialog == R.string.browser_help
            AlertDialog(
                onDismissRequest = { dialog = 0 },
                title = { Text(stringResource(if (browser) R.string.browser else R.string.cast)) },
                text = { Text(stringResource(dialog), color = Muted, lineHeight = 23.sp) },
                confirmButton = {
                    TextButton({ dialog = 0 }) { Text(stringResource(R.string.done)) }
                }
            )
        }
    }
}

@Composable
private fun Header(
    state: PlayerState, detail: Boolean, home: () -> Unit,
    connect: () -> Unit, onButton: (MediaRouteButton?) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 69.dp).padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (detail && !state.active) {
            IconButton(home, Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.home))
            }
        }
        Box(Modifier.weight(1f).padding(end = 12.dp)) {
            Wordmark(Modifier.widthIn(max = 193.dp).fillMaxWidth())
        }
        val label = when (state.link) {
            Link.CONNECTED -> state.tv ?: stringResource(R.string.connected)
            Link.RECONNECTING -> stringResource(R.string.reconnecting)
            Link.CONNECTING -> stringResource(R.string.connecting)
            else -> stringResource(R.string.connect)
        }
        Surface(
            onClick = connect, shape = KeyShape, color = Panel,
            border = BorderStroke(1.dp, if (state.link == Link.CONNECTED) Green else Rule)
        ) {
            Row(
                Modifier.heightIn(min = 48.dp).padding(start = 3.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (LocalInspectionMode.current || state.link == Link.UNAVAILABLE || state.link == Link.INITIALIZING) {
                    Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) { Glyph(Symbol.Cast, Muted) }
                } else {
                    AndroidView(
                        factory = { context ->
                            MediaRouteButton(context).also { button ->
                                runCatching { CastButtonFactory.setUpMediaRouteButton(context, button) }
                                    .onSuccess { onButton(button) }
                            }
                        },
                        modifier = Modifier.size(44.dp),
                        onRelease = { onButton(null) }
                    )
                }
                Text(label, Modifier.widthIn(max = 108.dp), color = if (state.link == Link.CONNECTED) Green else Light, fontSize = 14.sp,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Home(state: PlayerState, controller: Controller, choose: () -> Unit, explain: (Int) -> Unit) {
    val hasRecent = state.recents.isNotEmpty()
    var clearing by remember { mutableStateOf(false) }
    val connected = state.link == Link.CONNECTED
    Box(Modifier.fillMaxWidth().aspectRatio(if (hasRecent) 3.1f else 2.26f)
        .border(1.dp, Rule, KeyShape).padding(2.dp)) {
        Rainbow(Modifier.fillMaxSize())
        Text("P100", Modifier.align(Alignment.TopStart).padding(8.dp).background(Ink).padding(4.dp, 1.dp),
            color = Cyan, fontSize = 12.sp, fontFamily = Mono, fontWeight = FontWeight.Bold)
        Text(stringResource(if (connected) R.string.on_air else R.string.ready).uppercase(),
            Modifier.align(Alignment.BottomEnd).padding(8.dp).background(Ink).padding(5.dp, 2.dp),
            fontFamily = Mono, color = if (connected) Green else Light, fontSize = 12.sp,
            fontWeight = FontWeight.Bold)
    }
    Spacer(Modifier.height(if (hasRecent) 14.dp else 22.dp))
    if (!hasRecent) {
        Text(stringResource(R.string.headline), Modifier.fillMaxWidth(), fontSize = 32.sp, lineHeight = 37.sp,
            letterSpacing = (-.9).sp, fontWeight = FontWeight.Black)
        Spacer(Modifier.height(6.dp))
        Text(
            if (connected) stringResource(R.string.connected_intro, state.tv.orEmpty())
            else stringResource(R.string.start_hint),
            Modifier.fillMaxWidth(), color = Muted, fontSize = 16.sp, lineHeight = 22.sp
        )
        Spacer(Modifier.height(20.dp))
    }
    Primary(stringResource(R.string.choose), Symbol.Folder, onClick = choose)
    Spacer(Modifier.height(11.dp))
    Text(stringResource(R.string.formats), fontSize = 12.sp, color = Muted, fontFamily = Mono,
        textAlign = TextAlign.Center)
    Spacer(Modifier.height(if (hasRecent) 14.dp else 26.dp))
    if (hasRecent) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Section("101", R.string.recent, Cyan, Modifier.weight(1f))
            TextButton({ clearing = true }) { Text(stringResource(R.string.clear), color = Muted) }
        }
        if (clearing) {
            AlertDialog(onDismissRequest = { clearing = false },
                title = { Text(stringResource(R.string.clear)) },
                text = { Text(stringResource(R.string.recent_clear)) },
                confirmButton = { TextButton({ controller.clearRecents(); clearing = false }) {
                    Text(stringResource(R.string.clear), color = Coral)
                } },
                dismissButton = { TextButton({ clearing = false }) { Text(stringResource(R.string.cancel)) } })
        }
        state.recents.forEach { item ->
            key(item.uri) {
                Row(
                    Modifier.fillMaxWidth().clickable { controller.select(item.uri.toUri()) }.padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Preview(controller.reader, item.uri, Modifier.size(88.dp, 54.dp), false)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.name.substringBeforeLast('.'), fontWeight = FontWeight.Medium, fontSize = 16.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Text(item.name.substringAfterLast('.', "").uppercase() + "   ·   " + clockTime(item.duration),
                            fontSize = 13.sp, fontFamily = Mono, color = Muted)
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    Section("102", R.string.help, Pink, Modifier.fillMaxWidth())
    Spacer(Modifier.height(13.dp))
    Surface(shape = KeyShape, color = Panel, border = BorderStroke(1.dp, Rule)) {
        Column {
            OptionRow(Symbol.Cast, stringResource(R.string.cast), stringResource(R.string.cast_detail), Cyan) {
                explain(R.string.cast_help)
            }
            HorizontalDivider(Modifier.padding(start = 73.dp), color = Light.copy(alpha = .08f))
            OptionRow(Symbol.Browser, stringResource(R.string.browser), stringResource(R.string.browser_detail), Pink) {
                explain(R.string.browser_help)
            }
        }
    }
}

@Composable
internal fun Section(page: String, label: Int, color: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text("P$page", Modifier.background(color).padding(horizontal = 5.dp, vertical = 2.dp), color = Ink,
            fontSize = 13.sp, fontWeight = FontWeight.Bold, fontFamily = Mono)
        Spacer(Modifier.width(9.dp))
        Text(stringResource(label).uppercase(), color = color, fontSize = 15.sp, fontFamily = Mono,
            fontWeight = FontWeight.Bold, lineHeight = 19.sp)
    }
}

@Composable
private fun Warning(problem: Problem, state: PlayerState, dismiss: () -> Unit) {
    val interrupted = state.resumeFromMs != null && (problem == Problem.CONNECTION ||
        problem == Problem.RECEIVER || problem == Problem.NETWORK_CHANGED)
    val message = if (interrupted) {
        if (state.link == Link.CONNECTED) R.string.interrupted else R.string.interrupted_reconnect
    } else when (problem) {
        Problem.OPEN -> R.string.error_open
        Problem.CONNECTION -> R.string.error_connection
        Problem.NETWORK -> R.string.error_network
        Problem.NETWORK_CHANGED -> R.string.error_network_changed
        Problem.SPACE -> R.string.error_space
        Problem.PREPARE -> R.string.error_prepare
        Problem.RECEIVER -> R.string.error_receiver
        Problem.TIMEOUT -> R.string.error_timeout
        Problem.STOP_FIRST -> R.string.error_stop
        Problem.SUBTITLES -> R.string.error_subtitles
        Problem.CONTROL -> R.string.error_control
    }
    Row(Modifier.fillMaxWidth().background(Coral.copy(.12f), KeyShape),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(message), Modifier.weight(1f).padding(16.dp), fontSize = 14.sp, color = Coral)
        IconButton(dismiss) { Icon(Icons.Default.Close, stringResource(R.string.dismiss), tint = Coral) }
    }
    Spacer(Modifier.height(12.dp))
}
