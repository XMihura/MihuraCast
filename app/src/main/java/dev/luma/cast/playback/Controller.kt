package dev.luma.cast.playback

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import dev.luma.cast.media.*
import dev.luma.cast.network.LocalServer
import dev.luma.cast.network.Lan
import java.io.File
import java.net.Inet4Address
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class MihuraCastApp : Application() {
    val controller by lazy { Controller(this) }
}

enum class Phase { IDLE, READING, PREPARING, BUFFERING, PLAYING, PAUSED, SHARING }
enum class Problem { OPEN, CONNECTION, NETWORK, NETWORK_CHANGED, SPACE, PREPARE, RECEIVER, TIMEOUT, STOP_FIRST, SUBTITLES, CONTROL }

data class PlayerState(
    val video: Video? = null,
    val recents: List<Recent> = emptyList(),
    val link: Link = Link.INITIALIZING,
    val recovering: Boolean = false,
    val tv: String? = null,
    val receiver: Receiver = Receiver.OTHER,
    val phase: Phase = Phase.IDLE,
    val destination: Destination? = null,
    val mode: Mode? = null,
    val fraction: Float? = null,
    val position: Long = 0,
    val resumeFromMs: Long? = null,
    val duration: Long = 0,
    val browserUrl: String? = null,
    val directUrl: String? = null,
    val options: PlaybackOptions = PlaybackOptions(),
    val loadingCaptions: Boolean = false,
    val problem: Problem? = null,
) {
    val active get() = destination != null
}

/**
 * One process-wide session, shared by the activity and the foreground service.
 * State changes, service starts and Cast callbacks are serialized on the main thread.
 */
class Controller(private val app: Application) : CastEvents {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(PlayerState())
    val states = mutable.asStateFlow()
    override val recovering get() = state.recovering
    private var state: PlayerState
        get() = mutable.value
        set(value) { mutable.value = value }

    val reader = VideoReader(app)
    private val recent = RecentVideos(app)
    private val diagnostics = CastDiagnostics(app, scope)
    private val cast = CastGateway(this)
    private var selection: Job? = null
    private var captions: Job? = null
    private var stream: Job? = null
    private var reconnect: Job? = null
    private var checkpoint = ResumePoint()
    private var sessionId = 0
    private val service = Intent(app, StreamService::class.java)
    private val cacheRoot = File(app.cacheDir, "streams")
    private val startup = scope.async(Dispatchers.IO) {
        cacheRoot.listFiles()?.forEach { it.deleteRecursively() }
        runCatching { recent.load() }.getOrDefault(emptyList())
    }

    init {
        scope.launch {
            val items = startup.await()
            state = state.copy(recents = items)
        }
        cast.initialize(app)
    }

    fun select(uri: Uri) {
        if (state.active) {
            state = state.copy(problem = Problem.STOP_FIRST)
            return
        }
        selection?.cancel()
        captions?.cancel()
        state = state.copy(phase = Phase.READING, problem = null, loadingCaptions = false)
        selection = scope.launch {
            try {
                val video = reader.inspect(uri)
                state = state.copy(
                    video = video, phase = Phase.IDLE, position = 0, duration = video.durationMs, resumeFromMs = null,
                    mode = null, problem = null, options = PlaybackOptions()
                )
                startup.await()
                val items = withContext(Dispatchers.IO) { runCatching { recent.remember(video) }.getOrNull() }
                if (items != null) state = state.copy(recents = items)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state = state.copy(phase = Phase.IDLE, problem = Problem.OPEN)
            }
        }
    }

    fun home() {
        if (state.active) return
        selection?.cancel()
        captions?.cancel()
        state = state.copy(video = null, phase = Phase.IDLE, mode = null, problem = null, resumeFromMs = null,
            options = PlaybackOptions(), loadingCaptions = false)
    }

    fun clearRecents() {
        if (state.active || state.video != null) return
        state = state.copy(recents = emptyList())
        scope.launch(Dispatchers.IO) { runCatching { recent.clear() } }
    }

    fun dismissProblem() { state = state.copy(problem = null) }

