package dev.luma.cast.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import com.arthenica.ffmpegkit.FFmpegKitConfig
import dev.luma.cast.network.Resource
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal val textCodecs = setOf("subrip", "mov_text", "webvtt", "ass", "ssa", "text", "srt")
internal const val MAX_BYTES = 4 * 1024 * 1024
internal const val CAPTION_FILE = "captions.vtt"
val playbackSpeeds = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0)

data class SubtitleTrack(val index: Int?, val language: String, val title: String, val codec: String)

class Captions(val track: SubtitleTrack, bytes: ByteArray) {
    val resource = Resource.bytes("text/vtt; charset=utf-8", bytes)
}

data class PlaybackOptions(
    val rotation: Int = 0,
    val speed: Double = 1.0,
    val captions: Captions? = null,
    val showCaptions: Boolean = true,
    val subtitleStyle: SubtitleStyle = SubtitleStyle(),
) {
    init {
        require(rotation in setOf(0, 90, 180, 270))
        require(speed in 0.5..2.0)
    }
}

private val languages by lazy {
    Locale.getISOLanguages().associateBy { code ->
        runCatching { Locale.forLanguageTag(code).isO3Language }.getOrDefault(code)
    }
}

internal fun languageTag(code: String?): String {
    val value = code.orEmpty().lowercase(Locale.ROOT)
    if (!value.matches(Regex("[a-z]{2,3}(-[a-z]{2})?"))) return "und"
    return languages[value] ?: value
}

internal fun subtitleText(bytes: ByteArray): String {
    val bom = bytes.take(2).map { it.toInt() and 255 }
    val text = if (bom == listOf(255, 254) || bom == listOf(254, 255)) {
        bytes.toString(Charsets.UTF_16)
    } else {
        try {
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (_: CharacterCodingException) {
            bytes.toString(charset("windows-1252"))
        }
    }
    require(text.isNotBlank() && '\u0000' !in text)
    return text
}

/** Convert only the requested track. FFmpeg never receives a user-controlled path or URL. */
internal suspend fun prepareCaptions(
    context: Context, video: Video, embedded: SubtitleTrack? = null, external: Uri? = null,
): Captions = withContext(Dispatchers.IO) {
    require((embedded == null) != (external == null))
    if (embedded != null) {
        require(embedded in video.subtitles && embedded.index != null)
        if (embedded.codec == "subrip") {
            video.indexed(context) { subtitles(embedded.index) }?.let {
                return@withContext Captions(embedded, it)
            }
        }
    }
    val output = File.createTempFile("captions-", ".vtt", context.cacheDir)
    var source: File? = null
    try {
        val track = if (external == null) {
            requireNotNull(embedded)
        } else {
            require(external.scheme == "content")
            val resolver = context.contentResolver
            val name = resolver.query(external, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            require(ext in setOf("srt", "vtt", "ass", "ssa"))
            val buffer = ByteArrayOutputStream()
            checkNotNull(resolver.openInputStream(external)).use { input ->
                val block = ByteArray(8192)
                while (true) {
                    ensureActive()
                    val n = input.read(block)
                    if (n < 0) break
                    require(buffer.size() + n <= MAX_BYTES)
                    buffer.write(block, 0, n)
                }
            }
            val text = subtitleText(buffer.toByteArray())
            val file = File.createTempFile("subtitle-", ".$ext", context.cacheDir)
            source = file
            file.writeText(text)
            SubtitleTrack(null, "und", name.take(100), ext)
        }
        suspend fun convert(input: List<String>) {
            val args = listOf("-nostdin", "-v", "error", "-y", "-abort_on", "empty_output_stream") +
                input + listOf("-map_metadata", "-1", "-c:s", "webvtt", "-fs", MAX_BYTES.toString(),
                    "-f", "webvtt", output.path)
            Conversion(context, video).execute(args) {}
        }
        when {
            track.index == null -> {
                val format = when (track.codec) {
                    "ass", "ssa" -> "ass"
                    "vtt" -> "webvtt"
                    else -> "srt"
                }
                convert(listOf("-protocol_whitelist", "file", "-f", format, "-i", checkNotNull(source).path, "-map", "0:s:0"))
            }
            "matroska" in video.format.split(',') -> {
                // An unindexed text track needs a sequential scan. Give it its own local
                // descriptor so it cannot monopolise the SAF bridge used for playback.
                checkNotNull(context.contentResolver.openFileDescriptor(video.uri.toUri(), "r")).use { fd ->
                    convert(listOf("-protocol_whitelist", "pipe", "-f", "matroska", "-discard:v", "all",
                        "-discard:a", "all", "-i", "pipe:${fd.fd}", "-map", "0:${track.index}"))
                }
            }
            else -> safAccess.withLock {
                convert(inputOptions + listOf("-i", FFmpegKitConfig.getSafParameterForRead(context, video.uri.toUri()),
                    "-map", "0:${track.index}"))
            }
        }
        require(output.length() in 1L until MAX_BYTES.toLong())
        val bytes = output.readBytes()
        require(bytes.toString(Charsets.UTF_8).let { it.startsWith("WEBVTT") && " --> " in it })
        Captions(track, bytes)
    } finally {
        source?.delete()
        output.delete()
    }
}
