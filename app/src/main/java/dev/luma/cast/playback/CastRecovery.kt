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

/** Keep the existing URL on a short dropout. A new URL needs a live, owned Cast session. */
internal suspend fun awaitCastAddress(
    previous: Inet4Address,
    address: suspend () -> Inet4Address?,
    confirmPlayback: suspend () -> Boolean,
    timeoutMs: Long = 45_000,
    retryMs: Long = 1_000,
): Inet4Address? = withTimeoutOrNull(timeoutMs) {
    var next = address()
    // Status requests can outlast the handover. Never bind a now-stale address.
    while (next == null || (next != previous && (!confirmPlayback() || address() != next))) {
        delay(retryMs)
        next = address()
    }
    next
}
