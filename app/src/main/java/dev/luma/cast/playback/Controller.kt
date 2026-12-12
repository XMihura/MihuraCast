package dev.luma.cast.playback

import android.app.Application
import android.content.Intent
import android.net.Uri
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
import kotlinx.coroutines.flow.first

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
    val phase: Phase = Phase.IDLE,
    val destination: Destination? = null,
    val mode: Mode? = null,
    val fraction: Float? = null,
    val position: Long = 0,
    val duration: Long = 0,
    val browserUrl: String? = null,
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
    private val cast = CastGateway(this)
    private var selection: Job? = null
    private var captions: Job? = null
    private var stream: Job? = null
    private var reconnect: Job? = null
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
                    video = video, phase = Phase.IDLE, position = 0, duration = video.durationMs,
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
        state = state.copy(video = null, phase = Phase.IDLE, mode = null, problem = null,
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

    fun start(destination: Destination, compatibility: Boolean? = null) {
        val video = state.video ?: return
        if (state.phase != Phase.IDLE || state.active || state.loadingCaptions) return
        if (destination == Destination.CAST && state.link != Link.CONNECTED) {
            state = state.copy(problem = Problem.CONNECTION)
            return
        }
        state = state.copy(
            phase = Phase.PREPARING,
            mode = video.playbackMode(destination, compatibility ?: video.preferSmoothPlayback, state.options.rotation),
            destination = destination, problem = null, fraction = null, position = 0
        )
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
                            LocalServer(address, browser, media.resource) {
                                scope.launch { if (isCurrent(id)) stop(Problem.PREPARE) }
                            }.also { endpoint = it }
                        }
                        server.use {
                            if (browser) {
                                state = state.copy(phase = Phase.SHARING, browserUrl = server.url + "/")
                            } else {
                                val resume = state.recovering
                                if (resume && !cast.canResume()) return@coroutineScope stop(Problem.CONNECTION, false)
                                state = state.copy(phase = Phase.BUFFERING, recovering = false)
                                cast.load(video, media, server.url, state.options, resume)
                                if (resume) Log.i("MihuraCast", "Resuming Cast on new local address")
                            }
                            address = monitor(server, lan, address, receiver) ?: return@coroutineScope
                        }
                        server.shutdown()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: InsufficientSpace) {
                if (isCurrent(id)) stop(Problem.SPACE)
            } catch (_: Exception) {
                if (isCurrent(id)) stop(Problem.PREPARE)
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

    /** Return a replacement address only when the receiver needs a new URL. */
    private suspend fun monitor(
        server: LocalServer, lan: Lan, address: Inet4Address, receiver: Inet4Address?,
    ): Inet4Address? {
        var bufferingSeconds = 0
        val browser = state.destination == Destination.BROWSER
        while (currentCoroutineContext().isActive) {
            delay(5_000)
            if (lan.address() != address) {
                if (browser) {
                    stop(Problem.NETWORK)
                    break
                }
                Log.i("MihuraCast", "Cast network changed, waiting for Wi-Fi")
                state = state.copy(recovering = true)
                val next = awaitCastAddress(address, lan::address, confirmPlayback = {
                    state.link == Link.CONNECTED && cast.receiverAddress == receiver && cast.confirmPlayback()
                })
                if (next == null) {
                    stop(Problem.NETWORK_CHANGED, false)
                    break
                }
                if (next != address) return next
                Log.i("MihuraCast", "Cast network restored, keeping current stream")
                state = state.copy(recovering = false)
                bufferingSeconds = 0
                continue
            }
            bufferingSeconds = if (state.phase == Phase.BUFFERING) bufferingSeconds + 5 else 0
            if (browser && server.idleSeconds >= 900) stop(Problem.TIMEOUT)
            if (bufferingSeconds >= 45) stop(Problem.RECEIVER)
        }
        return null
    }

    fun toggle() = cast.toggle()
    fun seek(ms: Long) = cast.seek(ms.coerceIn(0, state.duration.coerceAtLeast(0)))

    fun stop(problem: Problem? = null, stopReceiver: Boolean = true) {
        if (!state.active) return
        val casting = state.destination == Destination.CAST
        state = state.copy(
            phase = Phase.IDLE, destination = null, browserUrl = null,
            problem = problem, fraction = null, position = 0, recovering = false,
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

    override fun connection(link: Link, name: String?, failed: Boolean) {
        reconnect?.cancel()
        state = state.copy(
            link = link,
            tv = if (link == Link.RECONNECTING) state.tv else name,
            problem = when {
                failed && !state.active -> Problem.CONNECTION
                state.problem == Problem.CONNECTION && link in setOf(Link.CONNECTING, Link.CONNECTED) -> null
                else -> state.problem
            }
        )
        if (link == Link.RECONNECTING) {
            reconnect = scope.launch {
                withTimeoutOrNull(45_000) {
                    if (failed) {
                        // Some phones terminate the SDK session as soon as Wi-Fi drops.
                        // Only reselect a route after a confirmed network interruption.
                        val lost = states.first { it.recovering }
                        lost.video?.let { cast.rejoin(app, it.title) }
                    }
                    awaitCancellation()
                }
                if (state.destination == Destination.CAST) {
                    stop(if (failed || state.recovering) Problem.NETWORK_CHANGED else Problem.CONNECTION, false)
                }
            }
        }
        if (link == Link.READY && state.destination == Destination.CAST) {
            val problem = when {
                !failed -> null
                state.recovering -> Problem.NETWORK_CHANGED
                else -> Problem.CONNECTION
            }
            stop(problem, false)
        }
    }

    override fun playback(phase: Phase) {
        if (state.destination == Destination.CAST) state = state.copy(phase = phase)
    }

    override fun position(ms: Long, durationMs: Long) {
        if (state.destination != Destination.CAST) return
        state = state.copy(position = ms.coerceAtLeast(0), duration = durationMs.takeIf { it > 0 } ?: state.duration)
    }

    override fun ended(error: Boolean) {
        if (state.destination == Destination.CAST) stop(if (error) Problem.RECEIVER else null, false)
    }
}
