package dev.luma.cast.media

import android.content.Context
import androidx.core.content.edit
import java.util.Locale

enum class SubtitleEdge { OUTLINE, SHADOW, NONE }

/** The phone preview, Cast sender and browser all use the same palette. */
enum class SubtitlePreset(val foreground: Int, val edge: SubtitleEdge, val bold: Boolean) {
    CLASSIC(0xFFFFFFFF.toInt(), SubtitleEdge.OUTLINE, false),
    TARANTINO(0xFFFFBF24.toInt(), SubtitleEdge.SHADOW, true),
    ICE_BLUE(0xFF95ECFF.toInt(), SubtitleEdge.SHADOW, false),
    HIGH_CONTRAST(0xFFFFFFFF.toInt(), SubtitleEdge.NONE, true);

    val boxed get() = this == HIGH_CONTRAST
}

enum class SubtitleSize(val percent: Int) {
    SMALL(80), NORMAL(100), LARGE(125);

    val scale get() = percent / 100f
}

data class SubtitleStyle(
    val preset: SubtitlePreset = SubtitlePreset.CLASSIC,
    val size: SubtitleSize = SubtitleSize.NORMAL,
)

internal class SubtitlePreferences(context: Context) {
    private val prefs = context.getSharedPreferences("subtitles", Context.MODE_PRIVATE)

    fun read(): SubtitleStyle {
        val preset = prefs.getString("preset", null)
        val size = prefs.getString("size", null)
        return SubtitleStyle(
            SubtitlePreset.entries.find { it.name == preset } ?: SubtitlePreset.CLASSIC,
            SubtitleSize.entries.find { it.name == size } ?: SubtitleSize.NORMAL,
        )
    }

    fun save(style: SubtitleStyle) {
        prefs.edit {
            putString("preset", style.preset.name)
            putString("size", style.size.name)
        }
    }
}

/** Keep styles out of the WebVTT bytes so a style change never invalidates a subtitle track. */
internal fun SubtitleStyle.cueCss(): String {
    val color = String.format(Locale.ROOT, "#%06X", preset.foreground and 0xFFFFFF)
    val background = if (preset.boxed) "#000" else "transparent"
    val weight = if (preset.bold) "bold" else "normal"
    val shadow = when (preset.edge) {
        SubtitleEdge.NONE -> "none"
        SubtitleEdge.SHADOW -> ".07em .09em .07em #000"
        SubtitleEdge.OUTLINE -> "-.05em 0 #000,.05em 0 #000,0 -.05em #000,0 .05em #000"
    }
    return "video::cue{color:$color;background-color:$background;font-family:sans-serif;" +
        "font-size:${size.percent}%;font-weight:$weight;text-shadow:$shadow}"
}
