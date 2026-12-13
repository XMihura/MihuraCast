package dev.luma.cast.media

import java.util.Locale
import kotlin.math.roundToInt

data class AudioTrack(
    val index: Int, val language: String, val title: String, val codec: String, val channels: Int,
)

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
    val audioChannels: Int = 0,
    val audioTracks: List<AudioTrack> = emptyList(),
    val audioIndex: Int? = audioTracks.firstOrNull()?.index,
    val modified: Long = 0,
) {
    val selectedAudio get() = audioTracks.firstOrNull { it.index == audioIndex }

    fun withAudio(track: AudioTrack): Video {
        require(track in audioTracks)
        return copy(audioIndex = track.index, audioCodec = track.codec, audioChannels = track.channels)
    }

    val extension get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val title get() = name.substringBeforeLast('.').ifBlank { name }
    val sourceMbps: Double? get() = if (size > 0 && durationMs > 0) size / 125.0 / durationMs else null
    // Media3 Transformer picks its own audio stream. Only offer it for unambiguous sources.
    val supportsSmoothPlayback get() = audioTracks.size <= 1 && frameRate in 49.0..60.5 && durationMs > 0 &&
        width > 0 && height > 0 && "mp4" in format.split(',') &&
        videoCodec in setOf("h264", "hevc") && audioCodec in setOf(null, "aac") && audioChannels <= 2

    // High-rate recordings start with Smooth playback selected. Original quality remains available.
    val preferSmoothPlayback get() = supportsSmoothPlayback && (sourceMbps ?: 0.0) >= 24
}

enum class Destination { CAST, BROWSER }
enum class Mode { MP4, WEBM, REMUX, AUDIO, TRANSCODE, SMOOTH, COMPATIBLE }
enum class Profile { STANDARD, SMOOTH, COMPATIBLE }

/** Only use well-known model hints. Never infer a TV's capabilities from its friendly name. */
enum class Receiver { OTHER, CHROMECAST, HUB, HUB_MAX, AUDIO_ONLY }

internal fun receiverType(model: String?, audio: Boolean, video: Boolean): Receiver = when {
    audio && !video -> Receiver.AUDIO_ONLY
    else -> when (model?.trim()?.lowercase(Locale.ROOT)) {
        "chromecast" -> Receiver.CHROMECAST
        "google nest hub", "nest hub", "google home hub" -> Receiver.HUB
        "google nest hub max", "nest hub max" -> Receiver.HUB_MAX
        else -> Receiver.OTHER
    }
}

/** A conservative default for the original Chromecast family and small displays, always overridable. */
fun Video.recommendedProfile(receiver: Receiver = Receiver.OTHER): Profile {
    val long = maxOf(width, height)
    val short = minOf(width, height)
    val over720 = long > 1280 || short > 720
    val needsAdaptation = when (receiver) {
        Receiver.CHROMECAST -> videoCodec !in setOf("h264", "vp8") ||
            long > 1920 || short > 1080 || (over720 && frameRate > 30.5) || frameRate > 60.5
        Receiver.HUB, Receiver.HUB_MAX -> over720 || videoCodec !in setOf("h264", "vp9") ||
            frameRate > if (receiver == Receiver.HUB_MAX) 30.5 else 60.5
        else -> false
    }
    if (receiver == Receiver.HUB_MAX && frameRate > 30.5) return Profile.COMPATIBLE
    if (supportsSmoothPlayback && (needsAdaptation || preferSmoothPlayback)) return Profile.SMOOTH
    return if (needsAdaptation) Profile.COMPATIBLE else Profile.STANDARD
}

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

/** Try the exact dimensions first. Older chipsets may require aligned or smaller frame sizes. */
internal fun Video.encoderSizes(rotation: Int): List<Pair<Int, Int>> {
    val original = encodingSize(rotation) ?: return emptyList()
    val (width, height) = original
    fun aligned(n: Int) = maxOf(128, (n + 15) / 16 * 16)
    return buildList {
        add(original)
        for (limit in listOf(1280, 960, 848, 640)) {
            val scale = minOf(1.0, limit.toDouble() / maxOf(width, height))
            add(aligned((width * scale).roundToInt()) to aligned((height * scale).roundToInt()))
        }
    }.distinct()
}

fun Video.playbackMode(
    destination: Destination, profile: Profile = recommendedProfile(), rotation: Int = 0
): Mode {
    if (profile == Profile.COMPATIBLE) return Mode.COMPATIBLE
    if (profile == Profile.SMOOTH && supportsSmoothPlayback) return Mode.SMOOTH
    if (rotation != 0) return Mode.TRANSCODE
    val formats = format.split(',')
    val webVideo = videoCodec in setOf("vp8", "vp9", "av1")
    if ("webm" in formats && extension == "webm" && webVideo &&
        audioCodec in setOf(null, "opus", "vorbis") && audioChannels <= 2
    ) return Mode.WEBM

    val h264 = videoCodec == "h264" && pixelFormat in setOf("yuv420p", "yuvj420p", "")
    val hevc = videoCodec == "hevc" && destination == Destination.CAST &&
        pixelFormat in setOf("yuv420p", "yuv420p10le", "")
    if (!h264 && !hevc) return Mode.TRANSCODE
    if (audioChannels > 2 || audioCodec !in setOf(null, "aac", "mp3") ||
        (destination == Destination.BROWSER && audioCodec == "mp3")) return Mode.AUDIO
    // A receiver can choose its own default track when given a multi-audio file directly.
    if ("mp4" in formats && extension !in setOf("mov", "qt") && audioTracks.size <= 1) return Mode.MP4
    return Mode.REMUX
}

fun clockTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    val minutes = seconds / 60
    val prefix = if (minutes < 60) minutes.toString() else
        "%d:%02d".format(Locale.ROOT, minutes / 60, minutes % 60)
    return "%s:%02d".format(Locale.ROOT, prefix, seconds % 60)
}
