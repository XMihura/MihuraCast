package dev.luma.cast

import android.app.Application
import android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
import android.content.pm.PackageManager
import android.media.session.PlaybackState
import android.os.Looper
import com.google.android.gms.cast.TextTrackStyle
import dev.luma.cast.media.*
import dev.luma.cast.playback.*
import java.io.File
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager

/** Opt in with -PplatformTests. These tests need neither a Cast device nor a Google account. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 30, 33, 35], application = Application::class)
class PlatformTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val playing = PlayerState(phase = Phase.PLAYING, destination = Destination.CAST)

    @Test fun lockScreenControlsFollowTheActualCastState() {
        val active = playing.copy(link = Link.CONNECTED, duration = 180_000L,
            position = 65_000L, options = PlaybackOptions(speed = 1.5))
        val playback = app.transportState(active)
        assertEquals(PlaybackState.STATE_PLAYING, playback.state)
        assertEquals(65_000L, playback.position)
        assertEquals(1.5f, playback.playbackSpeed, 0f)
        assertTrue(playback.actions and PlaybackState.ACTION_PAUSE != 0L)
        assertTrue(playback.actions and PlaybackState.ACTION_SEEK_TO != 0L)
        assertEquals(listOf("BACK", "FORWARD", "STOP"), playback.customActions.map { it.action })
        val paused = app.transportState(active.copy(phase = Phase.PAUSED))
        assertEquals(PlaybackState.STATE_PAUSED, paused.state)
        assertEquals(0f, paused.playbackSpeed, 0f)
        assertTrue(paused.actions and PlaybackState.ACTION_PLAY != 0L)
        val lost = app.transportState(active.copy(recovering = true))
        assertEquals(PlaybackState.ACTION_STOP, lost.actions)
        assertEquals(listOf("STOP"), lost.customActions.map { it.action })
    }

    @Test fun cpuLeaseSurvivesLongPlaybackAndReleasesAfterAPause() {
        // On older APIs AndroidX uses an app signature permission, which Robolectric does not auto-grant.
        val permission = app.packageName + ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        val manifest = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        assertTrue(manifest.requestedPermissions?.contains(permission) == true)
        shadowOf(app).grantPermissions(permission)
        val power = StreamPower(app)
        val main = shadowOf(Looper.getMainLooper())
        val states = MutableStateFlow(playing)
        power.start(states)
        val wake = checkNotNull(ShadowPowerManager.getLatestWakeLock())
        try {
            main.idleFor(Duration.ofMinutes(11))
            assertTrue(wake.isHeld)
            states.value = playing.copy(phase = Phase.PAUSED)
            main.idleFor(Duration.ofSeconds(50))
            assertTrue(wake.isHeld)
            main.idleFor(Duration.ofSeconds(11))
            assertFalse(wake.isHeld)
            states.value = playing
            main.idleFor(Duration.ofSeconds(1))
            assertTrue(wake.isHeld)
        } finally {
            power.close()
        }
        assertFalse(wake.isHeld)
    }

    @Test fun screenHintsAreOptionalForStreaming() {
        val power = StreamPower(app)
        power.start(MutableStateFlow(playing))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val wake = checkNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue(wake.isHeld)
        power.close()
        assertFalse(wake.isHeld)
    }

    @Test fun subtitleStyleSurvivesReopeningAndClearsThePreviousCastBackground() {
        val settings = SubtitlePreferences(app)
        assertEquals(SubtitleStyle(), settings.read())
        val boxed = SubtitleStyle(SubtitlePreset.HIGH_CONTRAST, SubtitleSize.SMALL).castStyle()
        assertEquals(android.graphics.Color.BLACK, boxed.backgroundColor)
        assertEquals(TextTrackStyle.EDGE_TYPE_NONE, boxed.edgeType)
        assertEquals(.8f, boxed.fontScale, 0f)

        val gold = SubtitleStyle(SubtitlePreset.TARANTINO, SubtitleSize.LARGE)
        settings.save(gold)
        val restored = SubtitlePreferences(app).read()
        assertEquals(gold, restored)
        val cast = restored.castStyle()
        assertEquals(0xFFFFBF24.toInt(), cast.foregroundColor)
        assertEquals(TextTrackStyle.FONT_STYLE_BOLD, cast.fontStyle)
        assertEquals(TextTrackStyle.EDGE_TYPE_DROP_SHADOW, cast.edgeType)
        assertEquals(android.graphics.Color.BLACK, cast.edgeColor)
        assertEquals(0, android.graphics.Color.alpha(cast.backgroundColor))
        assertNotEquals(TextTrackStyle.COLOR_UNSPECIFIED, cast.backgroundColor)
        assertEquals(1.25f, cast.fontScale, 0f)
        assertEquals(TextTrackStyle.EDGE_TYPE_OUTLINE, SubtitleStyle().castStyle().edgeType)
    }

    @Test fun castRefreshReusesTheTrackAndPlayheadWithANewStyle() {
        val video = Video("content://test/1", "film.mkv", 1234567L, 7_800_000L, 1920, 800,
            "matroska", "h264", "aac", "yuv420p", 24.0)
        val base = "http://192.0.2.1:8080/session"
        val track = Captions(SubtitleTrack(2, "es", "", "subrip"), "WEBVTT\n\n".toByteArray())
        val options = PlaybackOptions(captions = track, speed = 1.25)
        val next = options.copy(subtitleStyle = SubtitleStyle(SubtitlePreset.TARANTINO, SubtitleSize.LARGE))
        for (path in listOf("movie.mp4", "movie.mpd")) {
            val media = MediaStream(path, if (path.endsWith("mpd")) "application/dash+xml" else "video/mp4") {
                error("Style changes must not read any media")
            }.apply { captions = track }
            val initial = castLoadRequest(video, media, base, options, ResumePoint(), 1)
            assertEquals(true, initial.autoplay)
            for (paused in listOf(true, false)) {
                val request = castLoadRequest(video, media, base, next, ResumePoint(4_773_000L, paused), 2)
                assertEquals(!paused, request.autoplay)
                assertEquals(4_773_000L, request.currentTime)
                assertEquals(1.25, request.playbackRate, 0.0)
                assertArrayEquals(longArrayOf(CastGateway.TEXT_TRACK), request.activeTrackIds)
                val info = checkNotNull(request.mediaInfo)
                assertEquals("$base/$path?v=2", info.contentId)
                assertNotEquals(initial.mediaInfo!!.contentId, info.contentId)
                val text = info.mediaTracks!!.single()
                assertEquals("$base/$CAPTION_FILE?v=2", text.contentId)
                assertEquals("es", text.language)
                assertEquals(CastGateway.TEXT_TRACK, text.id)
                assertEquals(next.subtitleStyle.castStyle(), info.textTrackStyle)
                assertSame(track, media.captions)
            }
        }
    }

    @Test fun browserOffersControlsAndDirectVideoWithoutPrivateMetadata() = runBlocking {
        val movie = Video("content://test/1", "private-name.mp4", 1234567L, 33000, 720, 480,
            "mov,mp4", "h264", "aac", "yuv420p", 24.0)
        val track = SubtitleTrack(0, "es", "private-track", "subrip")
        val options = PlaybackOptions(captions = Captions(track, "WEBVTT\n".toByteArray()), speed = 1.5,
            subtitleStyle = SubtitleStyle(SubtitlePreset.TARANTINO, SubtitleSize.LARGE))
        val stream = MediaStream.prepare(app, movie, Mode.MP4, Destination.BROWSER, app.cacheDir, this, options) {}
        val page = checkNotNull(stream.resource("")).open(0).bufferedReader().use { it.readText() }
        assertFalse("private-name" in page || "private-track" in page)
        assertTrue("./movie.mp4" in page && "./captions.vtt" in page && "1.5\" selected" in page)
        assertTrue("video::cue{color:#FFBF24;background-color:transparent" in page)
        assertTrue("font-size:125%;font-weight:bold;text-shadow:" in page)
        assertEquals("WEBVTT\n", stream.resource(CAPTION_FILE)!!.open(0).bufferedReader().use { it.readText() })
        assertTrue("keydown" in page && "playsinline" in page)
        assertEquals(movie.size, stream.resource("movie.mp4")!!.length)
    }

    @Test fun journalIsBoundedPrivateAndDisabledForNonDebugApps() {
        val flags = app.applicationInfo.flags
        val file = File(app.noBackupFilesDir, "cast-events.log")
        try {
            app.applicationInfo.flags = flags and FLAG_DEBUGGABLE.inv()
            runBlocking { CastDiagnostics(app, this).record(CastEvent.SCREEN, playing, 0) }
            assertFalse(file.exists())
            app.applicationInfo.flags = flags or FLAG_DEBUGGABLE
            runBlocking {
                val log = CastDiagnostics(app, this)
                val state = playing.copy(tv = "private TV name", browserUrl = "http://192.0.2.1/private")
                repeat(27) { log.record(CastEvent.SUSPENDED, state, it.toLong(), code = 7) }
            }
            val entries = file.readLines()
            assertEquals(24, entries.size)
            assertTrue("positionMs=26 " in entries.last())
            assertTrue(entries.none { "private" in it || "192.0" in it })
        } finally {
            app.applicationInfo.flags = flags
        }
    }
}
