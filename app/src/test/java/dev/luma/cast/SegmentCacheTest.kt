package dev.luma.cast

import dev.luma.cast.media.SegmentCache
import dev.luma.cast.network.Resource
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SegmentCacheTest {
    @Test fun cachedReadsBypassTheEncoderAndConcurrentMissesShareOneEncode() = runBlocking {
        val encoded = mutableListOf<Int>()
        val gate = CompletableDeferred<Unit>()
        val cache = SegmentCache { index ->
            encoded += index
            if (index == 1) gate.await()
            part(index)
        }
        val first = cache.load(0)
        val ahead = async(start = CoroutineStart.UNDISPATCHED) { cache.load(1) }
        val duplicate = async(start = CoroutineStart.UNDISPATCHED) { cache.load(1) }
        assertSame(first, withTimeout(1_000) { cache.load(0) })
        gate.complete(Unit)
        assertSame(ahead.await(), duplicate.await())
        assertEquals(listOf(0, 1), encoded)
    }

    @Test fun keepsOnlyTheThreeMostRecentlyUsedSegments() = runBlocking {
        val cache = SegmentCache { part(it) }
        val first = cache.load(0)
        val second = cache.load(1)
        cache.load(2)
        cache.load(0)
        cache.load(3)
        assertSame(first, cache.load(0))
        assertNotSame(second, cache.load(1))
    }

    private fun part(index: Int) = Resource.bytes("video/mp2t", byteArrayOf(index.toByte()))
}
