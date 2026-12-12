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
            if (name == "tracks") {
                assertEquals(320, video.width)
                assertTrue(video.durationMs in 3_900L..4_200L)
            } else {
                assertEquals(160, video.width)
                assertTrue(video.durationMs in 7_000L..8_000L)
            }
            action(video)
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    private suspend fun prepare(video: Video, destination: Destination, options: PlaybackOptions = PlaybackOptions(),
                                profile: Profile = Profile.STANDARD,
                                action: suspend (MediaStream) -> Unit) {
        val root = File(context.cacheDir, "test-${java.util.UUID.randomUUID()}").apply { check(mkdirs()) }
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val stream = MediaStream.prepare(context, video, video.playbackMode(destination, profile, options.rotation),
                destination, root, scope, options) {}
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

    @Test fun compatibilityCreatesSeekableMp4ForBothDestinations() = runBlocking {
        sample("avi") { video ->
            assertEquals(1, video.audioChannels)
            for (destination in Destination.entries) prepare(video, destination, profile = Profile.COMPATIBLE) { stream ->
                assertEquals("movie.mp4", stream.path)
                assertEquals("video/mp4", stream.mime)
                val bytes = stream.resource(stream.path)!!.open(0).use { it.readBytes() }
                val boxes = bytes.toString(Charsets.ISO_8859_1)
                assertTrue(boxes.indexOf("moov") in 0 until boxes.indexOf("mdat"))
                assertDecodes(bytes, "mp4")
            }
        }
    }

    @Test fun directAndRemux() = runBlocking {
        for (ext in listOf("mp4", "mkv")) sample(ext) { video ->
            assertEquals(if (ext == "mp4") Mode.MP4 else Mode.REMUX, video.playbackMode(Destination.CAST, Profile.STANDARD))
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
            assertEquals(Mode.TRANSCODE, video.playbackMode(Destination.CAST, Profile.STANDARD))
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
            assertEquals(Mode.WEBM, video.playbackMode(Destination.CAST, Profile.STANDARD))
            prepare(video, Destination.CAST) { stream ->
                assertEquals("video/webm", stream.mime)
                val bytes = stream.resource(stream.path)!!.open(0).use { it.readBytes() }
                assertDecodes(bytes, "webm")
            }
        }
        sample("mkv", "ac3") { video ->
            assertEquals(Mode.AUDIO, video.playbackMode(Destination.CAST, Profile.STANDARD))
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

    @Test fun textTracksUseTheSelectedLanguageAndPreserveVideo() = runBlocking {
        for (ext in listOf("mkv", "mp4")) sample(ext, "tracks") { video ->
            assertEquals(listOf("es", "en"), video.subtitles.map { it.language })
            assertEquals(listOf(2, 3), video.subtitles.map { it.index })
            for (track in video.subtitles) {
                val captions = prepareCaptions(context, video, track)
                prepare(video, Destination.CAST, PlaybackOptions(captions = captions)) { stream ->
                    val text = checkNotNull(stream.resource(CAPTION_FILE))
                    assertTrue(text.type.startsWith("text/vtt"))
                    val body = text.open(0).bufferedReader().use { it.readText() }
                    assertTrue(body.startsWith("WEBVTT"))
                    assertTrue(" --> " in body)
                    assertEquals(track.language == "es", "¡Acción!" in body)
                    assertEquals(track.language == "en", "Action!" in body)
                    assertEquals("movie.mp4", stream.path)
                    if (ext == "mp4") assertEquals(video.size, stream.resource(stream.path)!!.length)
                }
            }
            prepare(video, Destination.CAST) { stream -> assertNull(stream.resource(CAPTION_FILE)) }
        }
    }

    @Test fun externalSubtitlesAndBrowserSpeed() = runBlocking {
        sample("mp4", "tracks") { video ->
            val srt = "1\r\n00:00:00,100 --> 00:00:02,000\r\n¡Qué tal!\r\nSegunda línea\r\n\r\n"
            val vtt = "WEBVTT\n\n00:00:00.100 --> 00:00:02.000\n¡Qué tal!\nSegunda línea\n\n"
            val ass = "[Script Info]\nScriptType: v4.00+\n[Events]\n" +
                "Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n" +
                "Dialogue: 0,0:00:00.10,0:00:02.00,Default,,0,0,0,,¡Qué tal!\\NSegunda línea\n"
            val ssa = ass.replace("v4.00+", "v4.00").replace("Layer,", "Marked,")
                .replace("Dialogue: 0,", "Dialogue: Marked=0,")
            for ((ext, bytes) in listOf("srt" to srt.toByteArray(charset("windows-1252")),
                "vtt" to vtt.toByteArray(), "ass" to ass.toByteArray(), "ssa" to ssa.toByteArray())) {
                val uri = checkNotNull(resolver.insert(MediaStore.Files.getContentUri("external"), ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "Mihura subtitles.$ext")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
                try {
                    resolver.openOutputStream(uri)!!.use { it.write(bytes) }
                    val captions = prepareCaptions(context, video, external = uri)
                    prepare(video, Destination.BROWSER, PlaybackOptions(speed = 1.5, captions = captions)) { stream ->
                        val page = stream.resource("")!!.open(0).bufferedReader().use { it.readText() }
                        assertTrue("./captions.vtt" in page && "1.5\" selected" in page)
                        assertFalse("Mihura subtitles" in page)
                        val body = stream.resource(CAPTION_FILE)!!.open(0).bufferedReader().use { it.readText() }
                        assertTrue("$ext cue text", "¡Qué tal!" in body && "Segunda línea" in body)
                    }
                } finally {
                    resolver.delete(uri, null, null)
                }
            }
        }
    }

    @Test fun rotatedMovieAndSegmentsDecodeWithAudio() = runBlocking {
        sample("mp4", "tracks") { video ->
            prepare(video.copy(durationMs = 61_000), Destination.CAST, PlaybackOptions(rotation = 270)) { stream ->
                val ts = stream.resource("0.ts")!!.open(0).use { it.readBytes() }
                assertDecodes(ts, "ts")
            }
            val captions = prepareCaptions(context, video, video.subtitles.first())
            prepare(video, Destination.CAST, PlaybackOptions(rotation = 90, captions = captions)) { stream ->
                assertEquals("movie.mp4", stream.path)
                assertNotNull(stream.resource(CAPTION_FILE))
                assertNull(stream.resource("0.ts"))
                assertDecodes(stream.resource(stream.path)!!.open(0).use { it.readBytes() }, "mp4")
            }
            for (angle in listOf(90, 180, 270)) {
                prepare(video, Destination.BROWSER, PlaybackOptions(rotation = angle)) { stream ->
                    val file = File.createTempFile("rotated-", ".mp4", context.cacheDir)
                    val frames = android.media.MediaMetadataRetriever()
                    try {
                        val bytes = stream.resource(stream.path)!!.open(0).use { it.readBytes() }
                        assertDecodes(bytes, "mp4")
                        file.writeBytes(bytes)
                        frames.setDataSource(file.path)
                        val bitmap = checkNotNull(frames.getFrameAtTime(0))
                        assertEquals(video.encodingSize(angle), bitmap.width to bitmap.height)
                        // The fixture has a navy strip at its top edge. Verify actual pixels, not only metadata.
                        val x = when (angle) { 90 -> bitmap.width - 4; 270 -> 3; else -> bitmap.width / 2 }
                        val y = if (angle == 180) bitmap.height - 4 else bitmap.height / 2
                        val color = bitmap.getPixel(x, y)
                        assertTrue(android.graphics.Color.red(color) < 60 && android.graphics.Color.green(color) < 60)
                        bitmap.recycle()
                    } finally {
                        frames.release()
                        file.delete()
                    }
                }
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
