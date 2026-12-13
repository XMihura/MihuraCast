package dev.luma.cast.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.luma.cast.R
import dev.luma.cast.media.SubtitleEdge
import dev.luma.cast.media.SubtitlePreset
import dev.luma.cast.media.SubtitleSize
import dev.luma.cast.media.SubtitleStyle

@Composable
internal fun SubtitleStylePicker(style: SubtitleStyle, enabled: Boolean, choose: (SubtitleStyle) -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 134.dp).clip(KeyShape), contentAlignment = Alignment.BottomCenter) {
        Sunset(Modifier.matchParentSize())
        Box(Modifier.padding(start = 10.dp, top = 54.dp, end = 10.dp, bottom = 16.dp)) {
            Sample(stringResource(R.string.subtitle_sample), style.preset, (21 * style.size.scale).sp)
        }
    }
    Spacer(Modifier.height(12.dp))
    Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SubtitlePreset.entries.chunked(2).forEach { pair ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (preset in pair) {
                    val name = when (preset) {
                        SubtitlePreset.CLASSIC -> R.string.subtitle_classic
                        SubtitlePreset.TARANTINO -> R.string.subtitle_tarantino
                        SubtitlePreset.ICE_BLUE -> R.string.subtitle_ice
                        SubtitlePreset.HIGH_CONTRAST -> R.string.subtitle_boxed
                    }
                    val selected = preset == style.preset
                    Option(selected, enabled, { choose(style.copy(preset = preset)) }) {
                        Box(Modifier.weight(1f, fill = false)) { Sample(stringResource(name), preset, 16.sp) }
                        if (selected) Icon(Icons.Filled.Check, null, Modifier.padding(start = 6.dp).size(17.dp), tint = Cyan)
                    }
                }
            }
        }
    }
    Text(stringResource(R.string.subtitle_size), Modifier.padding(top = 20.dp, bottom = 8.dp),
        fontSize = 15.sp, fontWeight = FontWeight.Bold)
    Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (size in SubtitleSize.entries) {
            val name = when (size) {
                SubtitleSize.SMALL -> R.string.subtitle_small
                SubtitleSize.NORMAL -> R.string.normal
                SubtitleSize.LARGE -> R.string.subtitle_large
            }
            val selected = size == style.size
            Option(selected, enabled, { choose(style.copy(size = size)) }) {
                Text(stringResource(name), color = if (selected) Cyan else Light, fontSize = 15.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
    Text(stringResource(R.string.subtitle_saved), Modifier.padding(top = 14.dp), color = Muted,
        fontSize = 13.sp, lineHeight = 18.sp)
}

@Composable
private fun RowScope.Option(selected: Boolean, enabled: Boolean, choose: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Surface(selected = selected, onClick = choose, enabled = enabled,
        modifier = Modifier.weight(1f).semantics { role = Role.RadioButton }, shape = KeyShape,
        color = if (selected) Cyan.copy(alpha = .09f) else Ink.copy(alpha = .6f),
        border = BorderStroke(1.dp, if (selected) Cyan else Rule)) {
        Row(Modifier.heightIn(min = 50.dp).padding(6.dp), horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

@Composable
private fun Sample(label: String, preset: SubtitlePreset, fontSize: TextUnit) {
    val px = with(LocalDensity.current) { fontSize.toPx() }
    val shadow = if (preset.edge == SubtitleEdge.SHADOW)
        Shadow(Color.Black, Offset(.07f * px, .09f * px), .07f * px) else null
    val text = TextStyle(fontSize = fontSize, textAlign = TextAlign.Center, shadow = shadow,
        fontWeight = if (preset.bold) FontWeight.Bold else FontWeight.Normal)
    Box(if (preset.boxed) Modifier.background(Color.Black).padding(5.dp, 2.dp) else Modifier) {
        if (preset.edge == SubtitleEdge.OUTLINE) {
            Text(label, Modifier.clearAndSetSemantics {}, color = Color.Black,
                style = text.copy(drawStyle = Stroke(width = .1f * px, join = StrokeJoin.Round)))
        }
        Text(label, color = Color(preset.foreground), style = text)
    }
}

/** A consistent, bright and dark backdrop without decoding a second frame from the movie. */
@Composable
private fun Sunset(modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(0f to Color(0xFF453768), .35f to Color(0xFFCD6178),
            .64f to Color(0xFFFFAF62), 1f to Color(0xFFFFE498)))
        drawCircle(Color(0xFFFFE7A4), .22f * h, Offset(.69f * w, .48f * h))
        fun ridge(color: Color, vararg points: Float) {
            drawPath(Path().apply {
                moveTo(0f, h)
                for (i in points.indices step 2) lineTo(points[i] * w, points[i + 1] * h)
                lineTo(w, h)
                close()
            }, color)
        }
        ridge(Color(0xFF874161), 0f, .4f, .15f, .53f, .27f, .41f, .44f, .61f, .58f, .55f,
            .67f, .64f, .8f, .51f, .87f, .54f, 1f, .37f)
        ridge(Color(0xFF492D50), 0f, .56f, .09f, .46f, .29f, .68f, .39f, .64f, .63f, .76f,
            .83f, .63f, 1f, .49f)
        ridge(Color(0xFF211D38), 0f, .64f, .24f, .8f, .36f, .78f, .56f, .91f, .81f, .77f, 1f, .59f)
    }
}
