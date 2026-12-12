package dev.luma.cast

import dev.luma.cast.network.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred

class LocalServerTest {
    private val content = ByteArray(500_001) { (it * 31).toByte() }
    private val failures = ConcurrentLinkedQueue<Exception>()
    private val address = InetAddress.getByName("127.0.0.1") as Inet4Address

    private fun server(browser: Boolean = false) = LocalServer(address, browser, { path ->
        if (path == "movie.mp4" || browser && path == "") Resource.bytes("video/mp4", content) else null
    }, failures::add)

    private fun request(url: String, method: String = "GET", range: String? = null) =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 3_000
            readTimeout = 3_000
            requestMethod = method
            if (range != null) setRequestProperty("Range", range)
        }

    @Test fun parsesSingleRangeUsing64BitOffsets() {
        val size = 9_000_000_000L
        assertEquals(8_999_999_998L..<size, byteRange("bytes=-2", size))
        assertEquals(7_000_000_000L..<size, byteRange("bytes=7000000000-", size))
        assertEquals(0L..49L, byteRange("BYTES=0-200", 50))
        assertEquals(0L..4L, byteRange("bytes=-800", 5))
        assertEquals(0L..0L, byteRange("bytes=0-0", 1))
        assertNull(byteRange("bytes=0-", 0))
        listOf("bytes=4-2", "bytes=-", "bytes=-0", "bytes=5-", "bytes=0-2,3-4", "bits=1-",
            "bytes=9223372036854775808-", "bytes=+3-4", "bytes=0-a").forEach { assertNull(it, byteRange(it, 5)) }
    }

    @Test fun metadataAndCors() = server().use {
        val url = "${it.url}/movie.mp4"
        val head = request(url, "HEAD")
        assertEquals(200, head.responseCode)
        assertEquals("bytes", head.getHeaderField("Accept-Ranges"))
        assertEquals("video/mp4", head.contentType)
        assertEquals(content.size, head.contentLength)
        assertEquals(-1, head.inputStream.use { body -> body.read() })
        val options = request(url, "OPTIONS")
        assertEquals(204, options.responseCode)
        assertEquals("*", options.getHeaderField("Access-Control-Allow-Origin"))
        assertTrue(options.getHeaderField("Access-Control-Allow-Headers").contains("Range"))
        assertArrayEquals(content, request(url).inputStream.use { body -> body.readBytes() })
        assertTrue(failures.isEmpty())
    }

    @Test fun overlappingSeeksAreIndependent() = server().use { endpoint ->
        val pool = Executors.newFixedThreadPool(4)
        try {
            val requests = (0..31).map { index ->
                pool.submit {
                    val start = index * 1_651
                    val end = start + 200_000
                    val response = request("${endpoint.url}/movie.mp4", range = "bytes=$start-$end")
                    assertEquals(206, response.responseCode)
                    assertEquals("bytes $start-$end/${content.size}", response.getHeaderField("Content-Range"))
                    assertArrayEquals(content.copyOfRange(start, end + 1), response.inputStream.use { it.readBytes() })
                }
            }
            requests.forEach { it.get() }
            assertTrue(failures.isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun seekAtCapacityWaitsForAClientSlot() {
        val busy = CountDownLatch(6)
        val release = CompletableDeferred<Unit>()
        LocalServer(address, false, {
            busy.countDown()
            release.await()
            Resource.bytes("video/mp4", byteArrayOf(1))
        }, failures::add).use { server ->
            val url = URL("${server.url}/movie.mp4")
            fun open() = Socket(address, url.port).apply {
                getOutputStream().write("GET ${url.path} HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
            }
            val clients = List(6) { open() }
            try {
                assertTrue(busy.await(3, TimeUnit.SECONDS))
                open().use { seek ->
                    seek.soTimeout = 200
                    assertThrows(SocketTimeoutException::class.java) { seek.getInputStream().read() }
                    release.complete(Unit)
                    seek.soTimeout = 3_000
                    assertTrue(seek.getInputStream().bufferedReader().readLine().contains("200 OK"))
                }
            } finally {
                release.complete(Unit)
                clients.forEach { it.close() }
            }
            assertTrue(failures.isEmpty())
        }
    }

    @Test fun noFilesOutsideSessionAndCloseRevokesAccess() {
        val endpoint = server()
        val url = "${endpoint.url}/movie.mp4"
        endpoint.use {
            assertEquals(404, request(it.url.substringBeforeLast('/') + "/other/movie.mp4").responseCode)
            assertEquals(404, request(it.url + "/secret").responseCode)
            assertEquals(405, request(url, "DELETE").responseCode)
            val response = request(url, range = "bytes=${content.size}-")
            assertEquals(416, response.responseCode)
            assertEquals("bytes */${content.size}", response.getHeaderField("Content-Range"))
        }
        assertThrows(IOException::class.java) { request(url).responseCode }
    }

    @Test fun typedBrowserLinkWorksWithoutTrailingSlash() = server(true).use {
        val response = request(it.url)
        assertEquals(200, response.responseCode)
        assertEquals(it.url + "/", response.url.toString())
    }
}
