package dev.luma.cast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.luma.cast.media.VideoReader

internal val Ink = Color(0xFF090B15)
internal val Panel = Color(0xFF161A2C)
internal val Rule = Color(0xFF32394F)
internal val Signal = Color(0xFFFBE552)
internal val Cyan = Color(0xFF61F1EB)
internal val Pink = Color(0xFFFF77BB)
internal val Green = Color(0xFF92F89A)
internal val Muted = Color(0xFFB4BDD4)
internal val Light = Color(0xFFF6F5EC)
internal val Coral = Color(0xFFFF877C)
internal val Mono = FontFamily.Monospace
internal val KeyShape = RoundedCornerShape(5.dp)

internal enum class Symbol { Folder, Cast, Browser, ArrowLeft10, ArrowRight10, Pause, Stop, Film }

@Composable
internal fun Glyph(symbol: Symbol, color: Color = LocalContentColor.current, modifier: Modifier = Modifier.size(24.dp)) {
    Canvas(modifier) {
        val pen = Stroke(1.85f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val unit = size.width / 24
        scale(unit, Offset.Zero) {
            fun line(x: Float, y: Float, endX: Float, endY: Float) =
                drawLine(color, Offset(x, y), Offset(endX, endY), pen.width, StrokeCap.Round)
            when (symbol) {
                Symbol.Folder -> drawPath(Path().apply {
                    moveTo(2f, 6f)
                    quadraticTo(2f, 4f, 4f, 4f)
                    lineTo(9f, 4f)
                    lineTo(12f, 7f)
                    lineTo(20f, 7f)
                    quadraticTo(22f, 7f, 22f, 9f)
                    lineTo(22f, 18f)
                    quadraticTo(22f, 20f, 20f, 20f)
                    lineTo(4f, 20f)
                    quadraticTo(2f, 20f, 2f, 18f)
                    close()
                }, color, style = pen)
                Symbol.Cast -> {
                    drawPath(Path().apply {
                        moveTo(2f, 8f)
                        lineTo(2f, 5f)
                        quadraticTo(2f, 4f, 3f, 4f)
                        lineTo(21f, 4f)
                        quadraticTo(22f, 4f, 22f, 5f)
                        lineTo(22f, 18f)
                        quadraticTo(22f, 19f, 21f, 19f)
                        lineTo(14f, 19f)
                    }, color, style = pen)
                    drawCircle(color, 1.25f, Offset(2.5f, 19f))
                    for (r in listOf(5f, 9f)) {
                        drawArc(color, -90f, 90f, false, Offset(2f - r, 20f - r), Size(r * 2, r * 2), style = pen)
                    }
                }
                Symbol.Browser -> {
                    drawCircle(color, 9.5f, Offset(12f, 12f), style = pen)
                    drawOval(color, Offset(8f, 2.5f), Size(8f, 19f), style = pen)
                    line(3f, 12f, 21f, 12f)
                }
                Symbol.Pause -> for (x in listOf(5f, 14f))
                    drawRoundRect(color, Offset(x, 4f), Size(5f, 16f), CornerRadius(1f))
                Symbol.Stop -> drawRoundRect(color, Offset(5f, 5f), Size(14f, 14f), CornerRadius(2f))
                Symbol.ArrowLeft10, Symbol.ArrowRight10 -> {
                    scale(if (symbol == Symbol.ArrowLeft10) 1f else -1f, 1f, Offset(12f, 12f)) {
                        drawArc(color, -95f, 290f, false, Offset(3f, 4f), Size(18f, 18f), style = pen)
                        line(11f, 4f, 14f, 1f)
                        line(11f, 4f, 14f, 7f)
                    }
                    line(9f, 11f, 9f, 15f)
                    drawOval(color, Offset(12f, 10.5f), Size(3.5f, 5f), style = Stroke(1.45f))
                }
                Symbol.Film -> {
                    drawRoundRect(color, Offset(2f, 4f), Size(20f, 16f), CornerRadius(2f), style = pen)
                    drawPath(Path().apply {
                        moveTo(10f, 8f)
                        lineTo(16f, 12f)
                        lineTo(10f, 16f)
                        close()
                    }, color)
                }
            }
        }
    }
}

@Composable
internal fun Primary(text: String, icon: Symbol? = null, enabled: Boolean = true, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(), shape = KeyShape,
        color = if (enabled) Signal else Rule, contentColor = if (enabled) Ink else Muted) {
        Row(Modifier.heightIn(min = 58.dp).padding(horizontal = 17.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Glyph(icon, modifier = Modifier.size(24.dp))
                Spacer(Modifier.width(12.dp))
            }
            Text(text, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(6.dp))
            Canvas(Modifier.size(24.dp, 15.dp)) {
                repeat(2) { i ->
                    val x = i * size.width * .5f
                    drawPath(Path().apply {
                        moveTo(x, 0f); lineTo(x + size.width * .44f, size.height / 2)
                        lineTo(x, size.height); close()
                    }, Ink)
                }
            }
        }
    }
}

@Composable
internal fun OptionRow(symbol: Symbol, title: String, subtitle: String, tint: Color, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = action).padding(12.dp, 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(38.dp).background(tint, RoundedCornerShape(3.dp)),
            contentAlignment = Alignment.Center
        ) { Glyph(symbol, Ink, Modifier.size(24.dp)) }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(3.dp))
            Text(subtitle, fontSize = 13.sp, lineHeight = 17.sp, color = Muted)
        }
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Muted, modifier = Modifier.size(22.dp))
    }
}

@Composable
internal fun Preview(reader: VideoReader, uri: String, modifier: Modifier, large: Boolean, rotation: Int = 0) {
    val inspecting = LocalInspectionMode.current
    val bitmap by produceState<android.graphics.Bitmap?>(null, uri, large, inspecting) {
        if (!inspecting) value = reader.thumbnail(uri, if (large) 960 else 240)
    }
    Box(
        modifier.clip(KeyShape).background(if (large) Color.Black else Panel),
        contentAlignment = Alignment.Center
    ) {
        val frame = bitmap
        if (frame != null) {
            val turn = if (rotation % 180 == 0) Modifier else Modifier.layout { measurable, constraints ->
                val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(
                    constraints.maxHeight, constraints.maxWidth))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    placeable.place((constraints.maxWidth - placeable.width) / 2,
                        (constraints.maxHeight - placeable.height) / 2)
                }
            }
            Image(frame.asImageBitmap(), null, Modifier.fillMaxSize().then(turn)
                .graphicsLayer { rotationZ = rotation.toFloat() },
                contentScale = if (large) ContentScale.Fit else ContentScale.Crop)
        } else if (large) {
            Rainbow(Modifier.fillMaxSize())
        } else {
            Glyph(Symbol.Film, Cyan)
        }
    }
}
