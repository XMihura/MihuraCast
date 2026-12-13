package dev.luma.cast.media

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.core.net.toUri
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Read the Matroska SeekHead and Cues without demuxing the movie. This is an optional
 * fast path for ordinary, indexed files. Unknown layouts are left to FFmpeg.
 */
internal suspend fun <T> Video.indexed(context: Context, read: suspend Matroska.() -> T): T? {
    if ("matroska" !in format.split(',')) return null
    return try {
        val fd = context.contentResolver.openFileDescriptor(uri.toUri(), "r") ?: return null
        ParcelFileDescriptor.AutoCloseInputStream(fd).use { Matroska(it.channel).read() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

internal class Matroska(private val length: Long, private val readAt: (ByteBuffer, Long) -> Int) {
    constructor(input: FileChannel) : this(input.size(), input::read)
    private val buffer = ByteBuffer.allocate(8192).apply { limit(0) }
    private var base = 0L
    private var budget = 500_000

    private fun byte(at: Long): Int {
        if (at < base || at - base >= buffer.limit()) {
            buffer.clear()
            check(readAt(buffer, at) > 0)
            base = at
            buffer.flip()
        }
        return buffer.get((at - base).toInt()).toInt() and 255
    }

    // EBML IDs retain the leading length marker, element sizes and track numbers do not.
    private fun vint(at: Long, id: Boolean = false): Pair<Long, Int> {
        val head = byte(at)
        val n = head.countLeadingZeroBits() - 23
        require(n in 1..(if (id) 4 else 8))
        var value = (if (id) head else head and (255 ushr n)).toLong()
        for (i in 1 until n) value = (value shl 8) or byte(at + i).toLong()
        if (!id && value == (1L shl (7 * n)) - 1) value = -1
        return value to n
    }

    private inner class Element(val id: Int, val start: Long, val end: Long) {
        fun children() = sequence {
            var at = start
            while (at < end) {
                val child = element(at, end)
                yield(child)
                at = child.end
            }
        }

        fun number(): Long {
            require(end - start in 1..8)
            var value = 0L
            for (i in start until end) value = (value shl 8) or byte(i).toLong()
            return value.also { require(it >= 0) }
        }

        fun text(from: Long = start): String {
            require(end - from in 1..65_536)
            val bytes = ByteArray((end - from).toInt()) { byte(from + it).toByte() }
            return Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        }
    }

    private fun element(pos: Long, limit: Long): Element {
        require(--budget >= 0 && pos in 0 until limit)
        val (id, width) = vint(pos, id = true)
        val (size, n) = vint(pos + width)
        val start = pos + width + n
        val end = if (size == -1L && id == SEGMENT.toLong()) limit else start + size
        require(end in start..limit)
        return Element(id.toInt(), start, end)
    }

    private val segment = element(0, length).let { header ->
        require(header.id == 0x1a45dfa3)
        element(header.end, length).also { require(it.id == SEGMENT) }
    }

    private val header = segment.children().take(64).takeWhile { it.id != CLUSTER }.toList()
    private val tracks = header.first { it.id == 0x1654ae6b }.children()
        .filter { it.id == 0xae }.map { it.children().toList() }.toList()
    private val cues: Element by lazy {
        val info = header.first { it.id == 0x1549a966 }
        val scale = info.children().firstOrNull { it.id == 0x2ad7b1 }?.number() ?: 1_000_000
        require(scale == 1_000_000L) // Millisecond timestamps.
        val direct = header.firstOrNull { it.id == CUES }
        fun seekCues(head: Element, depth: Int): Element? {
            var nextHead: Long? = null
            for (seek in head.children()) {
                if (seek.id != 0x4dbb) continue
                val fields = seek.children().toList()
                val target = fields.first { it.id == 0x53ab }.number()
                val position = fields.first { it.id == 0x53ac }.number()
                if (target == CUES.toLong()) return element(segment.start + position, segment.end)
                if (depth > 0 && target == SEEK_HEAD.toLong() && nextHead == null) nextHead = position
            }
            return nextHead?.let { pos ->
                val secondary = element(segment.start + pos, segment.end)
                if (secondary.id == SEEK_HEAD) seekCues(secondary, depth - 1) else null
            }
        }
        val index = direct ?: header.filter { it.id == SEEK_HEAD }.firstNotNullOf { seekCues(it, depth = 1) }
        require(index.id == CUES && index.end - index.start <= 8 * 1024 * 1024)
        index
    }

    private suspend fun eachCue(track: Long, visit: (Long, List<Element>) -> Unit) {
        val job = currentCoroutineContext()
        for (point in cues.children()) {
            job.ensureActive()
            if (point.id != 0xbb) continue
            val entries = point.children().toList()
            val time = entries.first { it.id == 0xb3 }.number()
            for (entry in entries) {
                if (entry.id != 0xb7) continue
                val fields = entry.children().toList()
                if (fields.first { it.id == 0xf7 }.number() == track) visit(time, fields)
            }
        }
    }

    suspend fun keyframes(): List<Long> {
        val video = tracks.first { fields -> fields.first { it.id == 0x83 }.number() == 1L }
        val times = ArrayList<Long>()
        eachCue(video.first { it.id == 0xd7 }.number()) { time, _ -> times.add(time) }
        return times
    }

    /** Seek straight to the text blocks. Never scan 20 GB of video to recover a few KB of text. */
    suspend fun subtitles(index: Int): ByteArray {
        require(index in tracks.indices)
        val track = tracks[index]
        require(track.first { it.id == 0x83 }.number() == 17L)
        require(track.first { it.id == 0x86 }.text() == "S_TEXT/UTF8")
        require(track.none { it.id == 0x6d80 || it.id == 0x23314f || it.id == 0x56aa })
        val number = track.first { it.id == 0xd7 }.number()
        data class Cue(val time: Long, val cluster: Long, val offset: Long)
        val refs = ArrayList<Cue>()
        eachCue(number) { time, fields ->
            require(refs.size < 20_000 && time <= 604_800_000L)
            refs.add(Cue(time, fields.first { it.id == 0xf1 }.number(), fields.first { it.id == 0xf0 }.number()))
        }
        require(refs.isNotEmpty())
        val text = ByteArrayOutputStream()
        text.write("WEBVTT\n\n".toByteArray())
        var written = 0
        for (cue in refs) {
            currentCoroutineContext().ensureActive()
            val cluster = element(segment.start + cue.cluster, segment.end)
            require(cluster.id == CLUSTER)
            val group = element(cluster.start + cue.offset, cluster.end)
            require(group.id == 0xa0)
            val fields = group.children().toList()
            val duration = fields.first { it.id == 0x9b }.number()
            val block = fields.first { it.id == 0xa1 }
            val (id, n) = vint(block.start)
            require(id == number && duration in 1..604_800_000 && byte(block.start + n + 2) and 6 == 0)
            val line = block.text(block.start + n + 3).replace("\r\n", "\n").trimEnd('\u0000').trim()
            if (line.isEmpty()) continue
            require('\u0000' !in line && "\n\n" !in line && "-->" !in line)
            text.write(("${timestamp(cue.time)} --> ${timestamp(cue.time + duration)}\n$line\n\n").toByteArray())
            require(text.size() < MAX_BYTES)
            written++
        }
        require(written > 0)
        return text.toByteArray()
    }

    private fun timestamp(ms: Long) = String.format(Locale.ROOT, "%02d:%02d:%02d.%03d",
        ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)

    private companion object {
        const val SEGMENT = 0x18538067
        const val SEEK_HEAD = 0x114d9b74
        const val CLUSTER = 0x1f43b675
        const val CUES = 0x1c53bb6b
    }
}
