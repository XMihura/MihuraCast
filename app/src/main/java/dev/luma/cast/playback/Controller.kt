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
    val switchingAudio: Boolean = false,
    val problem: Problem? = null,
) {
    val active get() = destination != null
    val canChangeTracks get() = !switchingAudio && (phase == Phase.IDLE ||
        (destination == Destination.CAST && link == Link.CONNECTED && !recovering &&
            (phase == Phase.PLAYING || phase == Phase.PAUSED)))

    internal fun needsSubtitleRefresh(loaded: SubtitleStyle?) =
        destination == Destination.CAST && canChangeTracks && !loadingCaptions &&
            options.captions != null && options.showCaptions && options.subtitleStyle != loaded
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
    private val subtitlePreferences = SubtitlePreferences(app)
    private val recent = RecentVideos(app)
    private val diagnostics = CastDiagnostics(app, scope)
    private val cast = CastGateway(this)
    private var selection: Job? = null
    private var captions: Job? = null
    private var styleRefresh: Job? = null
    private val captionCache = LinkedHashMap<Int, Captions>(4, 0.75f, true)
    private var stream: Job? = null
    private var switching: Job? = null
    private var closing: Job? = null
    private var currentMedia: MediaStream? = null
    private var currentUrl: String? = null
    private var profile = Profile.STANDARD
    private var reconnect: Job? = null
    private var checkpoint = ResumePoint()
    private var sessionId = 0
    private val service = Intent(app, StreamService::class.java)
    private val cacheRoot = File(app.cacheDir, "streams")
    private val prepared = PreparedCache(cacheRoot, scope)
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
        captionCache.clear()
        state = state.copy(phase = Phase.READING, problem = null, loadingCaptions = false)
        selection = scope.launch {
            try {
                val video = reader.inspect(uri)
                val style = withContext(Dispatchers.IO) { subtitlePreferences.read() }
                state = state.copy(
                    video = video, phase = Phase.IDLE, position = 0, duration = video.durationMs, resumeFromMs = null,
                    mode = null, problem = null, options = PlaybackOptions(subtitleStyle = style)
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
        captionCache.clear()
        state = state.copy(video = null, phase = Phase.IDLE, mode = null, problem = null, resumeFromMs = null,
            options = PlaybackOptions(), loadingCaptions = false)
    }

    fun clearRecents() {
        if (state.active || state.video != null) return
        state = state.copy(recents = emptyList())
        scope.launch(Dispatchers.IO) {
            prepared.clear()
            runCatching { recent.clear() }
        }
    }

    fun dismissProblem() { state = state.copy(problem = null) }

    fun chooseAudio(track: AudioTrack) {
        val video = state.video ?: return
        if (!state.canChangeTracks || state.loadingCaptions || track !in video.audioTracks || track == video.selectedAudio) return
        val next = video.withAudio(track)
        if (!state.active) {
            state = state.copy(video = next, problem = null)
        } else {
            val mode = next.playbackMode(Destination.CAST, profile, state.options.rotation)
            state = state.copy(switchingAudio = true, fraction = null, problem = null)
            switching = streamJob(sessionId, next, mode, Destination.CAST)
            switching?.start()
        }
    }

    fun cancelAudioSwitch() {
        if (!state.switchingAudio) return
        switching?.cancel()
        switching = null
        state = state.copy(switchingAudio = false, fraction = null)
    }

    fun chooseCaptions(track: SubtitleTrack? = null, file: Uri? = null) {
        val video = state.video ?: return
        if (!state.canChangeTracks) return
        captions?.cancel()
        if (track == null && file == null) {
            state = state.copy(loadingCaptions = false, problem = null)
            if (!state.active) state = state.copy(options = state.options.copy(captions = null))
            else if (state.options.captions != null && state.options.showCaptions) toggleCaptions()
            return
        }
        state = state.copy(loadingCaptions = true, problem = null)
        captions = scope.launch {
            try {
                val ready = track?.index?.let { captionCache[it] } ?: prepareCaptions(app, video, track, file)
                ready.track.index?.let {
                    captionCache[it] = ready
                    if (captionCache.size > 3) captionCache.remove(captionCache.keys.first())
                }
                if (state.active && state.phase != Phase.PREPARING) {
                    states.first { it.canChangeTracks || !it.active }
                }
                val options = state.options.copy(captions = ready, showCaptions = true)
                if (state.active && state.phase != Phase.PREPARING) {
                    reloadCaptions(options)
                } else state = state.copy(options = options, loadingCaptions = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                state = state.copy(loadingCaptions = false, problem = Problem.SUBTITLES)
            }
        }
    }

    // Some receivers only repaint the current cues when the style arrives in a LOAD.
    // Keep the open server, prepared media and WebVTT, and sample the playhead at the last moment.
    private fun reloadCaptions(options: PlaybackOptions) {
        val video = state.video ?: return
        val media = currentMedia
        val url = currentUrl
        if (media == null || url == null || state.recovering || !cast.canResume()) {
            state = state.copy(loadingCaptions = false, problem = Problem.CONTROL)
            return
        }
        checkpoint = cast.playhead(checkpoint)
        media.captions = options.captions
        state = state.copy(phase = Phase.BUFFERING, position = checkpoint.positionMs,
            options = options, loadingCaptions = false, problem = null)
        cast.load(video, media, url, options, checkpoint)
    }

    fun setSubtitleStyle(style: SubtitleStyle) {
        val options = state.options
        if (!state.canChangeTracks || options.subtitleStyle == style) return
        state = state.copy(options = options.copy(subtitleStyle = style), problem = null)
        subtitlePreferences.save(style)
        styleRefresh?.cancel()
        if (state.destination != Destination.CAST || options.captions == null || !options.showCaptions) return
        styleRefresh = scope.launch {
            // Choosing a preset and size in quick succession should cause just one refresh.
            delay(450)
            states.first { !it.active || (it.canChangeTracks && !it.loadingCaptions) }
            if (state.needsSubtitleRefresh(cast.loadedSubtitleStyle)) reloadCaptions(state.options)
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
        styleRefresh?.cancel()
        val enabled = !state.options.showCaptions
        if (enabled && state.options.subtitleStyle != cast.loadedSubtitleStyle) {
            reloadCaptions(state.options.copy(showCaptions = true))
            return
        }
        cast.captions(enabled) { ok ->
            state = if (ok) state.copy(options = state.options.copy(showCaptions = enabled), problem = null)
                else state.copy(problem = Problem.CONTROL)
        }
    }

    fun start(destination: Destination, profile: Profile? = null, resume: Boolean = false) {
        val video = state.video ?: return
        if (state.phase != Phase.IDLE || state.active || state.loadingCaptions && destination == Destination.BROWSER) return
        if (destination == Destination.CAST && state.receiver == Receiver.AUDIO_ONLY) return
        if (destination == Destination.CAST && state.link != Link.CONNECTED) {
            state = state.copy(problem = Problem.CONNECTION)
            return
        }
        val from = if (resume && destination == Destination.CAST) state.resumeFromMs ?: 0L else 0L
        this.profile = profile ?: video.recommendedProfile(state.receiver)
        if (destination == Destination.CAST) cast.reserve()
        checkpoint = ResumePoint(from)
        state = state.copy(
            phase = Phase.PREPARING,
            mode = video.playbackMode(destination, this.profile, state.options.rotation),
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
        stream = streamJob(id, video, mode, destination)
        stream?.start()
    }

    private fun streamJob(
        id: Int, video: Video, mode: Mode, destination: Destination,
        allowDash: Boolean = true,
    ): Job = scope.launch(start = CoroutineStart.LAZY) {
        val job = coroutineContext.job
        fun fail(problem: Problem) {
            if (!isCurrent(id)) return
            if (switching === job) {
                switching = null
                state = state.copy(switchingAudio = false, fraction = null, problem = problem)
            } else if (stream === job) stop(problem)
        }
        val rotation = state.options.rotation
        var endpoint: LocalServer? = null
        var directory: File? = null
        var completed = false
        try {
            startup.await()
            closing?.join()
            val browser = destination == Destination.BROWSER
            val receiver = if (browser) null else cast.receiverAddress
            val lan = Lan(app, receiver)
            var address = lan.address() ?: return@launch fail(Problem.NETWORK)
            val cache = withContext(Dispatchers.IO) {
                if (!reader.stillAvailable(video)) {
                    prepared.clear()
                    return@withContext null
                }
                prepared.acquire(video, mode, rotation).also { directory = it }
            } ?: return@launch fail(Problem.OPEN)
            coroutineScope {
                val media = MediaStream.prepare(app, video, mode, destination, cache, this, state.options, allowDash) { fraction ->
                    scope.launch {
                        if (isCurrent(id) && ((stream === job && state.phase == Phase.PREPARING) ||
                                (switching === job && state.switchingAudio))) {
                            state = state.copy(fraction = fraction)
                        }
                    }
                }
                completed = true
                if (!browser && !cast.readyToLoad()) return@coroutineScope fail(Problem.CONNECTION)
                while (isActive) {
                    val server = withContext(Dispatchers.IO) {
                        LocalServer(address, browser, media.resource) { failure ->
                            scope.launch {
                                if (isCurrent(id) && stream === job) {
                                    Log.w(TAG, "Stream read failed type=${failure.javaClass.simpleName}")
                                    completed = false
                                    fail(Problem.PREPARE)
                                }
                            }
                        }.also { endpoint = it }
                    }
                    server.use {
                        if (browser) {
                            state = state.copy(phase = Phase.SHARING, browserUrl = server.url + "/",
                                directUrl = "${server.url}/${media.path}")
                        } else {
                            if (switching === job) {
                                // Keep serving the previous audio until the replacement is ready.
                                if (state.recovering || !cast.canResume()) return@coroutineScope fail(Problem.CONTROL)
                                checkpoint = cast.playhead(checkpoint)
                                closing = stream
                                stream = job
                                switching = null
                                closing?.cancel()
                                state = state.copy(video = video, mode = mode, switchingAudio = false,
                                    position = checkpoint.positionMs, problem = null)
                            }
                            val resume = state.recovering && currentMedia != null
                            if (resume && !cast.canResume()) return@coroutineScope stop(Problem.CONNECTION, false)
                            if (!cast.readyToLoad()) return@coroutineScope fail(Problem.CONNECTION)
                            currentMedia = media
                            currentUrl = server.url
                            media.captions = state.options.captions
                            state = state.copy(phase = Phase.BUFFERING, recovering = false, fraction = null)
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
            fail(Problem.SPACE)
        } catch (e: Exception) {
            if (isCurrent(id)) {
                Log.w(TAG, "Stream failure type=${e.javaClass.simpleName}")
                fail(Problem.PREPARE)
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                // Cancellation can win the dispatch back to Main after bind succeeded.
                endpoint?.shutdown()
                directory?.let { prepared.release(it, video, mode, completed, rotation) }
            }
        }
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
    internal fun setPlaying(playing: Boolean) = cast.setPlaying(playing)
    internal fun volume(change: Int = 0) = cast.volume(change)
    fun seek(ms: Long) = cast.seek(ms.coerceIn(0, state.duration.coerceAtLeast(0)))

    fun stop(problem: Problem? = null, stopReceiver: Boolean = true) {
        if (!state.active) return
        val casting = state.destination == Destination.CAST
        val retry = if (casting && problem != null) checkpoint.forRetry(state.duration) else null
        if (casting) diagnostics.record(CastEvent.END, state, checkpoint.positionMs, problem = problem)
        state = state.copy(
            phase = Phase.IDLE, destination = null, browserUrl = null, directUrl = null,
            problem = problem, fraction = null, position = 0, recovering = false, resumeFromMs = retry,
            options = if (state.options.showCaptions) state.options else state.options.copy(captions = null, showCaptions = true),
            switchingAudio = false, loadingCaptions = false
        )
        if (casting) {
            reconnect?.cancel()
            cast.release(stopReceiver)
        }
        captions?.cancel()
        styleRefresh?.cancel()
        switching?.cancel()
        switching = null
        currentMedia = null
        currentUrl = null
        closing = stream
        closing?.cancel()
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
        // A long fallback conversion can outlive the receiver's idle timeout. Finish
        // it under the foreground service and keep it for an explicit reconnect.
        if (state.phase == Phase.PREPARING) return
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
        if (error && state.phase == Phase.BUFFERING && currentMedia?.path == "movie.mpd" && cast.readyToLoad()) {
            val video = state.video ?: return
            val mode = state.mode ?: return
            // Some TVs support a progressive MP4 but reject DASH. Retry only once.
            closing = stream
            closing?.cancel()
            currentMedia = null
            currentUrl = null
            cast.release(false)
            cast.reserve()
            state = state.copy(phase = Phase.PREPARING, fraction = null)
            stream = streamJob(sessionId, video, mode, Destination.CAST, allowDash = false)
            stream?.start()
            return
        }
        if (state.destination == Destination.CAST) stop(if (error) Problem.RECEIVER else null, false)
    }

    private companion object { const val TAG = "MihuraCast" }
}
