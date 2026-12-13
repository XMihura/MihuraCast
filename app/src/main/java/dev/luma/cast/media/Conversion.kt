package dev.luma.cast.media

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.StatFs
import androidx.core.net.toUri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

class InsufficientSpace : IOException()

/** One conversion per session. Never interpolate document names into FFmpeg commands. */
internal class Conversion(private val context: Context, private val video: Video, private val rotation: Int = 0) {
    // Choosing AVC by MIME alone can start an encoder which then rejects the first
    // frame (e.g. Qualcomm's 128px minimum height). Resolve once for the whole movie.
    private val encoder by lazy {
        val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        video.encoderSizes(rotation).firstNotNullOfOrNull { size ->
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.first, size.second)
            try {
                codecs.findEncoderForFormat(format)?.let { it to size }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    suspend fun movie(mode: Mode, output: File, progress: (Float) -> Unit) = safAccess.withLock {
        val encode = mode == Mode.TRANSCODE || mode == Mode.COMPATIBLE
        val estimate = if (encode && video.durationMs > 0) video.durationMs * 550 else video.size
        if (StatFs(output.parent!!).availableBytes < estimate + 32L * 1024 * 1024) throw InsufficientSpace()
        // Put the MP4 index before the video for receivers that don't seek to the end on startup.
        val format = if (mode == Mode.WEBM) listOf("-f", "webm")
            else listOf("-movflags", "+faststart", "-f", "mp4")
        val args = input() + tracks(mode) + format + output.path
        execute(args, progress)
    }

    suspend fun segment(timeline: Timeline, index: Int, output: File) = safAccess.withLock {
        val start = Timeline.seconds(timeline.startMs(index))
        // Remove the AAC encoder delay on each independently encoded segment. Start TS
        // continuity counters afresh while keeping timestamps on the movie timeline.
        val args = input(start) + tracks(Mode.TRANSCODE) + listOf(
            "-t", Timeline.seconds(timeline.lengthMs(index)),
            "-output_ts_offset", start, "-muxdelay", "0",
            "-bsf:a", "noise=drop='lt(pts,0)'", "-mpegts_flags", "+initial_discontinuity",
            "-f", "mpegts", output.path
        )
        execute(args) {}
    }

    /** Keep the demuxer and muxer on the same millisecond clock. Decide at each
     * keyframe and retain the entire GOP in decode order. Cutting by individual
     * PTS would put HEVC leading pictures before the keyframe they reference. */
    suspend fun dash(mode: Mode, startMs: Long, lengthMs: Long, last: Boolean, output: File) = safAccess.withLock {
        val start = Timeline.seconds(startMs)
        val end = Timeline.seconds(lengthMs)
        val args = input(start, absoluteSeek = true) + tracks(mode) + buildList {
            val upper = if (last) lengthMs + 250 else lengthMs - 6
            val keepGop = "if(key,st(0,between(pts,-5,$upper)),ld(0))"
            addAll(listOf("-copytb", "1", "-bsf:v", "noise=drop='not($keepGop)'"))
            if (mode == Mode.AUDIO) {
                addAll(listOf("-af", "aresample=48000:async=1:first_pts=0,apad,atrim=end_sample=${lengthMs * 48}"))
            }
            addAll(listOf("-bsf:a", "noise=drop='lt(pts,0)'", "-t", end, "-output_ts_offset", start,
                "-format_options", "video_track_timescale=1000", "-seg_duration", "60", "-f", "dash", output.path))
        }
        execute(args) {}
    }

    private fun input(start: String? = null, absoluteSeek: Boolean = false): List<String> = buildList {
        addAll(listOf("-hide_banner", "-nostdin", "-y", "-v", "error", "-abort_on", "empty_output_stream"))
        addAll(inputOptions)
        if (absoluteSeek) addAll(listOf("-seek_timestamp", "1"))
        if (start != null) addAll(listOf("-ss", start))
        addAll(listOf("-i", FFmpegKitConfig.getSafParameterForRead(context, video.uri.toUri())))
    }

    private fun tracks(mode: Mode): List<String> = buildList {
        val audio = video.audioIndex?.let { "0:$it" } ?: "0:a:0?"
        addAll(listOf("-map", "0:V:0", "-map", audio, "-map_metadata", "-1", "-map_chapters", "-1"))
        if (mode == Mode.TRANSCODE || mode == Mode.COMPATIBLE) {
            val original = checkNotNull(video.encodingSize(rotation))
            val frame = encoder?.second ?: original
            val (w, h) = frame
            // Scale before transposing to keep the rotation buffer small, even for a 4K source.
            val size = if (rotation % 180 == 0) "$w:$h" else "$h:$w"
            val scale = if (frame == original) "scale=$size" else
                "scale=$size:force_original_aspect_ratio=decrease:force_divisible_by=2,pad=$size:(ow-iw)/2:(oh-ih)/2"
            val turn = when (rotation) {
                90 -> ",transpose=clock"
                180 -> ",hflip,vflip"
                270 -> ",transpose=cclock"
                else -> ""
            }
            addAll(listOf(
                "-vf", "$scale$turn,setsar=1,format=nv12",
                "-c:v", "h264_mediacodec", "-b:v", "3500k", "-g", "60", "-bf", "0",
                // Keep in-band parameter sets. Some MediaCodec encoders otherwise emit
                // zero video packets for MP4 while still returning a successful status.
                "-fpsmax", "30", "-flags:v", "-global_header"
            ))
            encoder?.let { addAll(listOf("-codec_name:v", it.first)) }
        } else {
            addAll(listOf("-c:v", "copy"))
            if (video.videoCodec == "hevc") addAll(listOf("-tag:v", "hvc1"))
        }
        if (mode == Mode.REMUX || mode == Mode.WEBM) addAll(listOf("-c:a", "copy"))
        else addAll(listOf("-c:a", "aac", "-b:a", "160k", "-ar", "48000", "-ac", "2"))
    }

    internal suspend fun execute(args: List<String>, progress: (Float) -> Unit) {
        // Wait for the native writer to finish before deleting its session directory, even on Stop.
        val finished = CompletableDeferred<Unit>()
        try {
            suspendCancellableCoroutine<Unit> { continuation ->
                val session = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray(), { result ->
                    finished.complete(Unit)
                    if (ReturnCode.isSuccess(result.returnCode)) continuation.resume(Unit)
                    else continuation.resumeWithException(IOException("Media conversion failed"))
                }, null, { stats ->
                    if (video.durationMs > 0) progress((stats.time / video.durationMs).toFloat().coerceIn(0f, 1f))
                })
                continuation.invokeOnCancellation { session.cancel() }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { withTimeoutOrNull(5_000) { finished.await() } }
            throw e
        }
    }
}