    fun chooseCaptions(track: SubtitleTrack? = null, file: Uri? = null) {
        val video = state.video ?: return
        if (state.active || state.phase != Phase.IDLE) return
        captions?.cancel()
        if (track == null && file == null) {
            state = state.copy(options = state.options.copy(captions = null), loadingCaptions = false, problem = null)
            return
        }
        state = state.copy(loadingCaptions = true, problem = null)
        captions = scope.launch {
            try {
                val ready = prepareCaptions(app, video, track, file)
                state = state.copy(options = state.options.copy(captions = ready, showCaptions = true),
                    loadingCaptions = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state = state.copy(loadingCaptions = false, problem = Problem.SUBTITLES)
            }
        }
    }

    fun setRotation(degrees: Int) {
        if (state.phase == Phase.IDLE) state = state.copy(options = state.options.copy(rotation = degrees))
    }

    fun setSpeed(speed: Double) {
        if (speed !in playbackSpeeds) return
        if (state.phase == Phase.IDLE) {
            state = state.copy(options = state.options.copy(speed = speed))
        } else if (state.destination == Destination.CAST) {
            cast.speed(speed) { ok ->
                state = if (ok) state.copy(options = state.options.copy(speed = speed), problem = null)
                    else state.copy(problem = Problem.CONTROL)
            }
        }
    }

    fun toggleCaptions() {
        if (state.destination != Destination.CAST || state.options.captions == null) return
        val enabled = !state.options.showCaptions
        cast.captions(enabled) { ok ->
            state = if (ok) state.copy(options = state.options.copy(showCaptions = enabled), problem = null)
                else state.copy(problem = Problem.CONTROL)
        }
    }

    fun start(destination: Destination, profile: Profile? = null, resume: Boolean = false) {
        val video = state.video ?: return
        if (state.phase != Phase.IDLE || state.active || state.loadingCaptions) return
        if (destination == Destination.CAST && state.receiver == Receiver.AUDIO_ONLY) return
        if (destination == Destination.CAST && state.link != Link.CONNECTED) {
            state = state.copy(problem = Problem.CONNECTION)
            return
        }
        val from = if (resume && destination == Destination.CAST) state.resumeFromMs ?: 0L else 0L
        checkpoint = ResumePoint(from)
        state = state.copy(
            phase = Phase.PREPARING,
            mode = video.playbackMode(destination, profile ?: video.recommendedProfile(state.receiver), state.options.rotation),
            destination = destination, problem = null, fraction = null, position = from, resumeFromMs = null
        )
        Log.i(TAG, "Stream starting destination=$destination mode=${state.mode} positionMs=$from")
        diagnostic(CastEvent.START)
        val intent = Intent(service).putExtra(StreamService.ID, ++sessionId)
        try {
            app.startForegroundService(intent)
        } catch (_: RuntimeException) {
            stop(Problem.PREPARE)
        }
    }

    fun isCurrent(id: Int) = state.active && sessionId == id

    fun serve(id: Int) {
        val video = state.video ?: return
        val destination = state.destination ?: return
        val mode = state.mode ?: return
        if (!isCurrent(id) || stream != null) return
        // Publish the job before it can fail synchronously (e.g. no Wi-Fi). Otherwise
        // stop() clears it and the completed job overwrites null, blocking every retry.
        stream = scope.launch(start = CoroutineStart.LAZY) {
            var endpoint: LocalServer? = null
            val cache = File(cacheRoot, UUID.randomUUID().toString())
            try {
                startup.await()
                val browser = destination == Destination.BROWSER
                val receiver = if (browser) null else cast.receiverAddress
                val lan = Lan(app, receiver)
                var address = lan.address() ?: return@launch stop(Problem.NETWORK)
                withContext(Dispatchers.IO) { check(cache.mkdirs()) }
                coroutineScope {
                    val media = MediaStream.prepare(app, video, mode, destination, cache, this, state.options) { fraction ->
                        scope.launch {
                            if (isCurrent(id) && state.phase == Phase.PREPARING) state = state.copy(fraction = fraction)
                        }
                    }
                    while (isActive) {
                        val server = withContext(Dispatchers.IO) {
                            LocalServer(address, browser, media.resource) { failure ->
                                scope.launch {
                                    if (isCurrent(id)) {
                                        Log.w(TAG, "Stream read failed type=${failure.javaClass.simpleName}")
                                        stop(Problem.PREPARE)
                                    }
                                }
                            }.also { endpoint = it }
                        }
                        server.use {
                            if (browser) {
                                state = state.copy(phase = Phase.SHARING, browserUrl = server.url + "/",
                                    directUrl = "${server.url}/${media.path}")
                            } else {
                                val resume = state.recovering
                                if (resume && !cast.canResume()) return@coroutineScope stop(Problem.CONNECTION, false)
                                state = state.copy(phase = Phase.BUFFERING, recovering = false)
                                cast.load(video, media, server.url, state.options, checkpoint)
                                if (resume) diagnostic(CastEvent.RELOAD)
                            }
                            address = monitor(server, lan, address, media, video) ?: return@coroutineScope
                        }
                        server.shutdown()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: InsufficientSpace) {
                if (isCurrent(id)) stop(Problem.SPACE)
            } catch (e: Exception) {
                if (isCurrent(id)) {
                    Log.w(TAG, "Stream failure type=${e.javaClass.simpleName}")
                    stop(Problem.PREPARE)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    // Cancellation can win the dispatch back to Main after bind succeeded.
                    endpoint?.shutdown()
                    cache.deleteRecursively()
                }
            }
        }
        stream?.start()
    }

    /** Keep the old endpoint alive during recovery. Only a new address requires a new URL. */
    private suspend fun monitor(
        server: LocalServer, lan: Lan, address: Inet4Address, media: MediaStream, video: Video,
    ): Inet4Address? {
        val browser = state.destination == Destination.BROWSER
        val health = CastWatchdog(SystemClock.elapsedRealtime())
        var network = lan.networkHandle
        while (currentCoroutineContext().isActive) {
            delay(5_000)
            val changed = lan.address() != address
            if (browser) {
                if (changed) return stopMonitoring(Problem.NETWORK)
                if (server.idleSeconds >= 900) return stopMonitoring(Problem.TIMEOUT)
                continue
            }

            if (changed || lan.networkHandle != network || state.recovering || state.link != Link.CONNECTED) {
                val reason = when {
                    changed -> CastEvent.ADDRESS_CHANGED
                    lan.networkHandle != network -> CastEvent.NETWORK_REPLACED
                    state.link != Link.CONNECTED -> CastEvent.ROUTE_LOST
                    else -> CastEvent.STATUS_TIMEOUT
                }
                diagnostics.record(reason, state, checkpoint.positionMs, server.idleSeconds)
                state = state.copy(recovering = true)
                val restored = awaitCastAddress(lan::address, confirmPlayback = {
                    val report = if (state.link == Link.CONNECTED) cast.confirmPlayback() else null
                    if (report != null) playback(report.phase, report.positionMs)
                    report != null && cast.canResume()
                }) ?: return stopMonitoring(if (changed) Problem.NETWORK_CHANGED else Problem.CONNECTION)
                // A suspension or another sender can win the race with the final LAN check.
                if (state.link != Link.CONNECTED || !cast.canResume()) continue
                if (restored != address) return restored
                network = lan.networkHandle
                state = state.copy(recovering = false)
                health.resetAfterReconnect(SystemClock.elapsedRealtime())
                diagnostic(CastEvent.VERIFIED)
                continue
            }

            if (!health.due(SystemClock.elapsedRealtime())) continue
            val reply = cast.confirmPlayback()
            currentCoroutineContext().ensureActive()
            val now = SystemClock.elapsedRealtime()
            val action = if (reply == null) {
                health.onMiss(now)
            } else {
                playback(reply.phase, reply.positionMs)
                health.onReply(now, reply)
            }
            when (action) {
                CastWatchdog.Action.WAIT -> Unit
                CastWatchdog.Action.RECOVER -> state = state.copy(recovering = true)
                CastWatchdog.Action.RELOAD -> {
                    if (!cast.canResume()) continue
                    diagnostics.record(CastEvent.STALLED, state, checkpoint.positionMs, server.idleSeconds)
                    state = state.copy(phase = Phase.BUFFERING)
                    cast.load(video, media, server.url, state.options, checkpoint)
                }
                CastWatchdog.Action.STOP -> return stopMonitoring(Problem.RECEIVER)
            }
        }
        return null
    }

    private fun stopMonitoring(problem: Problem): Inet4Address? {
        stop(problem, stopReceiver = false)
        return null
    }

    override fun diagnostic(event: CastEvent, code: Int?) {
        if (state.destination == Destination.CAST) {
            diagnostics.record(event, state, checkpoint.positionMs, code = code)
        }
    }

    fun toggle() = cast.toggle()
    fun seek(ms: Long) = cast.seek(ms.coerceIn(0, state.duration.coerceAtLeast(0)))

    fun stop(problem: Problem? = null, stopReceiver: Boolean = true) {
        if (!state.active) return
        val casting = state.destination == Destination.CAST
        val retry = if (casting && problem != null) checkpoint.forRetry(state.duration) else null
        if (casting) diagnostics.record(CastEvent.END, state, checkpoint.positionMs, problem = problem)
        state = state.copy(
            phase = Phase.IDLE, destination = null, browserUrl = null, directUrl = null,
            problem = problem, fraction = null, position = 0, recovering = false, resumeFromMs = retry,
            options = state.options.copy(showCaptions = true)
        )
        if (casting) {
            reconnect?.cancel()
            cast.release(stopReceiver)
        }
        stream?.cancel()
        stream = null
        app.stopService(service)
    }

    override fun connection(link: Link, name: String?, failed: Boolean, receiver: Receiver) {
        reconnect?.cancel()
        val active = state.destination == Destination.CAST
        val recovering = active && (state.recovering || link == Link.RECONNECTING)
        Log.i(TAG, "Cast link=${state.link}->$link failed=$failed recovering=$recovering")
        state = state.copy(
            link = link, recovering = recovering,
            receiver = if (recovering && name == null) state.receiver else receiver,
            tv = if (recovering && name == null) state.tv else name,
            problem = when {
                failed && !state.active -> Problem.CONNECTION
                state.problem == Problem.CONNECTION && link in setOf(Link.CONNECTING, Link.CONNECTED) -> null
                else -> state.problem
            }
        )
        if (!active) return
        if (link == Link.RECONNECTING) {
            // The SDK can drop its session without Android ever changing the Wi-Fi address.
            // The stream monitor owns the deadline, including across consecutive rejoin attempts.
            val title = state.video?.title ?: return
            reconnect = scope.launch {
                try {
                    if (!failed) delay(5_000) // Let the Cast SDK resume its own session first.
                    cast.rejoin(app, title)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Cast route selection failed type=${e.javaClass.simpleName}")
                    stop(Problem.CONNECTION, false)
                }
            }
        }
        if (link == Link.READY) {
            stop(if (failed) Problem.CONNECTION else null, false)
        }
    }

    override fun playback(phase: Phase, positionMs: Long) {
        if (state.destination != Destination.CAST) return
        checkpoint = checkpoint.updated(CastReport(phase, positionMs), state.recovering)
        if (phase != state.phase) {
            Log.i(TAG, "Cast phase=${state.phase}->$phase positionMs=${checkpoint.positionMs}")
            state = state.copy(phase = phase)
        }
    }

    override fun position(ms: Long, durationMs: Long) {
        if (state.destination != Destination.CAST || state.recovering) return
        state = state.copy(position = ms.coerceAtLeast(0), duration = durationMs.takeIf { it > 0 } ?: state.duration)
    }

    override fun ended(error: Boolean) {
        if (state.destination == Destination.CAST) stop(if (error) Problem.RECEIVER else null, false)
    }

    private companion object { const val TAG = "MihuraCast" }
}
