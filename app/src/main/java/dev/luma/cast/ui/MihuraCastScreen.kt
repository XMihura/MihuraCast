package dev.luma.cast.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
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
    primary = Lilac, background = Ink, surface = Panel, onSurface = Light, onBackground = Light,
    onSurfaceVariant = Muted, surfaceContainerHigh = Panel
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
                Column(Modifier.widthIn(max = 540.dp).fillMaxSize().padding(horizontal = 23.dp)) {
                    Header(state, detail, controller::home, connect, onButton = { routeButton = it })
                    key(detail, state.video?.uri) {
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            state.problem?.let { Warning(it, controller::dismissProblem) }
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
        Modifier.fillMaxWidth().heightIn(min = 76.dp).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (detail && !state.active) {
            IconButton(home, Modifier.size(48.dp)) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.home))
            }
            Spacer(Modifier.weight(1f))
        } else {
            Image(painterResource(R.drawable.ic_mihuracast), null, Modifier.size(38.dp))
            Spacer(Modifier.width(10.dp))
            BasicText(
                text = stringResource(R.string.app_name),
                modifier = Modifier.weight(1f).padding(end = 10.dp),
                style = LocalTextStyle.current.copy(color = Light, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
                maxLines = 1,
                autoSize = TextAutoSize.StepBased(minFontSize = 15.sp, maxFontSize = 26.sp, stepSize = 1.sp)
            )
        }
        val label = when (state.link) {
            Link.CONNECTED -> state.tv ?: stringResource(R.string.connected)
            Link.RECONNECTING -> stringResource(R.string.reconnecting)
            Link.CONNECTING -> stringResource(R.string.connecting)
            else -> stringResource(R.string.connect)
        }
        Surface(
            onClick = connect, shape = RoundedCornerShape(50), color = Panel,
            border = BorderStroke(1.dp, if (state.link == Link.CONNECTED) Lilac else Color(0xFF353441))
        ) {
            Row(
                Modifier.heightIn(min = 43.dp).padding(start = 3.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (state.link == Link.UNAVAILABLE || state.link == Link.INITIALIZING) {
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
                Text(label, Modifier.widthIn(max = 134.dp), color = Light, fontSize = 14.sp,
                    fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun Home(state: PlayerState, controller: Controller, choose: () -> Unit, explain: (Int) -> Unit) {
    val hasRecent = state.recents.isNotEmpty()
    if (!hasRecent) {
        Spacer(Modifier.height(19.dp))
        Sunset(Modifier.widthIn(max = 394.dp).fillMaxWidth())
        Spacer(Modifier.height(21.dp))
        Text(stringResource(R.string.headline), fontSize = 34.sp, letterSpacing = (-1).sp,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text(
            if (state.link == Link.CONNECTED) stringResource(R.string.connected_intro, state.tv.orEmpty())
            else stringResource(R.string.intro),
            Modifier.widthIn(max = 322.dp), color = Muted, fontSize = 16.sp,
            lineHeight = 23.sp, textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(27.dp))
    } else {
        Spacer(Modifier.height(16.dp))
    }
    Primary(stringResource(R.string.choose), Symbol.Folder, choose)
    Spacer(Modifier.height(13.dp))
    Text(stringResource(R.string.formats), fontSize = 12.sp, color = Muted, fontWeight = FontWeight.Medium,
        letterSpacing = .45.sp, textAlign = TextAlign.Center)
    Spacer(Modifier.height(if (hasRecent) 20.dp else 38.dp))
    if (hasRecent) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Section(R.string.recent)
            Spacer(Modifier.weight(1f))
            TextButton(controller::clearRecents) { Text(stringResource(R.string.clear)) }
        }
        state.recents.forEach { item ->
            key(item.uri) {
                Row(
                    Modifier.fillMaxWidth().clickable { controller.select(item.uri.toUri()) }.padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Preview(controller.reader, item.uri, Modifier.size(96.dp, 58.dp), false)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.name.substringBeforeLast('.'), fontWeight = FontWeight.Medium, fontSize = 16.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(4.dp))
                        Text(item.name.substringAfterLast('.', "").uppercase() + "   ·   " + clockTime(item.duration),
                            fontSize = 13.sp, color = Muted)
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
    Box(Modifier.fillMaxWidth()) { Section(R.string.help) }
    Spacer(Modifier.height(13.dp))
    Surface(shape = RoundedCornerShape(22.dp), color = Panel) {
        Column {
            OptionRow(Symbol.Cast, stringResource(R.string.cast), stringResource(R.string.cast_detail), Lilac) {
                explain(R.string.cast_help)
            }
            HorizontalDivider(Modifier.padding(start = 73.dp), color = Light.copy(alpha = .08f))
            OptionRow(Symbol.Browser, stringResource(R.string.browser), stringResource(R.string.browser_detail), Peach) {
                explain(R.string.browser_help)
            }
        }
    }
}

@Composable
private fun Section(label: Int) {
    Text(stringResource(label), fontSize = 19.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-.4).sp)
}

@Composable
private fun Warning(problem: Problem, dismiss: () -> Unit) {
    val message = when (problem) {
        Problem.OPEN -> R.string.error_open
        Problem.CONNECTION -> R.string.error_connection
        Problem.NETWORK -> R.string.error_network
        Problem.NETWORK_CHANGED -> R.string.error_network_changed
        Problem.SPACE -> R.string.error_space
        Problem.PREPARE -> R.string.error_prepare
        Problem.RECEIVER -> R.string.error_receiver
        Problem.TIMEOUT -> R.string.error_timeout
        Problem.STOP_FIRST -> R.string.error_stop
    }
    Row(Modifier.fillMaxWidth().background(Peach.copy(.12f), RoundedCornerShape(18.dp)),
        verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(message), Modifier.weight(1f).padding(16.dp), fontSize = 14.sp, color = Peach)
        IconButton(dismiss) { Icon(Icons.Default.Close, stringResource(R.string.dismiss), tint = Peach) }
    }
    Spacer(Modifier.height(12.dp))
}
