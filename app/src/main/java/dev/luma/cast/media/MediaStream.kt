package dev.luma.cast.media

import android.content.Context
import dev.luma.cast.R
import dev.luma.cast.network.Resource
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MediaStream(
    val path: String,
    val mime: String,
    val resource: suspend (String) -> Resource?,
) {
    companion object {
        suspend fun prepare(
            context: Context,
            video: Video,
            mode: Mode,
            destination: Destination,
            cache: File,
            scope: CoroutineScope,
            progress: (Float) -> Unit,
        ): MediaStream = withContext(Dispatchers.IO) {
            val reader = VideoReader(context)
            val converter = Conversion(context, video)
            if (mode == Mode.TRANSCODE && destination == Destination.CAST && video.durationMs > 0) {
                val segments = Segments(Timeline(video.durationMs), cache, converter, scope)
                segments.get("0.ts") // Fail before a Cast LOAD if this phone cannot encode the video.
                return@withContext MediaStream("index.m3u8", "application/x-mpegURL", segments::get)
            }
            val movie = when (mode) {
                Mode.MP4 -> reader.stream(video, "video/mp4")
                Mode.WEBM -> reader.stream(video, "video/webm")
                else -> {
                    val file = File(cache, "movie.mp4")
                    if (mode == Mode.SMOOTH) prepareSmoothVideo(context, video, file, progress)
                    else converter.mp4(mode, file, progress)
                    Resource.file("video/mp4", file)
                }
            }
            val path = if (mode == Mode.WEBM) "movie.webm" else "movie.mp4"
            val page = if (destination == Destination.BROWSER) browserPage(path, context.getString(R.string.app_name)) else null
            MediaStream(path, movie.type) { request ->
                when (request) {
                    path -> movie
                    "" -> page
                    else -> null
                }
            }
        }

        private fun browserPage(path: String, appName: String): Resource {
            // Only app-controlled values appear in HTML. File names stay private.
            val html = """
                <!doctype html><html><head><meta charset="utf-8"><title>$appName</title>
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>body{margin:0;background:#090810}video{width:100%;height:100vh}</style>
                </head><body><video controls autoplay autofocus src="./$path"></video></body></html>
            """.trimIndent()
            return Resource.bytes("text/html; charset=utf-8", html.toByteArray())
        }
    }
}

/** A bounded look-ahead, independent of the running time of the movie. */
private class Segments(
    private val timeline: Timeline,
    private val cache: File,
    private val converter: Conversion,
    private val scope: CoroutineScope,
) {
    private val parts = SegmentCache(::encode)
    private val playlist = Resource.bytes("application/x-mpegURL", timeline.playlist().toByteArray())

    suspend fun get(path: String): Resource? {
        if (path == "index.m3u8") return playlist
        val index = path.removeSuffix(".ts").toIntOrNull() ?: return null
        if (index !in 0..<timeline.count || path != "$index.ts") return null
        val result = parts.load(index)
        if (index + 1 < timeline.count) scope.launch(Dispatchers.IO) {
            try {
                parts.load(index + 1)
            } catch (_: IOException) {
                // Retry on demand. A speculative read must never abort current playback.
            }
        }
        return result
    }

    private suspend fun encode(index: Int): Resource {
        val file = File(cache, "segment.ts")
        try {
            converter.segment(timeline, index, file)
            if (file.length() !in 1..8_388_608) throw IOException("Invalid segment")
            return Resource.bytes("video/mp2t", file.readBytes())
        } finally {
            file.delete()
        }
    }
}

/** Serialize the shared encoder, but never make a cached HTTP read wait for look-ahead. */
internal class SegmentCache(private val encode: suspend (Int) -> Resource) {
    private val writer = Mutex()
    private val recent = LinkedHashMap<Int, Resource>(4, 0.75f, true)

    @Synchronized private fun cached(index: Int) = recent[index]

    @Synchronized private fun remember(index: Int, part: Resource) {
        recent[index] = part
        if (recent.size > 3) recent.remove(recent.keys.first())
    }

    suspend fun load(index: Int): Resource = cached(index) ?: writer.withLock {
        // Another request may have produced this segment while we waited.
        cached(index) ?: encode(index).also { remember(index, it) }
    }
}
