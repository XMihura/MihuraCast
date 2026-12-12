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
        val (width, height) = video.encodingSize(rotation) ?: return@lazy null
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
        MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
    }

    suspend fun mp4(mode: Mode, output: File, progress: (Float) -> Unit) = safAccess.withLock {
        val estimate = if (mode == Mode.TRANSCODE) video.durationMs * 550 else video.size
        if (StatFs(output.parent!!).availableBytes < estimate + 32L * 1024 * 1024) throw InsufficientSpace()
        val args = input() + tracks(mode) + listOf("-f", "mp4", output.path)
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

    private fun input(start: String? = null): List<String> = buildList {
        addAll(listOf("-hide_banner", "-nostdin", "-y", "-v", "error", "-abort_on", "empty_output_stream"))
        addAll(inputOptions)
        if (start != null) addAll(listOf("-ss", start))
        addAll(listOf("-i", FFmpegKitConfig.getSafParameterForRead(context, video.uri.toUri())))
    }

    private fun tracks(mode: Mode): List<String> = buildList {
        addAll(listOf("-map", "0:V:0", "-map", "0:a:0?", "-map_metadata", "-1", "-map_chapters", "-1"))
        if (mode == Mode.TRANSCODE) {
            val (w, h) = checkNotNull(video.encodingSize(rotation))
            // Scale before transposing to keep the rotation buffer small, even for a 4K source.
            val size = if (rotation % 180 == 0) "$w:$h" else "$h:$w"
            val turn = when (rotation) {
                90 -> ",transpose=clock"
                180 -> ",hflip,vflip"
                270 -> ",transpose=cclock"
                else -> ""
            }
            addAll(listOf(
                "-vf", "scale=$size$turn,setsar=1,format=nv12",
                "-c:v", "h264_mediacodec", "-b:v", "3500k", "-g", "60", "-bf", "0",
                // Keep in-band parameter sets. Some MediaCodec encoders otherwise emit
                // zero video packets for MP4 while still returning a successful status.
                "-fpsmax", "30", "-flags:v", "-global_header"
            ))
            encoder?.let { addAll(listOf("-codec_name:v", it)) }
        } else {
            addAll(listOf("-c:v", "copy"))
            if (video.videoCodec == "hevc") addAll(listOf("-tag:v", "hvc1"))
        }
        if (mode == Mode.REMUX) addAll(listOf("-c:a", "copy"))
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
