package dev.luma.cast

import android.app.Application
import android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
import android.content.pm.PackageManager
import android.os.Looper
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

    @Test fun browserOffersControlsAndDirectVideoWithoutPrivateMetadata() = runBlocking {
        val movie = Video("content://test/1", "private-name.mp4", 1234567L, 33000, 720, 480,
            "mov,mp4", "h264", "aac", "yuv420p", 24.0)
        val track = SubtitleTrack(0, "es", "private-track", "subrip")
        val options = PlaybackOptions(captions = Captions(track, "WEBVTT\n".toByteArray()), speed = 1.5)
        val stream = MediaStream.prepare(app, movie, Mode.MP4, Destination.BROWSER, app.cacheDir, this, options) {}
        val page = checkNotNull(stream.resource("")).open(0).bufferedReader().use { it.readText() }
        assertFalse("private-name" in page || "private-track" in page)
        assertTrue("./movie.mp4" in page && "./captions.vtt" in page && "1.5\" selected" in page)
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
