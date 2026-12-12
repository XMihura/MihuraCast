package dev.luma.cast

import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import dev.luma.cast.media.Destination
import dev.luma.cast.media.Profile
import dev.luma.cast.media.Mode
import dev.luma.cast.media.playbackMode
import dev.luma.cast.playback.Controller
import dev.luma.cast.playback.Link
import dev.luma.cast.playback.MihuraCastApp
import dev.luma.cast.playback.Phase
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** Opt-in benchmark. Measure the receiver's clock, never the sender's extrapolated position. */
internal suspend fun measureDirectPlayback(app: MihuraCastApp, controller: Controller) = coroutineScope {
    val states = controller.states
    val video = checkNotNull(states.value.video) { "Test video was cleared" }
    check(video.playbackMode(Destination.CAST, Profile.STANDARD) == Mode.MP4) { "Use a direct-play MP4" }
    val framework = CompletableDeferred<CastContext>()
    CastContext.getSharedInstance(app, Dispatchers.IO.asExecutor())
        .addOnSuccessListener { framework.complete(it) }
        .addOnFailureListener { framework.completeExceptionally(it) }
    val session = checkNotNull(withTimeout(5_000) { framework.await().sessionManager.currentCastSession })
    val remote = checkNotNull(session.remoteMediaClient)
    check(states.value.video == video && !states.value.active) { "Playback changed before measurement" }
    val started = SystemClock.elapsedRealtime()
    val sent = TrafficStats.getUidTxBytes(Process.myUid())
    val cpu = Process.getElapsedCpuTime()
    fun elapsed() = SystemClock.elapsedRealtime() - started
    fun log(message: String) = Log.i("CastBitrate", "elapsed=${elapsed()} $message")
    log("direct kbps=${video.size * 8 / video.durationMs} size=${video.size} duration=${video.durationMs} " +
        "source=${video.width}x${video.height} fps=${video.frameRate}")
    controller.start(Destination.CAST, profile = Profile.STANDARD)
    withTimeout(45_000) {
        states.first {
            check(it.active && it.problem == null && it.mode == Mode.MP4) { "Direct playback failed: ${it.problem}" }
            it.phase == Phase.PLAYING
        }
    }
    val url = checkNotNull(remote.mediaInfo?.contentId)
    var firstMs = -1L
    var buffers = 0
    var waiting = false
    val monitor = launch(start = CoroutineStart.UNDISPATCHED) {
        states.collect { state ->
            if (state.active) {
                check(state.link == Link.CONNECTED && !state.recovering) { "Route changed during measurement" }
                val buffering = state.phase == Phase.BUFFERING
                // Some receivers briefly report PLAYING at position zero while still preloading.
                if (firstMs >= 0 && buffering && !waiting) buffers++
                if (buffering != waiting) log("phase=${state.phase} buffers=$buffers")
                waiting = buffering
            }
        }
    }
    var firstPos = 0L
    var lastPos = 0L
    var drift = 0L
    var worst = 0L
    var samples = 0
    var finishedAt: Long? = null
    // A final status request can lose the race with the receiver's end-of-media callback.
    val completion = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val status = remote.mediaStatus ?: return
            if (status.mediaInfo?.contentId == url && status.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                status.idleReason == MediaStatus.IDLE_REASON_FINISHED && finishedAt == null
            ) finishedAt = elapsed()
        }
    }
    remote.registerCallback(completion)
    try {
        withTimeout(video.durationMs + 18_000) {
            while (states.value.active) {
                val reply = CompletableDeferred<Boolean>()
                val requested = elapsed()
                remote.requestStatus().setResultCallback { reply.complete(it.status.isSuccess) }
                val ok = withTimeout(5_000) { reply.await() }
                val roundTrip = elapsed() - requested
                if (!states.value.active) break
                check(ok && session.isConnected && remote.mediaInfo?.contentId == url) { "Lost the test stream" }
                val status = checkNotNull(remote.mediaStatus)
                val pos = status.streamPosition
                if (firstMs < 0 && pos > 0 && !waiting) {
                    firstMs = elapsed()
                    firstPos = pos
                    log("started tv=${status.videoInfo?.width}x${status.videoInfo?.height} firstPos=$pos")
                }
                if (firstMs >= 0 && pos > 0) {
                    drift = elapsed() - firstMs - (pos - firstPos)
                    worst = maxOf(worst, drift)
                    samples++
                    lastPos = pos
                }
                log("sample tvMs=$pos driftMs=$drift tx=${TrafficStats.getUidTxBytes(Process.myUid()) - sent} " +
                    "replyMs=$roundTrip")
                if (pos >= video.durationMs - 1_000) break
                delay(1_000)
            }
        }
    } finally {
        remote.unregisterCallback(completion)
        monitor.cancel()
        finishedAt?.takeIf { firstMs >= 0 }?.let { end ->
            drift = end - firstMs - (video.durationMs - firstPos)
            worst = maxOf(worst, drift)
            log("finished driftMs=$drift")
        }
        log("summary lastMs=$lastPos samples=$samples buffers=$buffers driftMs=$drift worstMs=$worst " +
            "tx=${TrafficStats.getUidTxBytes(Process.myUid()) - sent} cpuMs=${Process.getElapsedCpuTime() - cpu}")
    }
    check(states.value.problem == null && samples >= 5 &&
        (lastPos >= video.durationMs - 2_000 || finishedAt != null)
    ) { "Receiver stopped early or missed final status at $lastPos of ${video.durationMs} ms" }
    check(buffers == 0 && worst < 1_000) { "Rebuffered or lost at least one second of playback" }
}
