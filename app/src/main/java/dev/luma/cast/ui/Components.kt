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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.luma.cast.media.VideoReader

internal val Ink = Color(0xFF101016)
internal val Panel = Color(0xFF1D1D27)
internal val Lilac = Color(0xFFC4AFFF)
internal val Muted = Color(0xFFACA9BC)
internal val Light = Color(0xFFF8F7FF)
internal val Peach = Color(0xFFFFB394)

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
internal fun Primary(text: String, icon: Symbol? = null, onClick: () -> Unit) {
    Button(
        onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 58.dp),
        shape = RoundedCornerShape(18.dp), colors = ButtonDefaults.buttonColors(
            containerColor = Lilac, contentColor = Color(0xFF211534)
        )
    ) {
        if (icon != null) {
            Glyph(icon, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(11.dp))
        }
        Text(text, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun OptionRow(symbol: Symbol, title: String, subtitle: String, tint: Color, action: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = action).padding(16.dp, 15.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(43.dp).background(tint.copy(.12f), RoundedCornerShape(14.dp)),
            contentAlignment = Alignment.Center
        ) { Glyph(symbol, tint, Modifier.size(22.dp)) }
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
internal fun Preview(reader: VideoReader, uri: String, modifier: Modifier, large: Boolean) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, uri) {
        value = reader.thumbnail(uri, if (large) 960 else 240)
    }
    Box(
        modifier.clip(RoundedCornerShape(if (large) 22.dp else 12.dp)).background(Panel),
        contentAlignment = Alignment.Center
    ) {
        val frame = bitmap
        if (frame != null) {
            Image(frame.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else if (large) {
            Sunset(Modifier.fillMaxHeight(.88f))
        } else {
            Glyph(Symbol.Film, Lilac)
        }
    }
}
