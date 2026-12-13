package dev.luma.cast

import android.content.ContentValues
import android.app.Notification
import android.app.NotificationManager
import android.media.session.MediaController
import android.media.session.MediaSession
import androidx.core.os.BundleCompat
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import dev.luma.cast.media.Destination
import dev.luma.cast.media.Profile
import dev.luma.cast.media.Mode
import dev.luma.cast.media.VideoReader
import dev.luma.cast.media.playbackMode
import dev.luma.cast.media.prepareSmoothVideo
import dev.luma.cast.playback.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt in with an exact Cast route name and a synthetic clip in the debug app's external cache. */
class CastPlaybackTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as MihuraCastApp
    private val args = InstrumentationRegistry.getArguments()
    private val screenOffSeconds by lazy {
        (args.getString("screenOffSeconds") ?: "45").toInt().also { require(it in 10..3600) }
    }

    @Test fun playOnReceiver() {
        val receiver = args.getString("castReceiver").orEmpty()
        val verifyOnly = args.getString("verifySmooth") == "true"
        val bitrateTest = args.getString("bitrateTest") == "true"
        require(!bitrateTest || !verifyOnly) { "Choose either direct playback or encoder verification" }
        assumeTrue((verifyOnly || receiver.isNotBlank()) && Build.VERSION.SDK_INT >= 29)
        val sample = args.getString("castSample").orEmpty()
        require(sample.matches(Regex("[A-Za-z0-9_-]+[.](mp4|mkv|avi)")))
        val source = File(checkNotNull(app.externalCacheDir), "cast-check/$sample")
        check(source.isFile && source.length() > 0)
        val manager = app.getSystemService(ConnectivityManager::class.java)
        val caps = manager.getNetworkCapabilities(manager.activeNetwork)
        Log.i(TAG, "Wi-Fi=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)} " +
            "VPN=${caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN)}")
        val uri = checkNotNull(app.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, sample)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }))
        try {
            app.contentResolver.openOutputStream(uri)!!.use { out -> source.inputStream().use { it.copyTo(out) } }
            if (verifyOnly) {
                runBlocking { verifySmooth(uri) }
                return
            }
            ActivityScenario.launch(MainActivity::class.java).use {
                runBlocking(Dispatchers.Main) {
                    val controller = app.controller
                    check(!controller.states.value.active)
                    controller.select(uri)
                    val clip = controller.await { it.video?.uri == uri.toString() && it.phase == Phase.IDLE }
                    val verifyTracks = args.getString("verifyTracks") == "true"
                    val minimum = if (bitrateTest || verifyTracks) 20_000 else 45_000
                    check(clip.duration >= minimum) { "Use a test clip at least ${minimum / 1000} seconds long" }
                    if (args.getString("screenOff") == "true") {
                        val required = screenOffSeconds + 45
                        check(clip.duration >= required * 1_000L) { "Use a clip of at least $required seconds" }
                    }
                    connect(controller, receiver)
                    check(controller.states.value.video == clip.video) { "Test video changed while connecting" }
                    val monitor = launch {
                        controller.states.map { Triple(it.phase, it.link, it.position / 1_000) }
                            .distinctUntilChanged().collect { (phase, link, position) ->
                                Log.i(TAG, "$link $phase position=${position}s")
                            }
                    }
                    try {
                        if (verifyTracks) {
                            verifyLiveTracks(controller)
                        } else if (args.getString("verifyOptions") == "true") {
                            verifyOptions(controller)
                        } else if (bitrateTest) {
                            measureDirectPlayback(app, controller)
                        } else {
                            exercise(controller)
                        }
                    } finally {
                        monitor.cancel()
                        controller.stop()
                    }
                }
            }
        } finally {
            app.contentResolver.delete(uri, null, null)
        }
    }

    private suspend fun verifySmooth(uri: android.net.Uri) {
        val video = VideoReader(app).inspect(uri)
        check(video.playbackMode(Destination.CAST) == Mode.SMOOTH) { "Expected high-bitrate 50/60 fps MP4" }
        val out = File.createTempFile("smooth-check", ".mp4", app.cacheDir)
        val started = SystemClock.elapsedRealtime()
        try {
            val degrees = args.getString("rotation")?.toInt() ?: 0
            require(degrees in listOf(0, 90, 180, 270))
            prepareSmoothVideo(app, video, out, degrees) {}
            val encoded = SystemClock.elapsedRealtime() - started
            val input = MediaExtractor()
            val output = MediaExtractor()
            try {
                input.setDataSource(app, uri, null)
                output.setDataSource(out.path)
                fun track(extractor: MediaExtractor, type: String) = (0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith(type) == true
                }
                fun timestamps(extractor: MediaExtractor): List<Long> {
                    extractor.selectTrack(track(extractor, "video/"))
                    return buildList {
                        while (extractor.sampleTime >= 0) {
                            add(extractor.sampleTime)
                            if (!extractor.advance()) break
                        }
                    }.sorted()
                }
                val original = timestamps(input)
                val frames = timestamps(output)
                val format = output.getTrackFormat(track(output, "video/"))
                val width = format.getInteger(MediaFormat.KEY_WIDTH)
                val height = format.getInteger(MediaFormat.KEY_HEIGHT)
                val maxGap = frames.zipWithNext { a, b -> b - a }.max()
                val audio = output.getTrackFormat(track(output, "audio/"))
                val skew = kotlin.math.abs(audio.getLong(MediaFormat.KEY_DURATION) - format.getLong(MediaFormat.KEY_DURATION))
                fun rotation(setSource: MediaMetadataRetriever.() -> Unit): String? {
                    val retriever = MediaMetadataRetriever()
                    return try {
                        retriever.setSource()
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    } finally { retriever.release() }
                }
                val before = rotation { setDataSource(app, uri) }
                val after = rotation { setDataSource(out.path) }
                Log.i(TAG, "smooth frames=${original.size}->${frames.size} output=${width}x$height " +
                    "rotation=$before->$after maxGapUs=$maxGap durationDiffUs=$skew bytes=${out.length()} " +
                    "encodeMs=$encoded sourceMs=${video.durationMs}")
                check(format.getString(MediaFormat.KEY_MIME) == "video/avc")
                check(frames.size == original.size && frames.zip(original).all { (a, b) ->
                    kotlin.math.abs((a - frames.first()) - (b - original.first())) < 1_000
                })
                if (degrees == 0) check(before == after)
                val inputPortrait = (video.width < video.height) xor video.swapsAxes
                val outputPortrait = (width < height) xor ((after?.toIntOrNull() ?: 0) % 180 != 0)
                if (video.width != video.height) check(outputPortrait == (inputPortrait xor (degrees % 180 != 0)))
                check(maxOf(width, height) <= 1280 && minOf(width, height) <= 720)
                check(skew < 100_000 && out.length() < video.size)
            } finally {
                input.release()
                output.release()
            }
        } finally {
            out.delete()
        }
    }

    private suspend fun connect(controller: Controller, receiver: String) {
        val state = controller.await { it.link == Link.READY || it.link == Link.CONNECTED }
        if (state.link == Link.CONNECTED) {
            check(state.tv == receiver)
            return
        }
        val router = MediaRouter.getInstance(app)
        val selector = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(
            CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()
        val callback = object : MediaRouter.Callback() {}
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        try {
            withTimeout(20_000) {
                while (router.routes.none { it.name == receiver && it.matchesSelector(selector) }) delay(200)
                router.routes.single { it.name == receiver && it.matchesSelector(selector) }.select()
                controller.await { it.link == Link.CONNECTED && it.tv == receiver }
            }
        } finally {
            router.removeCallback(callback)
        }
    }

    private suspend fun Controller.await(
        timeoutMs: Long = 50_000,
        ready: (PlayerState) -> Boolean,
    ): PlayerState = withTimeout(timeoutMs) {
        states.first {
            check(it.problem == null) { "Playback error ${it.problem} in ${it.phase}" }
            check(it.link != Link.UNAVAILABLE) { "Google Cast unavailable" }
            ready(it)
        }
    }

    private suspend fun verifyLiveTracks(controller: Controller) = with(controller) {
        val clip = checkNotNull(states.value.video)
        require(clip.audioTracks.size >= 2 && clip.subtitles.isNotEmpty())
        start(Destination.CAST, profile = Profile.STANDARD)
        await { it.phase == Phase.PLAYING && it.position >= 1_000 }
        val notifications = app.getSystemService(NotificationManager::class.java)
        val session = withTimeout(10_000) {
            var token: MediaSession.Token? = null
            while (token == null) {
                delay(200)
                token = notifications.activeNotifications.firstNotNullOfOrNull {
                    BundleCompat.getParcelable(it.notification.extras, Notification.EXTRA_MEDIA_SESSION,
                        MediaSession.Token::class.java)
                }
            }
            token
        }
        val remote = MediaController(app, session).transportControls
        remote.pause()
        await { it.phase == Phase.PAUSED }
        remote.seekTo(12_000L)
        await { it.phase == Phase.PAUSED && it.position in 11_000..13_000 }
        chooseAudio(clip.audioTracks[1])
        await { !it.switchingAudio && it.video?.selectedAudio == clip.audioTracks[1] && it.phase == Phase.PAUSED }
        chooseCaptions(clip.subtitles.first())
        await { !it.loadingCaptions && it.options.captions != null && it.phase == Phase.PAUSED }
        check(states.value.position in 11_000..13_000)
        remote.rewind()
        await { it.phase == Phase.PAUSED && it.position in 1_000..3_000 }
        remote.play()
        await { it.phase == Phase.PLAYING && it.position > 4_000 }
        remote.fastForward()
        await { it.phase == Phase.PLAYING && it.position >= 14_000 }
        remote.stop()
        await { !it.active }
    }

    private suspend fun verifyOptions(controller: Controller) = with(controller) {
        val clip = checkNotNull(states.value.video)
        val degrees = args.getString("rotation")?.toInt() ?: 0
        val continuous = args.getString("continuous") == "true"
        chooseCaptions(clip.subtitles.first { it.language == "es" })
        await { !it.loadingCaptions && it.options.captions != null }
        setRotation(degrees)
        setSpeed(if (continuous) 1.0 else 1.25)
        start(Destination.CAST, profile = Profile.STANDARD)
        await { it.position >= 1_000 && it.phase == Phase.PLAYING }
        val framework = CompletableDeferred<CastContext>()
        CastContext.getSharedInstance(app, Dispatchers.IO.asExecutor())
            .addOnSuccessListener { framework.complete(it) }
            .addOnFailureListener { framework.completeExceptionally(it) }
        val remote = checkNotNull(withTimeout(5_000) { framework.await().sessionManager.currentCastSession?.remoteMediaClient })
        val id = checkNotNull(remote.mediaInfo?.contentId)
        suspend fun verify(speed: Double, captions: Boolean): Long = withTimeout(10_000) {
            var pos: Long
            do {
                delay(400)
                val response = CompletableDeferred<Boolean>()
                remote.requestStatus().setResultCallback { response.complete(it.status.isSuccess) }
                check(response.await() && remote.mediaInfo?.contentId == id && states.value.problem == null)
                val status = checkNotNull(remote.mediaStatus)
                pos = status.streamPosition
                val active = status.activeTrackIds?.contains(CastGateway.TEXT_TRACK) == true
                val size = status.videoInfo
                Log.i(TAG, "options tvMs=$pos rate=${status.playbackRate} cc=$active tv=${size?.width}x${size?.height}")
                val turned = degrees % 180 != 0
                val correctSize = size?.width == (if (turned) clip.height else clip.width) &&
                    size.height == (if (turned) clip.width else clip.height)
            } while (status.playbackRate != speed || active != captions || !correctSize ||
                status.playerState != MediaStatus.PLAYER_STATE_PLAYING)
            pos
        }
        if (continuous) {
            verify(1.0, true)
            Log.i(TAG, "Visual subtitle check started")
            await(60_000) { it.position >= 39_000 && it.phase == Phase.PLAYING }
            check(verify(1.0, true) >= 38_000)
            return@with
        }
        val origin = verify(1.25, true)
        delay(3_000)
        check(verify(1.25, true) - origin >= 3_600)
        toggleCaptions()
        verify(1.25, false)
        setSpeed(0.75)
        verify(0.75, false)
        toggleCaptions()
        verify(0.75, true)
        seek(24_000)
        await { it.position in 23_000..28_000 && it.phase == Phase.PLAYING }
        check(verify(0.75, true) in 23_000..30_000)
        setSpeed(1.0)
        verify(1.0, true)
        delay(2_000)
        Log.i(TAG, "options confirmed by TV after seek")
    }

    private suspend fun exercise(controller: Controller) = with(controller) {
        val startedAt = SystemClock.elapsedRealtime()
        val cpu = Process.getElapsedCpuTime()
        val sent = TrafficStats.getUidTxBytes(Process.myUid())
        fun mark(action: String) {
            val s = states.value
            Log.i(TAG, "$action mode=${s.mode} elapsed=${SystemClock.elapsedRealtime() - startedAt}ms " +
                "position=${s.position}/${s.duration} cpu=${Process.getElapsedCpuTime() - cpu}ms " +
                "tx=${TrafficStats.getUidTxBytes(Process.myUid()) - sent}")
        }
        start(Destination.CAST)
        await { it.phase == Phase.PLAYING }
        mark("playing")
        if (args.getString("screenOff") == "true" || args.getString("reconnect") == "true") {
            verifyConnection(this, ::mark)
            return@with
        }
        if (args.getString("continuous") == "true") {
            await(timeoutMs = 60_000) {
                check(it.phase == Phase.PLAYING && it.link == Link.CONNECTED) {
                    "Playback interrupted at ${it.position}ms: ${it.phase}, ${it.link}"
                }
                it.position >= 40_000
            }
            mark("continuous")
            return@with
        }
        await { it.position >= 5_000 }
        toggle()
        await { it.phase == Phase.PAUSED }
        mark("paused")
        delay(1_000)
        toggle()
        await { it.phase == Phase.PLAYING }
        mark("resumed")
        val target = states.value.duration - 15_000
        seek(target)
        await { it.phase == Phase.PLAYING && it.position in target - 2_000..target + 4_000 }
        mark("forward")
        await { it.position >= target + 3_000 }
        seek(12_000)
        await { it.phase == Phase.PLAYING && it.position in 10_000..16_000 }
        mark("back")
        await { it.phase == Phase.PLAYING && it.position >= 24_000 }
        mark("done")
    }

    private suspend fun verifyConnection(controller: Controller, mark: (String) -> Unit) {
        val power = app.getSystemService(PowerManager::class.java)
        val context = CompletableDeferred<CastContext>()
        CastContext.getSharedInstance(app, Dispatchers.IO.asExecutor())
            .addOnSuccessListener { context.complete(it) }
            .addOnFailureListener { context.completeExceptionally(it) }
        val manager = withTimeout(5_000) { context.await().sessionManager }
        val content = checkNotNull(manager.currentCastSession?.remoteMediaClient?.mediaInfo?.contentId)
        val original = checkNotNull(manager.currentCastSession?.castDevice)
        val reconnect = args.getString("reconnect") == "true"
        // Sender progress is estimated. Ask the TV for actual playback timestamps.
        suspend fun tvPosition(): Long = withTimeout(8_000) {
            val session = checkNotNull(manager.currentCastSession)
            val remote = checkNotNull(session.remoteMediaClient)
            val reply = CompletableDeferred<Boolean>()
            remote.requestStatus().setResultCallback { reply.complete(it.status.isSuccess) }
            check(reply.await() && session.isConnected && original.isSameDevice(checkNotNull(session.castDevice)))
            val info = checkNotNull(remote.mediaInfo)
            check(info.metadata?.getString(MediaMetadata.KEY_TITLE) == controller.states.value.video?.title)
            val changedAddress = android.net.Uri.parse(info.contentId).host != android.net.Uri.parse(content).host
            check(info.contentId == content || changedAddress)
            val status = checkNotNull(remote.mediaStatus)
            check(status.playerState == MediaStatus.PLAYER_STATE_PLAYING)
            status.streamPosition
        }
        if (reconnect) {
            controller.await { it.position >= 8_000 }
            val before = tvPosition()
            mark("ready-to-reconnect")
            controller.await(20_000) { it.recovering || it.link == Link.RECONNECTING }
            mark("interrupted")
            controller.await(110_000) {
                check(it.active) { "Cast session ended during Wi-Fi interruption" }
                !it.recovering && it.link == Link.CONNECTED && it.phase == Phase.PLAYING && it.position > before
            }
            val resumed = tvPosition()
            check(resumed > before)
            mark("reconnected-tv-${before}-to-${resumed}ms")
            val target = controller.states.value.duration - 12_000
            controller.seek(target)
            controller.await(15_000) { it.phase == Phase.PLAYING && it.position in target + 2_000..target + 7_000 }
            val afterSeek = tvPosition()
            check(afterSeek in target..target + 9_000)
            mark("reconnected-seek-tv-${afterSeek}ms")
            return
        }
        controller.await { it.position >= 3_000 }
        check(power.isInteractive)
        mark("ready-to-lock")
        withTimeout(25_000) { while (power.isInteractive) delay(200) }
        val start = tvPosition()
        mark("screen-off target=${screenOffSeconds}s")
        val startTime = SystemClock.elapsedRealtime()
        var reconnecting = false
        var nextMinute = 60
        while (SystemClock.elapsedRealtime() - startTime < screenOffSeconds * 1_000L) {
            delay(1_000)
            check(!power.isInteractive) { "Screen woke up during the test" }
            val s = controller.states.value
            check(s.active && s.problem == null) {
                "Screen-off interruption at ${s.position}ms: ${s.link}, ${s.phase}, ${s.problem}"
            }
            val interrupted = s.link != Link.CONNECTED || s.phase != Phase.PLAYING || s.recovering
            if (interrupted != reconnecting) mark(if (interrupted) "screen-off-waiting" else "screen-off-resumed")
            reconnecting = interrupted
            if (SystemClock.elapsedRealtime() - startTime >= nextMinute * 1_000L) {
                mark("screen-off-${nextMinute}s")
                nextMinute += 60
            }
        }
        val end = tvPosition()
        check(end - start >= screenOffSeconds * 1_000L - 3_000) {
            "TV only advanced ${end - start}ms in $screenOffSeconds seconds"
        }
        mark("screen-off-tv-${start}-to-${end}ms")
        controller.seek(12_000)
        controller.await(15_000) { it.phase == Phase.PLAYING && it.position in 14_000..19_000 }
        val afterSeek = tvPosition()
        check(!power.isInteractive && afterSeek in 12_000..21_000)
        mark("screen-off-seek-tv-${afterSeek}ms")
    }

    private companion object { const val TAG = "CastPlaybackTest" }
}
