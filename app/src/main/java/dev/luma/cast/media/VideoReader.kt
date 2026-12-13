package dev.luma.cast.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.system.Os
import android.util.Size
import androidx.core.net.toUri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.MediaInformationSession
import com.arthenica.ffmpegkit.ReturnCode
import dev.luma.cast.network.Resource
import dev.luma.cast.network.at
import java.io.File
import java.io.IOException
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// FFmpegKit indexes SAF descriptors in process-wide, unsynchronized SparseArrays.
// Serialize access to the native bridge. Direct HTTP readers remain independent.
internal val safAccess = Mutex()

// Restrict input to a single local document, including when a playlist is disguised as a movie.
internal val inputOptions = listOf(
    "-protocol_whitelist", "saf",
    "-format_whitelist", "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,mpeg,mpegts,asf,flv,ogg",
)

class VideoReader(private val context: Context) {
    private val resolver get() = context.contentResolver

    suspend fun inspect(uri: Uri): Video = withContext(Dispatchers.IO) {
        require(uri.scheme == "content")
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "Video"
        val (size, modified) = descriptor(uri).use {
            it.statSize to runCatching { Os.fstat(it.fileDescriptor).st_mtime }.getOrDefault(0L)
        }
        if (size <= 0) throw IOException("A seekable local file is required")

        val info = safAccess.withLock {
            val input = FFmpegKitConfig.getSafParameterForRead(context, uri)
            val args = listOf(
                "-v", "error", "-of", "json", "-show_entries",
                "format=format_name,duration:stream=index,codec_type,codec_name,width,height,pix_fmt,avg_frame_rate,r_frame_rate,channels" +
                    ":stream_disposition=attached_pic:stream_tags=language,title:stream_side_data=rotation"
            ) + inputOptions + listOf("-i", input)
            val session = MediaInformationSession.create(args.toTypedArray())
            FFmpegKitConfig.getMediaInformationExecute(session, 5_000)
            session.mediaInformation ?: throw IOException("Cannot probe file")
        }
        val video = info.streams.firstOrNull {
            it.type == "video" && it.allProperties.optJSONObject("disposition")?.optInt("attached_pic") != 1
        } ?: throw IOException("Missing video track")
        val audioTracks = info.streams.filter { it.type == "audio" }.map { stream ->
            val props = stream.allProperties
            val tags = props.optJSONObject("tags")
            AudioTrack(props.getInt("index"), languageTag(tags?.optString("language")),
                tags?.optString("title").orEmpty().trim().take(80), stream.codec.orEmpty(), props.optInt("channels"))
        }
        val audio = audioTracks.firstOrNull()
        val text = info.streams.filter { it.type == "subtitle" }
        val tracks = text.mapNotNull { stream ->
            val props = stream.allProperties
            val tags = props.optJSONObject("tags")
            val index = props.optInt("index", -1)
            if (index < 0 || stream.codec !in textCodecs) return@mapNotNull null
            SubtitleTrack(index, languageTag(tags?.optString("language")),
                tags?.optString("title").orEmpty().trim().take(80), stream.codec.orEmpty())
        }
        val sideData = video.allProperties.optJSONArray("side_data_list")
        val swapsAxes = sideData != null && (0 until sideData.length()).any {
            sideData.optJSONObject(it)?.optInt("rotation")?.rem(180)?.let { angle -> angle != 0 } == true
        }
        val duration = info.duration?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val fps = frameRateOf(video.allProperties.optString("avg_frame_rate")).takeIf { it > 0 }
            ?: frameRateOf(video.allProperties.optString("r_frame_rate"))
        Video(
            uri.toString(), name, size, (duration * 1000).roundToLong(),
            video.width?.toInt() ?: 0, video.height?.toInt() ?: 0,
            info.format.orEmpty(), video.codec.orEmpty(), audio?.codec, video.format.orEmpty(), fps,
            tracks, text.size > tracks.size, swapsAxes, audio?.channels ?: 0,
            audioTracks = audioTracks, modified = modified
        )
    }

    private fun descriptor(uri: Uri) = resolver.openFileDescriptor(uri, "r")
        ?: throw IOException("Could not open document")

    // Reopen the original even on a cache hit. A grant may have been revoked or
    // the file replaced while the TV was disconnected.
    fun stillAvailable(video: Video): Boolean = runCatching {
        descriptor(video.uri.toUri()).use {
            it.statSize == video.size && (video.modified == 0L || Os.fstat(it.fileDescriptor).st_mtime == video.modified)
        }
    }.getOrDefault(false)

    fun stream(video: Video, type: String) = Resource(type, video.size) { offset ->
        ParcelFileDescriptor.AutoCloseInputStream(descriptor(video.uri.toUri())).at(offset)
    }

    suspend fun thumbnail(uri: String, width: Int): Bitmap? = withContext(thumbnailDispatcher) {
        val source = uri.toUri()
        val height = width * 9 / 16
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            runCatching { resolver.loadThumbnail(source, Size(width, height), null) }
                .getOrNull()?.let { return@withContext it }
        }
        val frame = if (android.os.Build.VERSION.SDK_INT < 27) null else runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, source)
                retriever.getScaledFrameAtTime(
                    1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, width, height
                )
            } finally {
                retriever.release()
            }
        }.getOrNull()
        // Android's thumbnail providers often skip AVI. Decode just one scaled frame.
        frame ?: safAccess.withLock { runCatching { fallbackFrame(source, width, height) }.getOrNull() }
    }

    private fun fallbackFrame(source: Uri, width: Int, height: Int): Bitmap? {
        val file = File.createTempFile("frame-", ".jpg", context.cacheDir)
        try {
            val args = listOf("-hide_banner", "-y", "-v", "error") + inputOptions + listOf(
                "-ss", "0.25", "-i", FFmpegKitConfig.getSafParameterForRead(context, source),
                "-map", "0:V:0", "-frames:v", "1", "-vf",
                "scale=$width:$height:force_original_aspect_ratio=decrease", "-q:v", "4", file.path
            )
            val result = FFmpegKit.executeWithArguments(args.toTypedArray())
            return if (ReturnCode.isSuccess(result.returnCode)) BitmapFactory.decodeFile(file.path) else null
        } finally {
            file.delete()
        }
    }

    private companion object {
        val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(2)
    }
}
