package dev.luma.cast.playback

import java.net.Inet4Address
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Discovery hint only. A fresh Cast media status must still match the private URL. */
internal fun advertisesTitle(description: CharSequence?, title: String): Boolean {
    if (description == null || title.isBlank()) return false
    val label = description.toString()
    return label == title || label.substringAfter(": ") == title || label.substringAfter('：') == title
}

/** Only the receiver's own timestamp can prove that video is advancing. */
internal data class CastReport(val phase: Phase, val positionMs: Long)

internal data class ResumePoint(val positionMs: Long = 0, val paused: Boolean = false) {
    fun updated(report: CastReport, restoring: Boolean = false): ResumePoint {
        // On reattachment some receivers initially report zero while the playback state populates.
        // A real backwards seek (including to zero) must still work during normal playback.
        val keepPosition = report.positionMs < 0 ||
            (report.positionMs == 0L && (restoring || report.phase == Phase.BUFFERING))
        return ResumePoint(
            if (keepPosition) positionMs else report.positionMs,
            if (report.phase == Phase.BUFFERING) paused else report.phase == Phase.PAUSED
        )
    }

    fun forRetry(duration: Long): Long? =
        positionMs.takeIf { it > 0 && (duration <= 0 || it < duration) }
}

/** A lost route and a lost IP address are independent. Always check the TV, even on the same LAN. */
internal suspend fun awaitCastAddress(
    address: suspend () -> Inet4Address?,
    confirmPlayback: suspend () -> Boolean,
    timeoutMs: Long = 90_000,
    retryMs: Long = 1_000,
): Inet4Address? = withTimeoutOrNull(timeoutMs) {
    var backoff = retryMs
    var next = address()
    // Status requests can outlast the handover. Never bind a now-stale address.
    while (next == null || !confirmPlayback() || address() != next) {
        delay(backoff)
        backoff = minOf(backoff * 2, 5_000L)
        next = address()
    }
    next
}

/** Timing is monotonic. No polling per frame, no assumption that a quiet HTTP server means a stall. */
internal class CastWatchdog(startMs: Long) {
    enum class Action { WAIT, RECOVER, RELOAD, STOP }

    private var nextCheck = startMs + 10_000
    private var lastMotion = startMs
    private var lastReport: CastReport? = null
    private var retried = false
    private var missed = false

    fun due(now: Long) = now >= nextCheck

    fun onMiss(now: Long): Action {
        nextCheck = now + 5_000
        if (missed) return Action.RECOVER
        missed = true
        return Action.WAIT
    }

    fun onReply(now: Long, report: CastReport): Action {
        missed = false
        val previous = lastReport
        lastReport = report
        val advanced = previous != null && report.positionMs != previous.positionMs
        if (report.phase == Phase.PAUSED || previous?.phase == Phase.PAUSED ||
            (report.phase == Phase.PLAYING && (previous == null || advanced))) {
            lastMotion = now
            // A reload may reset the position to zero. Only forward progress buys a new retry.
            if (report.phase == Phase.PLAYING && previous != null &&
                report.positionMs > previous.positionMs) retried = false
        }
        nextCheck = now + when {
            report.phase == Phase.PAUSED -> 60_000L
            report.phase == Phase.BUFFERING || (previous != null && !advanced) -> 5_000L
            else -> 20_000L
        }
        if (now - lastMotion < 45_000) return Action.WAIT
        if (retried) return Action.STOP
        retried = true
        lastMotion = now
        nextCheck = now + 10_000
        return Action.RELOAD
    }

    fun resetAfterReconnect(now: Long) {
        missed = false
        lastMotion = now
        lastReport = null
        nextCheck = now + 10_000
    }
}
