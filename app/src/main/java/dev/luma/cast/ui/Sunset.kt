package dev.luma.cast.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import kotlin.random.Random

/** The phone and TV share the same little landscape, drawn at the display's native resolution. */
@Composable
fun Sunset(modifier: Modifier = Modifier) {
    Canvas(modifier.aspectRatio(360f / 216f)) {
        val factor = size.width / 360f
        scale(factor, pivot = Offset.Zero) {
            drawCircle(
                Brush.radialGradient(listOf(Color(0x484F3899), Color.Transparent), Offset(188f, 112f), 125f),
                125f, Offset(188f, 112f)
            )
            val random = Random(48)
            repeat(70) {
                val x = random.nextFloat() * 340 + 10
                val y = random.nextFloat() * 155 + 5
                drawCircle(Color(0xFFBEB1FD).copy(alpha = random.nextFloat() * .55f), .4f + random.nextFloat() * .6f, Offset(x, y))
            }
            fun glint(x: Float, y: Float, r: Float, color: Color) {
                drawPath(Path().apply {
                    moveTo(x - r, y)
                    quadraticTo(x, y, x, y - 1.35f * r)
                    quadraticTo(x, y, x + r, y)
                    quadraticTo(x, y, x, y + 1.35f * r)
                    quadraticTo(x, y, x - r, y)
                }, color)
            }
            glint(39f, 58f, 4f, Color(0xFFAC97EC))
            glint(281f, 16f, 3f, Color(0xFFFDBF9D))
            glint(327f, 80f, 5f, Color(0xFFD6BEFF))
            glint(73f, 25f, 2.2f, Color(0xFFFFAE9E))
            glint(343f, 119f, 1.9f, Color(0xFFB090FE))
            drawOval(
                Brush.horizontalGradient(listOf(Color.Transparent, Color(0x665C4782), Color.Transparent), 15f, 350f),
                Offset(15f, 184f), Size(335f, 5f)
            )
            for (x in listOf(107f, 272f)) {
                val foot = if (x < 180f) x - 14f else x + 14f
                drawLine(Color(0xFF938AA9), Offset(x, 169f), Offset(foot, 185f), 4f, StrokeCap.Round)
            }
            drawRoundRect(
                Brush.linearGradient(listOf(Color(0xFFE0D5FD), Color(0xFF645282), Color(0xFFB4A9CD)),
                    Offset(60f, 30f), Offset(250f, 190f)),
                Offset(62f, 30f), Size(254f, 146f), CornerRadius(10f)
            )
            drawRoundRect(Color(0xFF171229), Offset(63.7f, 31.7f), Size(250.6f, 142.6f), CornerRadius(8.5f))
            val screen = Path().apply { addRoundRect(RoundRect(Rect(68f, 36f, 310f, 169f), CornerRadius(5f))) }
            clipPath(screen) { translate(68f, 36f) { landscape() } }
            drawCircle(Color(0xFFDDD0FF), 1f, Offset(189f, 172f))
            drawRoundRect(Color(0x770C0817), Offset(37f, 105f), Size(60f, 98f), CornerRadius(10f))
            drawRoundRect(
                Brush.linearGradient(listOf(Color(0xFFDED8FF), Color(0xFF8174A9)), Offset(33f, 103f), Offset(85f, 203f)),
                Offset(32f, 101f), Size(58f, 104f), CornerRadius(11f)
            )
            drawRoundRect(Color(0xFF171329), Offset(34f, 103f), Size(54f, 100f), CornerRadius(9f))
            val phone = Path().apply { addRoundRect(RoundRect(Rect(37f, 106f, 85f, 200f), CornerRadius(7f))) }
            clipPath(phone) {
                translate(-32f, 106f) { scale(.71f, Offset.Zero) { landscape() } }
            }
            drawCircle(Color(0xFF18162B), 1.8f, Offset(61f, 110f))
            drawLine(Color.White.copy(.8f), Offset(52f, 196f), Offset(70f, 196f), 1.8f, StrokeCap.Round)
            drawCircle(Color(0xFFCAB4FF), 2.4f, Offset(38f, 92f))
            for (radius in listOf(9f, 16f)) {
                drawArc(Color(0xFFCAB4FF), -90f, 90f, false, Offset(38f - radius, 92f - radius),
                    Size(radius * 2, radius * 2), style = Stroke(2.6f, cap = StrokeCap.Round))
            }
        }
    }
}

