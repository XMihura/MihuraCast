package dev.luma.cast

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import dev.luma.cast.media.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MediaTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val resolver = context.contentResolver

    private suspend fun sample(ext: String, name: String = "sample", action: suspend (Video) -> Unit) {
        val uri: Uri = checkNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "${context.getString(R.string.app_name)} sample.$ext")
            put(MediaStore.Video.Media.MIME_TYPE, when (ext) {
                "mkv" -> "video/x-matroska"
                "avi" -> "video/avi"
                "webm" -> "video/webm"
                else -> "video/mp4"
            })
        }))
        try {
            resolver.openOutputStream(uri)!!.use { out ->
                instrumentation.context.assets.open("$name.$ext").use { it.copyTo(out) }
            }
            val video = VideoReader(context).inspect(uri)
            assertEquals(160, video.width)
            assertTrue(video.durationMs in 7_000L..8_000L)
            action(video)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private suspend fun prepare(video: Video, destination: Destination, action: suspend (MediaStream) -> Unit) {
        val root = File(context.cacheDir, "test").apply { mkdirs() }
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val stream = MediaStream.prepare(context, video, video.playbackMode(destination, false),
                destination, root, scope) {}
            action(stream)
        } finally {
            scope.coroutineContext.job.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    // Header/magic checks alone miss an MP4 with a completely empty video track.
    private fun assertDecodes(bytes: ByteArray, ext: String, audio: Boolean = true) {
        val file = File.createTempFile("verify-", ".$ext", context.cacheDir)
        try {
            file.writeBytes(bytes)
            val decode = FFmpegKit.executeWithArguments(arrayOf(
                "-v", "error", "-xerror", "-abort_on", "empty_output_stream",
                "-i", file.path, "-map", "0:v:0", "-map", if (audio) "0:a:0" else "0:a:0?", "-f", "null", "-"
            ))
            assertTrue(decode.allLogsAsString, ReturnCode.isSuccess(decode.returnCode))
        } finally {
            file.delete()
        }
    }

    @Test fun directAndRemux() = runBlocking {
        for (ext in listOf("mp4", "mkv")) sample(ext) { video ->
            assertEquals(if (ext == "mp4") Mode.MP4 else Mode.REMUX, video.playbackMode(Destination.CAST, false))
            prepare(video, Destination.CAST) { stream ->
                val movie = checkNotNull(stream.resource(stream.path))
                val bytes = movie.open(0).use { it.readBytes() }
                assertDecodes(bytes, "mp4")
                assertEquals("ftyp", String(bytes, 4, 4))
                assertArrayEquals(bytes.copyOfRange(32, bytes.size), movie.open(32).use { it.readBytes() })
                if (ext == "mp4") {
                    assertArrayEquals(instrumentation.context.assets.open("sample.mp4").use { it.readBytes() }, bytes)
                }
            }
        }
    }

    @Test fun aviToHls() = runBlocking {
        sample("avi") { video ->
            assertNotNull(VideoReader(context).thumbnail(video.uri, 240))
            assertEquals(Mode.TRANSCODE, video.playbackMode(Destination.CAST, false))
            prepare(video, Destination.CAST) { stream ->
                val playlist = stream.resource(stream.path)!!.open(0).bufferedReader().use { it.readText() }
                assertTrue(playlist.contains("1.ts"))
                assertNull(stream.resource("../1.ts"))
                for (i in listOf(1, 0)) {
                    val bytes = stream.resource("$i.ts")!!.open(0).use { it.readBytes() }
                    assertDecodes(bytes, "ts")
                    assertTrue(bytes.size > 188)
                    assertEquals(0x47.toByte(), bytes.first())
                    assertEquals(0, bytes.size % 188)
                }
            }
        }
    }

    @Test fun webmAndUnsupportedAudio() = runBlocking {
        sample("webm") { video ->
            assertEquals(Mode.WEBM, video.playbackMode(Destination.CAST, false))
            prepare(video, Destination.CAST) { stream ->
                assertEquals("video/webm", stream.mime)
                val bytes = stream.resource(stream.path)!!.open(0).use { it.readBytes() }
                assertDecodes(bytes, "webm")
            }
        }
        sample("mkv", "ac3") { video ->
            assertEquals(Mode.AUDIO, video.playbackMode(Destination.CAST, false))
            prepare(video, Destination.CAST) { stream ->
                val bytes = stream.resource(stream.path)!!.open(0).use { it.readBytes() }
                assertDecodes(bytes, "mp4")
            }
        }
    }

    @Test fun clipWithoutAudio() = runBlocking {
        sample("avi", "silent") { video ->
            assertNull(video.audioCodec)
            prepare(video, Destination.CAST) { stream ->
                val bytes = stream.resource("0.ts")!!.open(0).use { it.readBytes() }
                assertDecodes(bytes, "ts", audio = false)
            }
        }
    }

    @Test fun browserMp4() = runBlocking {
        sample("avi") { video ->
            prepare(video, Destination.BROWSER) { stream ->
                val page = stream.resource("")!!.open(0).bufferedReader().use { it.readText() }
                assertTrue(page.contains("<title>${context.getString(R.string.app_name)}</title>"))
                assertTrue(page.contains("./movie.mp4"))
                val bytes = stream.resource("movie.mp4")!!.open(0).use { it.readBytes() }
                assertDecodes(bytes, "mp4")
                assertEquals("ftyp", String(bytes, 4, 4))
            }
        }
    }
}
