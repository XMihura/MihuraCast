package dev.luma.cast.media

import android.content.Context
import dev.luma.cast.network.Resource
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Keep each GOP intact. A fixed six-second cut would break seeking into copied AVC/HEVC. */
internal class DashTimeline(keyframes: List<Long>, duration: Long) {
    val starts = buildList {
        require(duration in 1..604_800_000 && keyframes.isNotEmpty() && keyframes.first() in 0..250)
        add(0L)
        var previous = -1L
        for (time in keyframes) {
            require(time >= previous && time <= duration + 1_000)
            if (time == previous || time >= duration) continue
            previous = time
            if (time - last() >= 4_000 && duration - time >= 1_000) add(time)
        }
        add(duration)
    }
    val count = starts.size - 1
    fun length(index: Int) = starts[index + 1] - starts[index]
    init {
        require(count >= 2 && (0 until count).all { length(it) <= 30_000 })
    }
}

/**
 * DASH requests audio and video separately. One bounded FFmpeg read makes both, and
 * the TV can request any pair immediately, even if the preceding hour was never read.
 */
internal class DashStream private constructor(
    private val video: Video,
    private val mode: Mode,
    private val timeline: DashTimeline,
    private val root: File,
    private val converter: Conversion,
    private val scope: CoroutineScope,
) {
    private val writer = Mutex()
    private val origins = LongArray(2)
    private val recent = LinkedHashMap<Int, Long>(16, 0.75f, true)
    private var total = 0L

    @Synchronized private fun cached(index: Int): File? =
        if (recent[index] != null) root.resolve(index.toString()) else null

    @Synchronized private fun remember(index: Int, bytes: Long) {
        recent[index] = bytes
        total += bytes
        // Keep the initialisation data, first segment, and active neighbours.
        while ((total > MAX_CACHE || recent.size > 32) && recent.size > 4) {
            val old = recent.keys.first { it != 0 && it != index }
            total -= recent.remove(old)!!
            root.resolve(old.toString()).deleteRecursively()
        }
    }

    private suspend fun prepare(): MediaStream {
        // Recount completed segments when a just-stopped stream is reused.
        root.listFiles()?.sortedBy { it.lastModified() }?.forEach { dir ->
            val index = dir.name.toIntOrNull() ?: return@forEach
            if (index in 1 until timeline.count &&
                dir.resolve("chunk-stream0-00001.m4s").length() > 0 &&
                dir.resolve("chunk-stream1-00001.m4s").length() > 0
            ) {
                val bytes = dir.listFiles().orEmpty().sumOf { it.length() }
                synchronized(this) {
                    recent[index] = bytes
                    total += bytes
                }
            }
        }
        val first = part(0)
        val codecs = Regex("""codecs="([A-Za-z0-9.\-]*)"""").findAll(first.resolve("part.mpd").readText())
            .map { it.groupValues[1] }.toMutableList()
        require(codecs.size == 2 && codecs[1].startsWith("mp4a."))
        if (video.videoCodec == "hevc" && codecs[0].isBlank()) {
            codecs[0] = hevcCodec(first.resolve("init-stream0.m4s").readBytes())
        }
        require(codecs[0].isNotBlank())
        val manifest = Resource.bytes("application/dash+xml", manifest(codecs).toByteArray())
        return MediaStream("movie.mpd", manifest.type) { name ->
            if (name == "movie.mpd") return@MediaStream manifest
            val match = PATH.matchEntire(name) ?: return@MediaStream null
            val (track, number) = match.destructured
            val type = if (track == "0") "video/mp4" else "audio/mp4"
            if (number == "init") return@MediaStream Resource.file(type, first.resolve("init-stream$track.m4s"))
            val index = number.toInt()
            if (index !in 0 until timeline.count) return@MediaStream null
            val folder = part(index)
            if (track == "0" && index + 1 < timeline.count && cached(index + 1) == null) {
                scope.launch(Dispatchers.IO) {
                    try {
                        part(index + 1)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Retry on demand. Speculative lookahead must never abort playback.
                    }
                }
            }
            Resource.file(type, folder.resolve("chunk-stream$track-00001.m4s"))
        }
    }

    private suspend fun part(index: Int): File = cached(index) ?: writer.withLock {
        cached(index)?.let { return it }
        val folder = root.resolve(index.toString())
        val temp = root.resolve("pending")
        val last = index == timeline.count - 1
        val source = if (folder.isDirectory) folder else {
            temp.deleteRecursively()
            check(temp.mkdirs())
            converter.dash(mode, timeline.starts[index], timeline.length(index), last, temp.resolve("part.mpd"))
            temp
        }
        for (track in 0..1) {
            val file = source.resolve("chunk-stream$track-00001.m4s")
            require(file.length() in 1..MAX_PART && source.resolve("init-stream$track.m4s").length() > 0)
            require(!source.resolve("chunk-stream$track-00002.m4s").exists())
            val origin = positionFragment(file, index, timeline.starts[index], timeline.length(index),
                last, origins[track])
            if (index == 0) origins[track] = origin
        }
        if (source == temp) check(temp.renameTo(folder))
        val bytes = folder.listFiles().orEmpty().sumOf { it.length() }
        remember(index, bytes)
        folder
    }

    private fun manifest(codecs: List<String>): String {
        val timelineXml = buildString {
            for (i in 0 until timeline.count) append("""<S d="${timeline.length(i)}"/>""")
        }
        val videoRate = ((video.sourceMbps ?: 10.0) * 1_000_000).toLong().coerceIn(1, Int.MAX_VALUE.toLong())
        return buildString {
            append("""<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" profiles="urn:mpeg:dash:profile:isoff-live:2011" """)
            append("""mediaPresentationDuration="PT${Timeline.seconds(video.durationMs)}S" minBufferTime="PT2S"><Period start="PT0S">""")
            for ((id, codec) in codecs.withIndex()) {
                val kind = if (id == 0) "video" else "audio"
                val attrs = if (id == 0) """width="${video.width}" height="${video.height}" bandwidth="$videoRate""""
                    else """bandwidth="160000""""
                append("""<AdaptationSet contentType="$kind" startWithSAP="1"><Representation id="$id" mimeType="$kind/mp4" codecs="$codec" $attrs>""")
                append("""<SegmentTemplate timescale="1000" startNumber="0" initialization="$id-init.m4s" media="$id-${'$'}Number${'$'}.m4s">""")
                append("<SegmentTimeline>$timelineXml</SegmentTimeline></SegmentTemplate></Representation></AdaptationSet>")
            }
            append("</Period></MPD>")
        }
    }

    companion object {
        private const val MAX_PART = 192L * 1024 * 1024
        private const val MAX_CACHE = 384L * 1024 * 1024
        private val PATH = Regex("""([01])-(init|0|[1-9][0-9]{0,5})\.m4s""")

        suspend fun create(
            context: Context, video: Video, mode: Mode, cache: File, converter: Conversion, scope: CoroutineScope,
        ): MediaStream? {
            if (video.durationMs < 20_000 || video.audioIndex == null ||
                !(mode == Mode.AUDIO || mode == Mode.REMUX && video.audioCodec == "aac")) return null
            val root = cache.resolve("dash")
            return try {
                val timeline = video.indexed(context) { DashTimeline(keyframes(), video.durationMs) } ?: return null
                if ((video.sourceMbps ?: 0.0) * timeline.starts.zipWithNext { a, b -> b - a }.max() * 125 > MAX_PART) return null
                DashStream(video, mode, timeline, root, converter, scope).prepare()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                root.deleteRecursively()
                null // No usable index or unsupported muxer. Keep the seekable MP4 fallback.
            }
        }
    }
}

/** Some Android builds of FFmpeg leave the DASH HEVC codec string empty.
 * Recover the actual profile, compatibility flags, tier, level and constraints from hvcC. */
internal fun hevcCodec(init: ByteArray): String {
    val boxes = init.toString(Charsets.ISO_8859_1)
    val config = boxes.indexOf("hvcC")
    require(config >= 86 && config + 17 <= init.size)
    val type = boxes.substring(config - 86, config - 82)
    require(type == "hvc1" || type == "hev1")
    val data = java.nio.ByteBuffer.wrap(init, config + 4, 13)
    require(data.get().toInt() == 1)
    val flags = data.get().toInt() and 255
    val space = listOf("", "A", "B", "C")[flags ushr 6]
    val profile = flags and 31
    val compatibility = Integer.reverse(data.int).toUInt().toString(16)
    val constraints = List(6) { data.get().toInt() and 255 }.dropLastWhile { it == 0 }
    val tier = if (flags and 32 == 0) "L" else "H"
    val level = data.get().toInt() and 255
    return "$type.$space$profile.$compatibility.$tier$level" +
        constraints.joinToString("") { "." + it.toString(16).padStart(2, '0') }
}

/**
 * FFmpeg writes each standalone DASH segment's absolute time into its sidx and
 * an edit list in its own init segment. The receiver reads only the first init,
 * so move that time to tfdt and number the fragments on the common timeline.
 * Only parse boxes generated by our muxer, never search inside encoded samples.
 */
internal fun positionFragment(
    file: File, index: Int, startMs: Long, lengthMs: Long, last: Boolean, origin: Long = 0,
): Long {
    RandomAccessFile(file, "rw").use { out ->
        fun box(from: Long, end: Long, name: String): LongRange {
            var offset = from
            while (offset + 8 <= end) {
                out.seek(offset)
                val length = out.readInt()
                require(length >= 8 && offset + length <= end)
                if (out.readInt() == name.fold(0) { acc, c -> (acc shl 8) + c.code }) {
                    return (offset + 8) until (offset + length)
                }
                offset += length
            }
            error("Missing $name")
        }
        val sidx = box(0, out.length(), "sidx")
        require(sidx.last - sidx.first + 1 == 44L && out.readInt() == 0x01000000)
        out.readInt() // reference ID
        val scale = out.readInt().toLong()
        val time = out.readLong()
        require(scale > 0 && time >= 0 && kotlin.math.abs(time * 1000 / scale - startMs) <= 250)
        out.skipBytes(16)
        val durationMs = out.readInt() * 1000L / scale
        require(durationMs > 0 && (last || kotlin.math.abs(durationMs - lengthMs) <= 250))
        val moof = box(sidx.last + 1, out.length(), "moof")
        val mfhd = box(moof.first, moof.last + 1, "mfhd")
        require(mfhd.last - mfhd.first == 7L)
        out.seek(mfhd.first + 4)
        out.writeInt(index + 1)
        val traf = box(moof.first, moof.last + 1, "traf")
        // sidx is presentation time, tfdt is decode time. In an open GOP the first
        // sample may be presented several frames after the following B pictures.
        // Apply the first fragment's edit list consistently to every subsequent GOP.
        val run = box(traf.first, traf.last + 1, "trun")
        val flags = out.readInt()
        val compositionOffset = if (flags and 0x800 == 0) 0 else {
            // Skip data offset, first sample flags, duration, size and per-sample flags when present.
            val offset = run.first + 8 + 4 * (flags and 0x705).countOneBits()
            require(offset + 3 <= run.last)
            out.seek(offset)
            out.readInt()
        }
        val decodeTime = time - compositionOffset
        val tfdt = box(traf.first, traf.last + 1, "tfdt")
        require(tfdt.last - tfdt.first == 11L && out.readInt() == 0x01000000)
        out.writeLong(if (index == 0) 0 else (decodeTime - origin).also { require(it >= 0) })
        return decodeTime
    }
}
