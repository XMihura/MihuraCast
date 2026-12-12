package dev.luma.cast.media

import java.util.Locale
import kotlin.math.roundToInt

data class Video(
    val uri: String,
    val name: String,
    val size: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val format: String,
    val videoCodec: String,
    val audioCodec: String?,
    val pixelFormat: String,
    val frameRate: Double = 0.0,
    val subtitles: List<SubtitleTrack> = emptyList(),
    val hasBitmapSubtitles: Boolean = false,
    val swapsAxes: Boolean = false,
) {
    val extension get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val title get() = name.substringBeforeLast('.').ifBlank { name }
    val sourceMbps: Double? get() = if (size > 0 && durationMs > 0) size / 125.0 / durationMs else null
    val supportsSmoothPlayback get() = frameRate in 49.0..60.5 && durationMs > 0 &&
        width > 0 && height > 0 && "mp4" in format.split(',') &&
        videoCodec in setOf("h264", "hevc") && audioCodec in setOf(null, "aac")

    // High-rate recordings start with Smooth playback selected. Original quality remains available.
    val preferSmoothPlayback get() = supportsSmoothPlayback && (sourceMbps ?: 0.0) >= 24
}

enum class Destination { CAST, BROWSER }
enum class Mode { MP4, WEBM, REMUX, AUDIO, TRANSCODE, SMOOTH }

internal fun frameRateOf(rate: String): Double {
    val numerator = rate.substringBefore('/').toDoubleOrNull() ?: return 0.0
    val denominator = rate.substringAfter('/', "1").toDoubleOrNull() ?: return 0.0
    return (numerator / denominator).takeIf { it.isFinite() && it > 0 } ?: 0.0
}

// A small rotated clip can finish encoding before a Cast receiver fills its HLS buffer.
// Bound both the temporary file and the decoding work. Long or high-resolution videos stay seekable on demand.
internal fun Video.preferRotatedFile(rotation: Int): Boolean =
    rotation != 0 && durationMs in 1..60_000 && frameRate > 0 && frameRate <= 30.5 &&
        width > 0 && height > 0 && width.toLong() * height <= 1280L * 720 &&
        width.toDouble() * height * frameRate * durationMs <= 640.0 * 480 * 30 * 60_000

/** Match the even, aspect-preserving bounds of the AVC scale filter. */
internal fun Video.encodingSize(rotation: Int = 0): Pair<Int, Int>? {
    if (width < 2 || height < 2) return null
    val swapped = swapsAxes xor (rotation % 180 != 0)
    val w = if (swapped) height else width
    val h = if (swapped) width else height
    val scale = minOf(1.0, 1280.0 / width, 720.0 / height)
    fun even(pixels: Int) = (pixels * scale / 2).roundToInt().coerceIn(1, pixels / 2) * 2
    return even(w) to even(h)
}

fun Video.playbackMode(
    destination: Destination, compatibility: Boolean = preferSmoothPlayback, rotation: Int = 0
): Mode {
    if (compatibility) return if (supportsSmoothPlayback) Mode.SMOOTH else Mode.TRANSCODE
    if (rotation != 0) return Mode.TRANSCODE
    val formats = format.split(',')
    val webVideo = videoCodec in setOf("vp8", "vp9", "av1")
    if ("webm" in formats && extension == "webm" && webVideo &&
        audioCodec in setOf(null, "opus", "vorbis")
    ) return Mode.WEBM

    val h264 = videoCodec == "h264" && pixelFormat in setOf("yuv420p", "yuvj420p", "")
    val hevc = videoCodec == "hevc" && destination == Destination.CAST
    if (!h264 && !hevc) return Mode.TRANSCODE
    if (audioCodec !in setOf(null, "aac", "mp3")) return Mode.AUDIO
    if ("mp4" in formats && extension !in setOf("mov", "qt")) return Mode.MP4
    return Mode.REMUX
}

fun clockTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    val prefix = if (minutes < 60) minutes.toString() else
        "%d:%02d".format(Locale.ROOT, minutes / 60, minutes % 60)
    return "%s:%02d".format(Locale.ROOT, prefix, seconds % 60)
}
