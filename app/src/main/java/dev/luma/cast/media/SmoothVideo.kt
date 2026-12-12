package dev.luma.cast.media

import android.content.Context
import android.os.StatFs
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.ScaleAndRotateTransformation
import androidx.media3.transformer.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val VIDEO_BITRATE = 8_000_000

/**
 * Encode once before casting so neither Wi-Fi nor a slow encoder sets the playback
 * cadence. Media3 preserves source timestamps, handles portrait rotation and copies
 * compatible AAC. Transformer calls and cancellation must run on its application looper.
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal suspend fun prepareSmoothVideo(
    context: Context, video: Video, output: File, rotation: Int = 0, progress: (Float) -> Unit,
) {
    // Allow room for audio, container overhead and variation in the encoder's bitrate.
    val estimate = video.durationMs * (VIDEO_BITRATE / 8_000L) * 5 / 4
    if (StatFs(output.parent!!).availableBytes < estimate + 64L * 1024 * 1024) throw InsufficientSpace()
    withContext(Dispatchers.Main.immediate) {
        val scale = minOf(1f, 1280f / maxOf(video.width, video.height), 720f / minOf(video.width, video.height))
        val item = EditedMediaItem.Builder(MediaItem.fromUri(video.uri)).apply {
            if (scale < 1f || rotation != 0) {
                val resize = ScaleAndRotateTransformation.Builder().setScale(scale, scale)
                    .setRotationDegrees(-rotation.toFloat()).build()
                setEffects(Effects(emptyList(), listOf(resize)))
            }
        }.build()
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(item).build())
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)
            .build()
        val settings = VideoEncoderSettings.Builder()
            .setBitrate(VIDEO_BITRATE)
            .setiFrameIntervalSeconds(1f)
            .build()
        val encoders = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(settings)
            .build()
        val finished = CompletableDeferred<ExportResult>()
        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoders)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    finished.complete(exportResult)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    Log.w("MihuraCast", "Smooth playback export failed, code=${exportException.errorCode}")
                    finished.completeExceptionally(exportException)
                }
            }).build()
        try {
            val holder = ProgressHolder()
            transformer.start(composition, output.path)
            while (!finished.isCompleted) {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    progress(holder.progress / 100f)
                }
                delay(250)
            }
            val result = finished.await()
            if (result.videoFrameCount <= 0) throw IOException("Empty video export")
            Log.i("MihuraCast", "Smooth video frames=${result.videoFrameCount} bitrate=${result.averageVideoBitrate}")
            progress(1f)
        } finally {
            if (!finished.isCompleted) transformer.cancel()
        }
    }
}
