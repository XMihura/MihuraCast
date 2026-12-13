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
    private val open: suspend (String) -> Resource?,
) {
    @Volatile var captions: Captions? = null
    val resource: suspend (String) -> Resource? = { name ->
        if (name == CAPTION_FILE) captions?.resource else open(name)
    }

    companion object {
        suspend fun prepare(
            context: Context,
            video: Video,
            mode: Mode,
            destination: Destination,
            cache: File,
            scope: CoroutineScope,
            options: PlaybackOptions = PlaybackOptions(),
            allowDash: Boolean = true,
            progress: (Float) -> Unit,
        ): MediaStream = withContext(Dispatchers.IO) {
            val reader = VideoReader(context)
            val converter = Conversion(context, video, options.rotation)
            fun stream(path: String, mime: String, open: suspend (String) -> Resource?) =
                MediaStream(path, mime, open).apply { captions = options.captions }
            if (allowDash && destination == Destination.CAST && !File(cache, "movie.mp4").exists()) {
                DashStream.create(context, video, mode, cache, converter, scope)?.let {
                    it.captions = options.captions
                    return@withContext it
                }
            } else if (!allowDash) {
                File(cache, "dash").deleteRecursively()
            }
            // Explicit compatibility uses a self-contained MP4 even for receivers without HLS support.
            if (mode == Mode.TRANSCODE && destination == Destination.CAST && video.durationMs > 0) {
                if (video.preferRotatedFile(options.rotation)) {
                    val file = File(cache, "movie.mp4")
                    try {
                        converter.movie(mode, file, progress)
                        val movie = Resource.file("video/mp4", file)
                        return@withContext stream(file.name, movie.type) { name -> movie.takeIf { name == file.name } }
                    } catch (_: InsufficientSpace) {
                        // The segmented path needs only a single temporary segment on disk.
                    }
                }
                val segments = Segments(Timeline(video.durationMs), cache, converter, scope)
                segments.get("0.ts") // Fail before a Cast LOAD if this phone cannot encode the video.
                return@withContext stream("index.m3u8", "application/x-mpegURL", segments::get)
            }
            val movie = when (mode) {
                Mode.MP4 -> reader.stream(video, "video/mp4")
                Mode.WEBM -> if (video.audioTracks.size <= 1) reader.stream(video, "video/webm") else {
                    val file = File(cache, "movie.webm")
                    converter.movie(mode, file, progress)
                    Resource.file("video/webm", file)
                }
                else -> {
                    val file = File(cache, "movie.mp4")
                    if (file.length() == 0L) {
                        val pending = File(cache, "pending.mp4")
                        pending.delete()
                        if (mode == Mode.SMOOTH) prepareSmoothVideo(context, video, pending, options.rotation, progress)
                        else converter.movie(mode, pending, progress)
                        check(pending.length() > 0L && pending.renameTo(file))
                    }
                    Resource.file("video/mp4", file)
                }
            }
            val path = if (mode == Mode.WEBM) "movie.webm" else "movie.mp4"
            val page = if (destination == Destination.BROWSER) browserPage(path, context, options) else null
            stream(path, movie.type) { request ->
                when (request) {
                    path -> movie
                    "" -> page
                    else -> null
                }
            }
        }

        private fun browserPage(path: String, context: Context, options: PlaybackOptions): Resource {
            // Only app-controlled values appear in HTML. File names stay private.
            val appName = context.getString(R.string.app_name)
            val track = options.captions?.let {
                val lang = languageTag(it.track.language)
                val active = if (options.showCaptions) " default" else ""
                """<track kind="subtitles" src="./$CAPTION_FILE" srclang="$lang"$active>"""
            }.orEmpty()
            val speeds = playbackSpeeds.joinToString("") { rate ->
                val selected = if (options.speed == rate) " selected" else ""
                """<option value="$rate"$selected>${rate}×</option>"""
            }
            val controls = context.assets.open("tv-player.js").bufferedReader().use { it.readText() }
            val html = """
                <!doctype html><html><head><meta charset="utf-8"><title>$appName</title>
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <style>html,body{margin:0;background:#070914;height:100%}video{width:100%;height:100%;display:block}
                ${if (options.captions != null) options.subtitleStyle.cueCss() else ""}
                select,button,p{position:fixed;padding:.6em;background:#070914;color:#ffec5e;
                border:1px solid currentColor;font:20px monospace}select{top:4%;right:4%}
                button,p{display:none;top:36%;left:10%;width:80%;box-sizing:border-box;text-align:center}
                a{color:#6ff}select:focus,button:focus,a:focus{outline:3px solid #6ff}</style>
                </head><body><video id="movie" controls autoplay autofocus playsinline tabindex="0" src="./$path">$track</video>
                <button id="start">${context.getString(R.string.web_start)}</button>
                <p id="failure" role="alert">${context.getString(R.string.web_unsupported)}
                <br><a href="./$path">${context.getString(R.string.web_open)}</a></p>
                <select id="rate" aria-label="${context.getString(R.string.speed)}">$speeds</select>
                <script>$controls</script></body></html>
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
