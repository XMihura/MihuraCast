package dev.luma.cast.playback

import android.content.Context
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.*
import com.google.android.gms.cast.framework.*
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import dev.luma.cast.media.MediaStream
import dev.luma.cast.media.CAPTION_FILE
import dev.luma.cast.media.PlaybackOptions
import dev.luma.cast.media.Receiver
import dev.luma.cast.media.receiverType
import dev.luma.cast.media.Video
import java.net.Inet4Address
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

class MihuraCastOptions : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)
        .setEnableReconnectionService(true)
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

enum class Link { INITIALIZING, UNAVAILABLE, READY, CONNECTING, CONNECTED, RECONNECTING }

interface CastEvents {
    val recovering: Boolean
    fun diagnostic(event: CastEvent, code: Int? = null)
    fun connection(link: Link, name: String? = null, failed: Boolean = false, receiver: Receiver = Receiver.OTHER)
    fun playback(phase: Phase, positionMs: Long)
    fun position(ms: Long, durationMs: Long)
    fun ended(error: Boolean)
}

/** All Cast SDK calls and events are confined to the main thread. */
class CastGateway(private val events: CastEvents) : SessionManagerListener<CastSession> {
    var receiverAddress: Inet4Address? = null
        private set
    private var client: RemoteMediaClient? = null
    private var framework: CastContext? = null
    private var device: CastDevice? = null
    private var lostRoute = false
    private var owner: CastDevice? = null
    private var rejoinAttempts = 0
    private var generation = 0L
    private var currentUrl: String? = null
    private var playingOurVideo = false

    fun initialize(context: Context) {
        try {
            CastContext.getSharedInstance(context, Dispatchers.IO.asExecutor())
                .addOnSuccessListener { cast ->
                    framework = cast
                    val manager = cast.sessionManager
                    manager.addSessionManagerListener(this, CastSession::class.java)
                    val session = manager.currentCastSession
                    if (session?.isConnected == true) connected(session)
                    else events.connection(Link.READY)
                }
                .addOnFailureListener { events.connection(Link.UNAVAILABLE) }
        } catch (_: RuntimeException) {
            events.connection(Link.UNAVAILABLE)
        }
    }

    private val progress = RemoteMediaClient.ProgressListener { position, duration ->
        if (ownsMedia()) events.position(position, duration)
    }

    private fun MediaStatus.report(): CastReport? {
        val phase = when (playerState) {
            MediaStatus.PLAYER_STATE_PLAYING -> Phase.PLAYING
            MediaStatus.PLAYER_STATE_PAUSED -> Phase.PAUSED
            MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> Phase.BUFFERING
            else -> return null
        }
        return CastReport(phase, streamPosition)
    }

