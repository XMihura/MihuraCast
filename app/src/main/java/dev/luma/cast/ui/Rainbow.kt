package dev.luma.cast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.random.Random

private val bars = listOf(Light, Signal, Cyan, Green, Pink, Color(0xFFFF565E), Color(0xFF4058F8))

@Composable
internal fun ColourBars(modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxWidth().height(4.dp)) {
        val w = size.width / bars.size
        bars.forEachIndexed { i, color -> drawRect(color, Offset(w * i, 0f), Size(w + .2f, size.height)) }
    }
}

// Seven rows per glyph, drawn at any scale without a downloadable font.
private val wordmark = listOf(
    listOf(17,27,31,21,17,17,17), listOf(7,2,2,2,2,2,7),
    listOf(17,17,17,31,17,17,17), listOf(17,17,17,17,17,17,14),
    listOf(30,17,17,30,20,18,17), listOf(14,17,17,31,17,17,17),
    listOf(15,16,16,16,16,16,15), listOf(14,17,17,31,17,17,17),
    listOf(15,16,16,14,1,1,30), listOf(31,4,4,4,4,4,4)
)

@Composable
internal fun Wordmark(modifier: Modifier = Modifier) {
    Canvas(modifier.semantics { contentDescription = "MihuraCast" }.aspectRatio(6.8f)) {
        scale(size.width / 60f, size.height / 8.6f, Offset.Zero) {
            fun print(color: Color?, dx: Float, dy: Float) {
                var left = 0f
                wordmark.forEachIndexed { glyph, rows ->
                    val columns = if (glyph == 1) 3 else 5
                    rows.forEachIndexed { y, bits ->
                        for (x in 0 until columns) {
                            if (bits and (1 shl (columns - 1 - x)) != 0) {
                                drawRect(color ?: if (glyph < 6) Light else Cyan,
                                    Offset(left + x + (6 - y) * .15f + dx, y + dy), Size(1.06f, 1.04f))
                            }
                        }
                    }
                    left += columns + 1f
                }
            }
            print(Color(0xFFB33881), .58f, .84f)
            print(null, .15f, .14f)
        }
    }
}

private val spectrum = listOf(
    Color(0xFFFF5174), Color(0xFFFF974F), Signal, Color(0xFF6CEA91),
    Cyan, Color(0xFF5582FF), Color(0xFFAE65F9)
)

/** Static CRT graphic. The concentric bends keep the bands equally wide at every aspect ratio. */
@Composable
internal fun Rainbow(modifier: Modifier = Modifier) {
    Spacer(modifier.drawWithCache {
        val w = size.width
        val h = size.height
        if (size.isEmpty()) return@drawWithCache onDrawBehind {}
        val u = minOf(w / 340f, h / 142f)
        val background = Brush.verticalGradient(listOf(Color(0xFF12122B), Color(0xFF1F1942), Color(0xFF0E1126)))
        val band = .39f * h / spectrum.size
        val radius = .3f * h
        val rise = .44f * h
        val span = rise + 2 * radius * (kotlin.math.sqrt(2f) - 1)
        val left = Offset((w - span) / 2, (h + rise) / 2 - radius)
        val right = Offset(w - left.x, h - left.y)
        val paths = spectrum.indices.map { i ->
            val offset = (i - spectrum.lastIndex / 2f) * band
            Path().apply {
                moveTo(0f, left.y + radius + offset)
                arcTo(Rect(left, radius + offset), 90f, -45f, false)
                arcTo(Rect(right, radius - offset), 225f, 45f, false)
                lineTo(w, right.y - radius + offset)
            }
        }
        val rng = Random(68)
        val stars = List(96) { Offset(rng.nextFloat() * w, rng.nextFloat() * h) }
        val glints = listOf(.19f to .34f, .34f to .16f, .65f to .83f, .8f to .63f, .935f to .57f)
        val lines = Path().apply {
            val step = maxOf(3f, 2 * u)
            for (i in 0..(h / step).toInt()) {
                moveTo(0f, i * step)
                lineTo(w, i * step)
            }
        }
        onDrawBehind {
            clipRect {
                drawRect(background)
                stars.forEachIndexed { i, point ->
                    drawRect(Light.copy(alpha = .22f + i % 4 * .15f), point, Size(u, u))
                }
                glints.forEachIndexed { i, (x, y) ->
                    val p = Offset(x * w, y * h)
                    val s = if (i % 2 == 0) 3.4f * u else 5f * u
                    drawLine(if (i % 2 == 0) Cyan else Pink, p - Offset(s, 0f), p + Offset(s, 0f), u)
                    drawLine(Light, p - Offset(0f, s), p + Offset(0f, s), u)
                    drawRect(Light, p - Offset(u, u), Size(2 * u, 2 * u))
                }
                paths.forEachIndexed { i, path ->
                    drawPath(path, spectrum[i], style = Stroke(band * .94f))
                }
                drawPath(lines, Color.Black.copy(.17f), style = Stroke(1f))
            }
        }
    })
}
