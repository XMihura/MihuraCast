package dev.luma.cast.network

import java.io.*
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore

data class Resource(val type: String, val length: Long, val open: (Long) -> InputStream) {
    companion object {
        fun bytes(type: String, data: ByteArray) = Resource(type, data.size.toLong()) { offset ->
            ByteArrayInputStream(data, offset.toInt(), data.size - offset.toInt())
        }

        fun file(type: String, file: File) = Resource(type, file.length()) { offset ->
            file.inputStream().at(offset)
        }
    }
}

fun FileInputStream.at(offset: Long): FileInputStream = try {
    if (offset > 0) channel.position(offset)
    this
} catch (e: Exception) {
    close()
    throw e
}

/**
 * A single, short-lived media endpoint. No path is ever mapped onto a filesystem.
 * Each request owns its descriptor, so overlapping Cast seeks cannot move another reader.
 */
class LocalServer(
    address: Inet4Address,
    private val browser: Boolean,
    private val resolve: suspend (String) -> Resource?,
    private val onFailure: (Exception) -> Unit,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val token = buildString {
        val random = SecureRandom()
        val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
        repeat(if (browser) 10 else 28) { append(alphabet[random.nextInt(alphabet.length)]) }
    }
    private val socket = ServerSocket().apply { bind(InetSocketAddress(address, 0), 8) }
    val url = "http://${address.hostAddress}:${socket.localPort}/$token"
    @Volatile private var lastUse = System.nanoTime()
    val idleSeconds get() = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - lastUse)

    init {
        scope.launch {
            val slots = Semaphore(MAX_CLIENTS)
            try {
                while (isActive) {
                    // Queue bursts of seeks in the bounded socket backlog instead of
                    // resetting the next request while earlier clients finish closing.
                    slots.acquire()
                    val client = socket.accept()
                    if (!isActive) {
                        client.close()
                        break
                    }
                    clients.add(client)
                    launch {
                        try {
                            client.use { serve(it) }
                        } catch (_: IOException) {
                            // Starting a seek commonly closes the previous HTTP connection.
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            if (isActive) onFailure(e)
                        }
                    }.invokeOnCompletion {
                        clients.remove(client)
                        runCatching { client.close() }
                        slots.release()
                    }
                }
            } catch (e: IOException) {
                if (isActive) onFailure(e)
            }
        }
    }

    override fun close() {
        scope.cancel()
        runCatching { socket.close() }
        clients.forEach { runCatching { it.close() } }
    }

    suspend fun shutdown() {
        close()
        scope.coroutineContext.job.join()
    }

    private suspend fun serve(client: Socket) {
        client.soTimeout = 8_000
        val input = client.getInputStream().buffered()
        val output = client.getOutputStream()
        val header = readHeader(input) ?: return
        val lines = header.split("\r\n")
        val request = lines.first().split(' ')
        if (request.size != 3) return output.headers("400 Bad Request")
        val (method, rawPath) = request
        val path = rawPath.substringBefore('?')
        if (path != "/$token" && !path.startsWith("/$token/")) return output.headers("404 Not Found")
        if (method == "OPTIONS") return output.headers("204 No Content")
        if (method != "GET" && method != "HEAD") return output.headers("405 Method Not Allowed")
        // A TV user may omit the trailing slash when typing the address. Relative
        // video URLs must still resolve below the session's private path.
        if (browser && path == "/$token") {
            output.write(("HTTP/1.1 307 Temporary Redirect\r\nLocation: /$token/\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\nContent-Length: 0\r\n\r\n")
                .toByteArray(Charsets.US_ASCII))
            return
        }
        val name = path.removePrefix("/$token").removePrefix("/")
        val item = try {
            resolve(name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onFailure(e)
            return output.headers("500 Internal Server Error")
        } ?: return output.headers("404 Not Found")
        val ranges = lines.drop(1).filter { it.substringBefore(':').equals("Range", true) }
        val size = item.length
        val range = when (ranges.size) {
            0 -> 0L..<size
            1 -> byteRange(ranges[0].substringAfter(':'), size)
            else -> null
        } ?: return output.headers("416 Range Not Satisfiable", range = "bytes */$size")
        val count = range.last - range.first + 1
        val partial = ranges.isNotEmpty()
        lastUse = System.nanoTime()
        val body = if (method == "HEAD") null else try {
            item.open(range.first)
        } catch (e: Exception) {
            onFailure(e)
            return output.headers("500 Internal Server Error")
        }
        body.use {
            output.headers(
                if (partial) "206 Partial Content" else "200 OK", item.type, count,
                if (partial) "bytes ${range.first}-${range.last}/$size" else null
            )
            if (it == null) return
            val buffer = ByteArray(minOf(count, 128L * 1024).toInt())
            var remaining = count
            while (remaining > 0 && scope.isActive) {
                val read = try {
                    it.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                } catch (e: IOException) {
                    if (scope.isActive) onFailure(e)
                    return
                }
                if (read <= 0) {
                    if (scope.isActive) onFailure(EOFException())
                    return
                }
                output.write(buffer, 0, read)
                remaining -= read
                lastUse = System.nanoTime()
            }
        }
    }

    private fun readHeader(input: InputStream): String? {
        val bytes = ByteArray(16 * 1024)
        for (i in bytes.indices) {
            val value = input.read()
            if (value < 0) return null
            bytes[i] = value.toByte()
            if (i >= 3 && value == 10 && bytes[i - 1] == 13.toByte() &&
                bytes[i - 2] == 10.toByte() && bytes[i - 3] == 13.toByte()
            ) return String(bytes, 0, i - 3, Charsets.US_ASCII)
        }
        return null
    }

    private fun OutputStream.headers(status: String, type: String? = null, length: Long = 0, range: String? = null) {
        val response = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Connection: close\r\nCache-Control: no-store\r\nAccept-Ranges: bytes\r\n")
            append("Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Range, Content-Type\r\n")
            append("Access-Control-Expose-Headers: Content-Length, Content-Range, Accept-Ranges\r\n")
            append("Access-Control-Allow-Private-Network: true\r\nReferrer-Policy: no-referrer\r\n")
            if (type != null) append("Content-Type: $type\r\n")
            if (range != null) append("Content-Range: $range\r\n")
            append("Content-Length: $length\r\n\r\n")
        }
        write(response.toByteArray(Charsets.US_ASCII))
    }

    private companion object { const val MAX_CLIENTS = 6 }
}
