package dev.luma.cast.media

import java.util.Locale

/** A seekable VOD playlist. Only requested segments need to exist on disk. */
class Timeline(val durationMs: Long) {
    init {
        require(durationMs in 1..(7L * 24 * 60 * 60 * 1000))
    }

    // Fold tiny tails into the previous segment. Container padding after the last
    // video frame must never trigger a request for an audio-only segment.
    val count = maxOf(1, ((durationMs + STEP_MS - 500) / STEP_MS).toInt())
    fun startMs(index: Int) = index * STEP_MS
    fun lengthMs(index: Int) = if (index == count - 1) durationMs - startMs(index) else STEP_MS

    fun playlist() = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-VERSION:3")
        appendLine("#EXT-X-TARGETDURATION:${STEP_MS / 1000}")
        appendLine("#EXT-X-MEDIA-SEQUENCE:0")
        appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
        repeat(count) { i ->
            appendLine("#EXTINF:${seconds(lengthMs(i))},")
            appendLine("$i.ts")
        }
        appendLine("#EXT-X-ENDLIST")
    }

    companion object {
        const val STEP_MS = 6_000L
        fun seconds(ms: Long) = "%d.%03d".format(Locale.ROOT, ms / 1000, ms % 1000)
    }
}
