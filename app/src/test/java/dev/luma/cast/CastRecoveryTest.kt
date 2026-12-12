package dev.luma.cast

import dev.luma.cast.playback.awaitCastAddress
import dev.luma.cast.playback.advertisesTitle
import java.net.Inet4Address
import java.net.InetAddress
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class CastRecoveryTest {
    private val original = InetAddress.getByName("192.0.2.1") as Inet4Address
    private val changed = InetAddress.getByName("192.0.2.2") as Inet4Address

    @Test fun rejoinRequiresTheWholeAdvertisedVideoTitle() {
        assertTrue(advertisesTitle("Casting: Trip: day 1", "Trip: day 1"))
        assertTrue(advertisesTitle("Enviando: Viaje", "Viaje"))
        assertTrue(advertisesTitle("Trip", "Trip"))
        assertFalse(advertisesTitle("Casting: Other Trip", "Trip"))
        assertFalse(advertisesTitle("Casting: Trip: day 1", "day 1"))
        assertFalse(advertisesTitle(null, "Trip"))
        assertFalse(advertisesTitle("Casting: ", ""))
    }

    @Test fun briefDropoutRetainsTheOriginalUrl() = runBlocking {
        val routes = listOf(null, null, original).iterator()
        val restored = awaitCastAddress(original, routes::next, { error("Unexpected reload") }, retryMs = 1)
        assertEquals(original, restored)
    }

    @Test fun changedAddressRequiresAnAnswerFromTheSamePlayback() = runBlocking {
        var attempts = 0
        val restored = awaitCastAddress(original, { changed }, { ++attempts == 2 }, retryMs = 1)
        assertEquals(changed, restored)
        assertEquals(2, attempts)
    }

    @Test fun unreachableNetworkDoesNotReplaceAWorkingRoute() = runBlocking {
        val routes = listOf(changed, null, original).iterator()
        val restored = awaitCastAddress(original, routes::next, { false }, retryMs = 1)
        assertEquals(original, restored)
    }

    @Test fun addressChangingDuringAStatusRequestIsNotUsed() = runBlocking {
        val routes = listOf(changed, original, original).iterator()
        val restored = awaitCastAddress(original, routes::next, { true }, retryMs = 1)
        assertEquals(original, restored)
    }

    @Test fun lostReceiverCannotKeepTheServiceAliveIndefinitely() = runBlocking {
        val result = awaitCastAddress(original, { changed }, { awaitCancellation() }, timeoutMs = 50)
        assertNull(result)
    }

    @Test fun stopCancelsRecoveryEvenWithAReplyOutstanding() = runBlocking {
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            awaitCastAddress(original, { changed }, { awaitCancellation() })
        }
        pending.cancelAndJoin()
        assertTrue(pending.isCancelled)
    }
}
