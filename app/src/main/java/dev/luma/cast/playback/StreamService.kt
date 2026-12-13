package dev.luma.cast.playback

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.SystemClock
import dev.luma.cast.MainActivity
import dev.luma.cast.R
import dev.luma.cast.media.Destination
import kotlinx.coroutines.*

internal enum class Transport(val title: Int, val icon: Int) {
    BACK(R.string.rewind, android.R.drawable.ic_media_rew),
    PLAY(R.string.play, android.R.drawable.ic_media_play),
    PAUSE(R.string.pause, android.R.drawable.ic_media_pause),
    FORWARD(R.string.forward, android.R.drawable.ic_media_ff),
    STOP(R.string.stop, R.drawable.ic_stop)
}

internal fun PlayerState.controls(): List<Transport> = buildList {
    if (!active) return@buildList
    if (destination == Destination.CAST && !recovering && link == Link.CONNECTED &&
        (phase == Phase.PLAYING || phase == Phase.PAUSED)) {
        if (duration > 0) add(Transport.BACK)
        add(if (phase == Phase.PAUSED) Transport.PLAY else Transport.PAUSE)
        if (duration > 0) add(Transport.FORWARD)
    }
    add(Transport.STOP)
}

/** The notification, lock screen and headset all control the same owned Cast session. */
class StreamService : Service() {
    private val player get() = (application as MihuraCastApp).controller
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var power: StreamPower? = null
    private var observer: Job? = null
    private var media: MediaSession? = null
    private var session = -1
    private val open by lazy {
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getIntExtra(ID, -1) ?: -1
        if (!player.isCurrent(id)) {
            if (!player.states.value.active) stopSelf(startId)
            return START_NOT_STICKY
        }
        intent?.action?.let { name ->
            Transport.entries.firstOrNull { it.name == name }?.let { dispatch(id, it) }
            return START_NOT_STICKY
        }
        session = id
        observer?.cancel()
        media?.release()
        media = null
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.streaming), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(NOTIFICATION, notification(player.states.value))
        observer = scope.launch {
            var last: PlayerState? = null
            var updated = 0L
            player.states.collect { state ->
                if (!player.isCurrent(id)) return@collect
                val previous = last
                val changed = previous == null || previous.controls() != state.controls() ||
                    previous.phase != state.phase || previous.recovering != state.recovering ||
                    previous.tv != state.tv || previous.duration != state.duration ||
                    previous.options.speed != state.options.speed
                val now = SystemClock.elapsedRealtime()
                if (!changed) {
                    // Android extrapolates a playing clock. Update only after a seek or drift.
                    val expected = previous.position + if (state.phase == Phase.PLAYING)
                        ((now - updated) * state.options.speed).toLong() else 0L
                    if (media == null || kotlin.math.abs(expected - state.position) < 1_500) return@collect
                }
                if (state.destination == Destination.CAST && state.phase != Phase.PREPARING) {
                    val active = media ?: createSession(id).also { media = it }
                    if (changed) active.setMetadata(MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, state.video?.title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, state.tv ?: getString(R.string.tv))
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, state.duration).build())
                    active.setPlaybackState(transportState(state))
                    active.isActive = true
                } else {
                    media?.release()
                    media = null
                }
                if (changed && previous != null) manager.notify(NOTIFICATION, notification(state))
                updated = now
                last = state
            }
        }
        if (power == null) {
            power = StreamPower(this) { player.diagnostic(CastEvent.SCREEN) }
                .also { it.start(player.states) }
        }
        player.serve(id)
        return START_NOT_STICKY
    }

    private fun dispatch(id: Int, action: Transport) {
        val state = player.states.value
        if (id != session || !player.isCurrent(id) || action !in state.controls()) return
        when (action) {
            Transport.PLAY, Transport.PAUSE -> player.setPlaying(action == Transport.PLAY)
            Transport.BACK -> player.seek(state.position - 10_000)
            Transport.FORWARD -> player.seek(state.position + 10_000)
            Transport.STOP -> player.stop()
        }
    }

    private fun createSession(id: Int) = MediaSession(this, "MihuraCast").apply {
        setSessionActivity(open)
        setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, player.volume() ?: 0) {
            override fun onAdjustVolume(direction: Int) {
                scope.launch {
                    if (player.isCurrent(id) && direction in -1..1)
                        player.volume(direction)?.let { setCurrentVolume(it) }
                }
            }
        })
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = dispatch(id, Transport.PLAY)
            override fun onPause() = dispatch(id, Transport.PAUSE)
            override fun onStop() = dispatch(id, Transport.STOP)
            override fun onRewind() = dispatch(id, Transport.BACK)
            override fun onFastForward() = dispatch(id, Transport.FORWARD)
            override fun onSeekTo(pos: Long) {
                if (player.isCurrent(id) && Transport.BACK in player.states.value.controls()) player.seek(pos)
            }
            override fun onCustomAction(action: String, extras: Bundle?) {
                Transport.entries.firstOrNull { it.name == action }?.let { dispatch(id, it) }
            }
        })
    }

    private fun notification(state: PlayerState): Notification {
        val controls = state.controls()
        val tv = state.tv ?: getString(R.string.tv)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(state.video?.title ?: getString(R.string.streaming))
            .setContentText(when {
                state.recovering -> getString(R.string.reconnecting)
                state.phase == Phase.PREPARING -> getString(R.string.preparing)
                state.phase == Phase.PAUSED -> getString(R.string.paused, tv)
                state.phase == Phase.PLAYING -> getString(R.string.playing, tv)
                else -> getString(R.string.streaming)
            })
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .apply {
                for (button in controls) {
                    val intent = Intent(this@StreamService, StreamService::class.java)
                        .setAction(button.name).putExtra(ID, session)
                    val pending = PendingIntent.getService(this@StreamService, session, intent, PendingIntent.FLAG_IMMUTABLE)
                    addAction(Notification.Action.Builder(Icon.createWithResource(this@StreamService, button.icon),
                        getString(button.title), pending).build())
                }
                media?.let {
                    val compact = IntArray(minOf(3, controls.size)) { index -> index }
                    setStyle(Notification.MediaStyle().setMediaSession(it.sessionToken).setShowActionsInCompactView(*compact))
                }
            }.build()
    }

    override fun onDestroy() {
        scope.cancel()
        media?.release()
        power?.close()
        if (player.isCurrent(session)) {
            player.diagnostic(CastEvent.SERVICE_LOST)
            player.stop(Problem.CONNECTION, stopReceiver = false)
        }
        super.onDestroy()
    }

    companion object {
        const val ID = "session"
        private const val CHANNEL = "stream"
        private const val NOTIFICATION = 42
    }
}

internal fun Context.transportState(state: PlayerState): PlaybackState {
    val controls = state.controls()
    val status = when {
        Transport.PLAY in controls -> PlaybackState.STATE_PAUSED
        Transport.PAUSE in controls -> PlaybackState.STATE_PLAYING
        else -> PlaybackState.STATE_BUFFERING
    }
    var actions = PlaybackState.ACTION_STOP
    if (controls.size > 1) actions = actions or PlaybackState.ACTION_PLAY_PAUSE or
        (if (state.phase == Phase.PAUSED) PlaybackState.ACTION_PLAY else PlaybackState.ACTION_PAUSE)
    if (Transport.BACK in controls) actions = actions or PlaybackState.ACTION_SEEK_TO or
        PlaybackState.ACTION_REWIND or PlaybackState.ACTION_FAST_FORWARD
    val speed = if (status == PlaybackState.STATE_PLAYING) state.options.speed.toFloat() else 0f
    return PlaybackState.Builder().setActions(actions).setState(status, state.position, speed).apply {
        // Android 13+ builds its own media buttons from PlaybackState.
        for (button in controls) if (button != Transport.PLAY && button != Transport.PAUSE) {
            addCustomAction(button.name, getString(button.title), button.icon)
        }
    }.build()
}