    private val status = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            if (currentUrl == null) return
            val media = client?.mediaStatus
            if (media == null || !ownsMedia()) {
                // A receiver can briefly report no metadata on resume. Wait for a fresh status.
                if (playingOurVideo && !client?.mediaInfo?.contentId.isNullOrEmpty() && !ownsMedia()) {
                    Log.i(TAG, "Cast content replaced")
                    events.ended(false)
                } else if (playingOurVideo && media?.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                    media.idleReason != MediaStatus.IDLE_REASON_NONE) {
                    events.ended(media.idleReason == MediaStatus.IDLE_REASON_ERROR)
                }
                return
            }
            val report = media.report()
            if (report != null) {
                playingOurVideo = true
                events.playback(report.phase, report.positionMs)
            } else if (media.playerState == MediaStatus.PLAYER_STATE_IDLE) {
                // The previous LOAD may be cancelled while the same URL is being retried.
                if (!playingOurVideo && media.idleReason == MediaStatus.IDLE_REASON_INTERRUPTED) return
                Log.i(TAG, "Cast idle reason=${media.idleReason} positionMs=${media.streamPosition}")
                when (media.idleReason) {
                    MediaStatus.IDLE_REASON_ERROR -> events.ended(true)
                    MediaStatus.IDLE_REASON_FINISHED, MediaStatus.IDLE_REASON_CANCELED,
                    MediaStatus.IDLE_REASON_INTERRUPTED -> events.ended(false)
                }
            }
        }
    }

    private fun ownsMedia() = currentUrl != null && client?.mediaInfo?.contentId == currentUrl &&
        device?.let { owner?.isSameDevice(it) } == true

    // CONNECTED may be stale during a Wi-Fi handover. Only reload if the receiver
    // answers a fresh request and is still playing our private URL.
    internal suspend fun confirmPlayback(): CastReport? {
        val remote = client ?: return null
        if (currentUrl == null) return null
        val request = generation
        val reply = CompletableDeferred<Int>()
        try {
            remote.requestStatus().setResultCallback { reply.complete(it.status.statusCode) }
        } catch (_: IllegalStateException) {
            Log.w(TAG, "Cast status unavailable, client detached")
            return null
        }
        val result = withTimeoutOrNull(6_000) { reply.await() }
        if (request != generation || client !== remote) return null
        if (result != CastStatusCodes.SUCCESS) {
            events.diagnostic(if (result == null) CastEvent.STATUS_TIMEOUT else CastEvent.STATUS_FAILED, result)
            return null
        }
        if (!ownsMedia()) {
            if (!remote.mediaInfo?.contentId.isNullOrEmpty() && playingOurVideo) {
                Log.i(TAG, "Cast status belongs to another stream")
                events.ended(false)
            }
            return null
        }
        val report = remote.mediaStatus?.report() ?: return null
        playingOurVideo = true
        rejoinAttempts = 0
        return report
    }

    fun canResume() = ownsMedia() && when (client?.mediaStatus?.playerState) {
        MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.PLAYER_STATE_PAUSED,
        MediaStatus.PLAYER_STATE_BUFFERING -> true
        else -> false
    }

    internal fun load(video: Video, stream: MediaStream, baseUrl: String, options: PlaybackOptions, point: ResumePoint) {
        val remote = checkNotNull(client)
        val request = ++generation
        if (currentUrl == null) owner = checkNotNull(device)
        val url = "$baseUrl/${stream.path}"
        currentUrl = url
        playingOurVideo = false
        val info = MediaInfo.Builder(url)
            .setContentUrl(url)
            .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(stream.mime)
            .setMetadata(MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                putString(MediaMetadata.KEY_TITLE, video.title)
            })
        if (video.durationMs > 0) info.setStreamDuration(video.durationMs)
        val track = options.captions?.track
        if (track != null) {
            info.setMediaTracks(listOf(MediaTrack.Builder(TEXT_TRACK, MediaTrack.TYPE_TEXT)
                .setSubtype(MediaTrack.SUBTYPE_SUBTITLES)
                .setContentId("$baseUrl/$CAPTION_FILE")
                .setContentType("text/vtt")
                .setLanguage(track.language)
                .setName("CC")
                .build()))
        }
        if (stream.path.endsWith(".m3u8")) {
            info.setHlsSegmentFormat(HlsSegmentFormat.TS)
            info.setHlsVideoSegmentFormat(HlsVideoSegmentFormat.MPEG2_TS)
        }
        val load = MediaLoadRequestData.Builder().setMediaInfo(info.build())
            .setCurrentTime(point.positionMs).setAutoplay(!point.paused).setPlaybackRate(options.speed)
        if (track != null) load.setActiveTrackIds(activeTracks(options.showCaptions))
        remote.load(load.build())
            .setResultCallback { result ->
                if (generation == request && currentUrl == url && client === remote) {
                    if (result.status.isSuccess) {
                        status.onStatusUpdated()
                    } else {
                        events.diagnostic(CastEvent.LOAD_FAILED, result.status.statusCode)
                        events.ended(true)
                    }
                }
            }
    }

    fun toggle() {
        if (!ownsMedia()) return
        client?.let { if (it.isPaused) it.play() else it.pause() }
    }

    fun seek(ms: Long) {
        if (ownsMedia()) client?.seek(MediaSeekOptions.Builder().setPosition(ms).build())
    }

    private fun activeTracks(enabled: Boolean) = if (enabled) longArrayOf(TEXT_TRACK) else longArrayOf()

    fun speed(rate: Double, done: (Boolean) -> Unit) = control(done) { it.setPlaybackRate(rate) }

    fun captions(show: Boolean, done: (Boolean) -> Unit) = control(done) {
        it.setActiveMediaTracks(activeTracks(show))
    }

    private fun control(
        done: (Boolean) -> Unit,
        send: (RemoteMediaClient) -> com.google.android.gms.common.api.PendingResult<RemoteMediaClient.MediaChannelResult>
    ) {
        val remote = client
        val request = generation
        if (remote == null || !ownsMedia()) return done(false)
        try {
            send(remote).setResultCallback { result ->
                if (client === remote && generation == request && ownsMedia()) done(result.status.isSuccess)
            }
        } catch (_: IllegalStateException) {
            done(false)
        }
    }

    fun release(stop: Boolean) {
        val shouldStop = stop && ownsMedia()
        generation++
        currentUrl = null
        owner = null
        playingOurVideo = false
        rejoinAttempts = 0
        if (shouldStop) runCatching { client?.stop() }
        if (lostRoute) disconnected(false)
    }

    private fun attach(next: RemoteMediaClient?) {
        generation++
        client?.unregisterCallback(status)
        client?.removeProgressListener(progress)
        client = next
        next?.registerCallback(status)
        next?.addProgressListener(progress, 1_000)
    }

    private fun connected(session: CastSession) {
        if (owner != null && session.castDevice?.let { owner?.isSameDevice(it) } != true) {
            Log.i(TAG, "Cast receiver changed, leaving new session untouched")
            events.ended(false)
        }
        lostRoute = false
        device = session.castDevice
        receiverAddress = session.castDevice?.inetAddress as? Inet4Address
        attach(session.remoteMediaClient)
        val target = session.castDevice
        val type = receiverType(target?.modelName, target?.hasCapability(CastDevice.CAPABILITY_AUDIO_OUT) == true,
            target?.hasCapability(CastDevice.CAPABILITY_VIDEO_OUT) == true)
        events.connection(Link.CONNECTED, target?.friendlyName, receiver = type)
        // Resumed sessions may not have received their first status yet.
        if (client?.mediaStatus != null) status.onStatusUpdated()
    }

    private fun disconnected(failed: Boolean) {
        lostRoute = false
        device = null
        receiverAddress = null
        attach(null)
        events.connection(Link.READY, failed = failed)
    }

    private fun routeLost() {
        if (!playingOurVideo || owner == null || rejoinAttempts >= MAX_REJOINS) {
            disconnected(true)
            return
        }
        attach(null)
        lostRoute = true
        events.connection(Link.RECONNECTING, failed = true)
    }

    /** The TV may still be playing buffered media while the SDK has lost its route. */
    suspend fun rejoin(context: Context, title: String) {
        val target = owner ?: return
        if (!lostRoute || rejoinAttempts >= MAX_REJOINS) return
        delay(1_000L shl rejoinAttempts)
        val router = MediaRouter.getInstance(context)
        // Do not actively scan while the SDK still has a selected route.
        while (lostRoute && !router.selectedRoute.isDefault) delay(1_000)
        if (!lostRoute) return
        val selector = MediaRouteSelector.Builder().addControlCategory(CastMediaControlIntent.categoryForCast(
            CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID)).build()
        val callback = object : MediaRouter.Callback() {}
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        try {
            // The SDK can report failure just before MediaRouter falls back to the phone.
            while (lostRoute) {
                if (!router.selectedRoute.isDefault) {
                    delay(500)
                    continue
                }
                val route = router.routes.firstOrNull {
                    it.isEnabled && it.matchesSelector(selector) &&
                        CastDevice.getFromBundle(it.extras)?.isSameDevice(target) == true &&
                        advertisesTitle(it.description, title)
                }
                if (route != null) {
                    rejoinAttempts++
                    events.diagnostic(CastEvent.REJOIN, rejoinAttempts)
                    route.select()
                    return
                }
                delay(500)
            }
        } finally {
            router.removeCallback(callback)
        }
    }

    override fun onSessionStarting(session: CastSession) {
        lostRoute = false
        events.connection(Link.CONNECTING)
    }
    override fun onSessionStarted(session: CastSession, sessionId: String) = connected(session)
    override fun onSessionStartFailed(session: CastSession, error: Int) {
        Log.w(TAG, "Cast connection failed, status=$error")
        if (events.recovering && owner != null) routeLost() else disconnected(true)
    }
    override fun onSessionEnding(session: CastSession) = Unit
    override fun onSessionEnded(session: CastSession, error: Int) {
        val reason = framework?.getCastReasonCodeForCastStatusCode(error)
        Log.i(TAG, "Cast session ended, status=$error reason=$reason")
        events.diagnostic(CastEvent.SESSION_END, error)
        if (error != 0 &&
            (reason == CastReasonCodes.NETWORK_ERROR || reason == CastReasonCodes.CAST_SOCKET_ERROR ||
                (reason == CastReasonCodes.CASTING_ROUTE_CHANGED && events.recovering))
        ) {
            routeLost()
        } else {
            disconnected(error != 0)
        }
    }
    override fun onSessionResuming(session: CastSession, id: String) = events.connection(Link.RECONNECTING)
    override fun onSessionResumed(session: CastSession, suspended: Boolean) = connected(session)
    override fun onSessionResumeFailed(session: CastSession, error: Int) {
        events.diagnostic(CastEvent.RESUME_FAILED, error)
        if (playingOurVideo) routeLost() else disconnected(true)
    }
    override fun onSessionSuspended(session: CastSession, reason: Int) {
        events.diagnostic(CastEvent.SUSPENDED, reason)
        attach(null)
        lostRoute = playingOurVideo && owner != null
        events.connection(Link.RECONNECTING)
    }

    private companion object {
        const val TAG = "MihuraCast"
        const val MAX_REJOINS = 3
        const val TEXT_TRACK = 1L
    }
}
