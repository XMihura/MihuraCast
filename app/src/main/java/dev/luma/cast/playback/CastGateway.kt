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
    fun connection(link: Link, name: String? = null, failed: Boolean = false)
    fun playback(phase: Phase)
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
    private var triedRejoin = false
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

    private val status = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            if (currentUrl == null) return
            val media = client?.mediaStatus
            if (media == null || !ownsMedia()) {
                // Another sender took over. Do not stop their playback.
                if (playingOurVideo) events.ended(media?.idleReason == MediaStatus.IDLE_REASON_ERROR)
                return
            }
            playingOurVideo = true
            when (media.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING -> events.playback(Phase.PLAYING)
                MediaStatus.PLAYER_STATE_PAUSED -> events.playback(Phase.PAUSED)
                MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING ->
                    events.playback(Phase.BUFFERING)
                MediaStatus.PLAYER_STATE_IDLE -> when (media.idleReason) {
                    MediaStatus.IDLE_REASON_ERROR -> events.ended(true)
                    MediaStatus.IDLE_REASON_FINISHED, MediaStatus.IDLE_REASON_CANCELED,
                    MediaStatus.IDLE_REASON_INTERRUPTED -> events.ended(false)
                }
            }
        }
    }

    private fun ownsMedia() = currentUrl != null && client?.mediaInfo?.contentId == currentUrl

    // CONNECTED may be stale during a Wi-Fi handover. Only reload if the receiver
    // answers a fresh request and is still playing our private URL.
    suspend fun confirmPlayback(): Boolean {
        val remote = client ?: return false
        val url = currentUrl ?: return false
        val reply = CompletableDeferred<Boolean>()
        try {
            remote.requestStatus().setResultCallback { reply.complete(it.status.isSuccess) }
        } catch (_: IllegalStateException) {
            return false // The SDK detached the client before delivering its session callback.
        }
        return withTimeoutOrNull(4_000) { reply.await() } == true &&
            client === remote && currentUrl == url && canResume()
    }

    fun canResume() = ownsMedia() && when (client?.mediaStatus?.playerState) {
        MediaStatus.PLAYER_STATE_PLAYING, MediaStatus.PLAYER_STATE_PAUSED,
        MediaStatus.PLAYER_STATE_BUFFERING -> true
        else -> false
    }

    fun load(video: Video, stream: MediaStream, baseUrl: String, options: PlaybackOptions, resume: Boolean = false) {
        val remote = checkNotNull(client)
        val position = if (resume) remote.approximateStreamPosition.coerceAtLeast(0) else 0L
        val autoplay = !resume || !remote.isPaused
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
            .setCurrentTime(position).setAutoplay(autoplay).setPlaybackRate(options.speed)
        if (track != null) load.setActiveTrackIds(activeTracks(options.showCaptions))
        remote.load(load.build())
            .setResultCallback { result ->
                if (currentUrl == url && client === remote) {
                    if (result.status.isSuccess) {
                        status.onStatusUpdated()
                    } else {
                        Log.w(TAG, "Cast load failed, status=${result.status.statusCode}")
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
        val url = currentUrl
        if (remote == null || !ownsMedia()) return done(false)
        try {
            send(remote).setResultCallback { result ->
                if (client === remote && currentUrl == url && ownsMedia()) done(result.status.isSuccess)
            }
        } catch (_: IllegalStateException) {
            done(false)
        }
    }

    fun release(stop: Boolean) {
        val shouldStop = stop && ownsMedia()
        currentUrl = null
        playingOurVideo = false
        triedRejoin = false
        if (shouldStop) runCatching { client?.stop() }
        if (lostRoute) disconnected(false)
    }

    private fun attach(next: RemoteMediaClient?) {
        client?.unregisterCallback(status)
        client?.removeProgressListener(progress)
        client = next
        next?.registerCallback(status)
        next?.addProgressListener(progress, 1_000)
    }

    private fun connected(session: CastSession) {
        lostRoute = false
        triedRejoin = false
        device = session.castDevice
        receiverAddress = session.castDevice?.inetAddress as? Inet4Address
        attach(session.remoteMediaClient)
        events.connection(Link.CONNECTED, session.castDevice?.friendlyName)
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
        if (!playingOurVideo || device == null || receiverAddress == null || triedRejoin) {
            disconnected(true)
            return
        }
        attach(null)
        lostRoute = true
        events.connection(Link.RECONNECTING, failed = true)
    }

    /** The TV may still be playing buffered media while the SDK has lost its route. */
    suspend fun rejoin(context: Context, title: String) {
        val target = device ?: return
        if (!lostRoute) return
        val router = MediaRouter.getInstance(context)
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
                    Log.i(TAG, "Rejoining the receiver still advertising our video")
                    triedRejoin = true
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
        if (events.recovering) routeLost() else disconnected(true)
    }
    override fun onSessionEnding(session: CastSession) = Unit
    override fun onSessionEnded(session: CastSession, error: Int) {
        val reason = framework?.getCastReasonCodeForCastStatusCode(error)
        Log.i(TAG, "Cast session ended, status=$error reason=$reason")
        if (error != 0 &&
            (reason == CastReasonCodes.NETWORK_ERROR || reason == CastReasonCodes.CAST_SOCKET_ERROR ||
                reason == CastReasonCodes.CASTING_ROUTE_CHANGED)
        ) {
            routeLost()
        } else {
            disconnected(error != 0)
        }
    }
    override fun onSessionResuming(session: CastSession, id: String) = events.connection(Link.RECONNECTING)
    override fun onSessionResumed(session: CastSession, suspended: Boolean) = connected(session)
    override fun onSessionResumeFailed(session: CastSession, error: Int) {
        Log.w(TAG, "Cast reconnection failed, status=$error")
        if (events.recovering) routeLost() else disconnected(true)
    }
    override fun onSessionSuspended(session: CastSession, reason: Int) {
        attach(null)
        events.connection(Link.RECONNECTING)
    }

    private companion object {
        const val TAG = "MihuraCast"
        const val TEXT_TRACK = 1L
    }
}