private fun DrawScope.landscape() {
    val random = Random(24)
    fun band(colors: List<Color>, y: Float, h: Float) {
        drawRect(Brush.verticalGradient(colors, y, y + h), Offset(0f, y), Size(242f, h))
    }
    band(listOf(Color(0xFF4A398F), Color(0xFFA161CE), Color(0xFFFF879E), Color(0xFFFFC38B)), 0f, 90f)
    repeat(45) {
        drawCircle(Color.White.copy(random.nextFloat() * .7f), .25f + random.nextFloat() * .48f,
            Offset(random.nextFloat() * 242, random.nextFloat() * 49))
    }
    drawCircle(Brush.radialGradient(listOf(Color(0x88FFE3A0), Color.Transparent), Offset(131f, 57f), 60f),
        60f, Offset(131f, 57f))
    drawCircle(Brush.verticalGradient(listOf(Color(0xFFFFF4C1), Color(0xFFFFB075)), 33f, 79f),
        23f, Offset(131f, 57f))
    repeat(12) {
        val x = random.nextFloat() * 225f
        val y = 36 + random.nextFloat() * 35
        drawRoundRect(Color(0x42FFD4BD), Offset(x, y), Size(10 + random.nextFloat() * 35, .6f + random.nextFloat() * 1.5f), CornerRadius(2f))
    }
    fun ridge(color: Color, bottom: Float, vararg coordinates: Int) {
        drawPath(Path().apply {
            moveTo(0f, bottom)
            for (i in coordinates.indices step 2) lineTo(coordinates[i].toFloat(), coordinates[i + 1].toFloat())
            lineTo(242f, bottom)
            close()
        }, color)
    }
    ridge(Color(0xFFC16E9E), 90f, 0,48, 43,59, 74,47, 90,61, 99,56, 126,73, 156,57, 163,60, 194,40, 242,56)
    ridge(Color(0xFF9458A4), 90f, 0,40, 21,44, 37,37, 74,62, 82,59, 124,80, 147,71, 175,67, 215,43, 242,41)
    ridge(Color(0xFF603C8B), 90f, 0,52, 17,57, 24,54, 47,68, 75,71, 97,82, 116,85, 141,79, 165,77, 210,56, 242,53)
    band(listOf(Color(0xFFFFA285), Color(0xFFB579C0), Color(0xFF584699)), 86f, 48f)
    repeat(85) {
        val y = 86f + random.nextFloat() * 46
        val x = 130f + (random.nextFloat() - .5f) * (.5f * (y - 86) + 14)
        drawLine(Color(0x88FFDD93), Offset(x - 5f, y), Offset(x + random.nextFloat() * 7f, y), .85f)
    }
    val shore = Color(0xFF39296B)
    ridge(shore, 90f, 0,55, 25,65, 38,66, 65,78, 91,86, 119,90, 128,90, 172,83, 190,72, 216,70, 242,58)
    fun pine(x: Float, y: Float, h: Float, color: Color) {
        drawLine(color, Offset(x, y), Offset(x, y - h * .75f), h / 36)
        for (k in 1..5) {
            val top = y - h + (k - 1) * .14f * h
            val width = h * (.036f + k * .024f)
            drawPath(Path().apply {
                moveTo(x, top)
                lineTo(x - width, top + .32f * h)
                lineTo(x + width, top + .32f * h)
                close()
            }, color)
        }
    }
    repeat(100) {
        val x = random.nextFloat() * 242
        val edge = kotlin.math.abs(x - 124) / 124f
        val h = edge * (random.nextFloat() * 17f + 12f)
        if (edge < .15f) return@repeat
        pine(x, 89f - edge * 8, h, shore)
    }
    val front = Color(0xFF211C48)
    ridge(front, 134f, 0,85, 38,92, 67,99, 97,116, 135,127, 172,118, 212,101, 242,94)
    repeat(30) {
        val x = random.nextFloat() * 70f
        pine(x, 103f + x * .2f, (75 - x) * (.35f + random.nextFloat() * .6f), front)
        pine(242 - x, 108f + x * .32f, (75 - x) * (.25f + random.nextFloat() * .8f), front)
    }
    pine(32f, 109f, 57f, front)
    pine(205f, 113f, 53f, front)
}
