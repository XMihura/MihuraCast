package dev.luma.cast

import dev.luma.cast.media.*
import dev.luma.cast.playback.*
import dev.luma.cast.playback.Transport.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TrackPlaybackTest {
    @get:Rule val temp = TemporaryFolder()
    private val english = AudioTrack(2, "en", "", "ac3", 6)
    private val spanish = AudioTrack(4, "es", "Doblaje", "aac", 2)
    private val movie = Video("content://movie/42", "Film.mkv", 22_000_000_000L, 8_400_000,
        3840, 2160, "matroska,webm", "hevc", "ac3", "yuv420p10le", 24.0,
        audioChannels = 6, audioTracks = listOf(english, spanish), modified = 123)
    private val playing = PlayerState(video = movie, link = Link.CONNECTED, destination = Destination.CAST,
        phase = Phase.PLAYING, duration = movie.durationMs)

    @Test fun onlyRefreshVisibleSubtitlesWhenTheLoadedStyleDiffers() {
        val track = Captions(SubtitleTrack(5, "es", "Spanish", "subrip"), "WEBVTT\n\n".toByteArray())
        val original = SubtitleStyle()
        val next = original.copy(preset = SubtitlePreset.TARANTINO)
        val options = PlaybackOptions(captions = track, subtitleStyle = next)
        val visible = playing.copy(options = options)
        assertTrue(visible.needsSubtitleRefresh(original))
        assertTrue(visible.copy(phase = Phase.PAUSED).needsSubtitleRefresh(original))
        assertTrue(visible.needsSubtitleRefresh(next.copy(size = SubtitleSize.LARGE)))
        assertFalse(visible.needsSubtitleRefresh(next))
        for (state in listOf(
            playing, visible.copy(options = options.copy(showCaptions = false)),
            visible.copy(destination = Destination.BROWSER), visible.copy(destination = null),
            visible.copy(phase = Phase.BUFFERING), visible.copy(recovering = true),
            visible.copy(loadingCaptions = true), visible.copy(switchingAudio = true),
        )) assertFalse(state.needsSubtitleRefresh(original))
    }

    @Test fun audioUsesAbsoluteStreamIndexAndSelectedCodec() {
        assertEquals(english, movie.selectedAudio)
        assertEquals(Mode.AUDIO, movie.playbackMode(Destination.CAST))
        val next = movie.withAudio(spanish)
        assertEquals(4, next.audioIndex)
        assertEquals(Mode.REMUX, next.playbackMode(Destination.CAST))
        assertEquals(Mode.COMPATIBLE, next.playbackMode(Destination.CAST, Profile.COMPATIBLE))
        assertEquals(Mode.TRANSCODE, next.playbackMode(Destination.CAST, rotation = 90))
        val mp4 = next.copy(name = "film.mp4", format = "mov,mp4", frameRate = 60.0)
        assertEquals(Mode.REMUX, mp4.playbackMode(Destination.CAST))
        assertFalse(mp4.supportsSmoothPlayback)
        assertThrows(IllegalArgumentException::class.java) { movie.withAudio(spanish.copy(index = 8)) }
    }

    @Test fun remoteActionsAreValidOnlyOnAnOwnedReadyCast() {
        assertTrue(PlayerState().controls().isEmpty())
        assertEquals(listOf(BACK, PAUSE, FORWARD, STOP), playing.controls())
        assertEquals(listOf(BACK, PLAY, FORWARD, STOP), playing.copy(phase = Phase.PAUSED).controls())
        assertEquals(listOf(PAUSE, STOP), playing.copy(duration = 0).controls())
        for (state in listOf(playing.copy(phase = Phase.PREPARING), playing.copy(phase = Phase.BUFFERING),
            playing.copy(destination = Destination.BROWSER), playing.copy(recovering = true),
            playing.copy(link = Link.RECONNECTING))) {
            assertEquals(listOf(STOP), state.controls())
            assertFalse(state.canChangeTracks)
        }
        assertTrue(playing.canChangeTracks)
        assertFalse(playing.copy(switchingAudio = true).canChangeTracks)
        assertTrue(playing.copy(switchingAudio = true).controls().contains(PAUSE))
    }

    @Test fun boundariesFollowRealKeyframesAndFoldShortTails() {
        val timeline = DashTimeline(listOf(21, 2_023, 4_025, 4_025, 10_996, 11_980, 12_300), 12_300)
        assertEquals(listOf(0L, 4_025L, 10_996L, 12_300L), timeline.starts)
        assertEquals(12_300L, (0 until timeline.count).sumOf { timeline.length(it) })
        val longGop = DashTimeline(listOf(0L, 24_000L), 28_000)
        assertEquals(listOf(0L, 24_000L, 28_000L), longGop.starts)
        for (times in listOf(emptyList(), listOf(0L), listOf(0L, 34_000L), listOf(0L, 4_000L, 200L),
            listOf(510L, 10_000L))) {
            assertThrows(IllegalArgumentException::class.java) { DashTimeline(times, 38_000) }
        }
    }

    @Test fun cacheReusesOnlyCompletedMatchingTracksAndExpiresIdleEntries() = runBlocking {
        val cache = PreparedCache(temp.root, this, ttlMs = 80)
        val original = cache.acquire(movie, Mode.AUDIO)
        original.resolve("movie.mp4").writeText("complete")
        cache.release(original, movie, Mode.AUDIO, completed = true)
        assertEquals(original, cache.acquire(movie, Mode.AUDIO))
        delay(120)
        assertTrue(original.isDirectory) // no active stream can expire
        cache.release(original, movie, Mode.AUDIO, completed = true)
        val changed = cache.acquire(movie.withAudio(spanish), Mode.REMUX)
        assertNotEquals(original, changed)
        assertFalse(original.exists())
        cache.release(changed, movie.withAudio(spanish), Mode.REMUX, completed = false)
        assertFalse(changed.exists())
        val compat = cache.acquire(movie, Mode.COMPATIBLE, rotation = 90)
        compat.resolve("movie.mp4").writeText("complete")
        cache.release(compat, movie, Mode.COMPATIBLE, completed = true, rotation = 90)
        assertEquals(compat, cache.acquire(movie, Mode.COMPATIBLE, rotation = 90))
        cache.release(compat, movie, Mode.COMPATIBLE, completed = true, rotation = 90)
        val unrotated = cache.acquire(movie, Mode.COMPATIBLE, rotation = 0)
        assertNotEquals(compat, unrotated)
        assertFalse(compat.exists())
        cache.release(unrotated, movie, Mode.COMPATIBLE, completed = false, rotation = 0)
        val first = cache.acquire(movie, Mode.AUDIO)
        cache.release(first, movie, Mode.AUDIO, completed = true)
        val modified = movie.copy(modified = 124)
        val second = cache.acquire(modified, Mode.AUDIO)
        assertNotEquals(first, second)
        assertFalse(first.exists())
        cache.release(second, modified, Mode.AUDIO, completed = true)
        withTimeout(3_000) { while (second.exists()) delay(10) }
    }

    @Test fun malformedIndexAndFragmentAreRejected() {
        val file = temp.newFile().apply { writeBytes(ByteArray(512)) }
        assertThrows(IllegalArgumentException::class.java) { FileChannel.open(file.toPath()).use { Matroska(it) } }
        assertThrows(IllegalArgumentException::class.java) { positionFragment(file, 1, 5000, 5000, false) }
    }

    @Test fun indexBeyondFourGiBDoesNotReadTheMoviePayload() = runBlocking {
        // A virtual SeekHead and Cues 22 GB apart. Any sequential read fails immediately.
        fun hex(data: String) = data.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val gap = 22_000_000_000L
        val start = hex("1a45dfa3 80 18538067 ff")
        val header = start + hex("114d9b74 95 4dbb 92 53ab 84 1c53bb6b 53ac 88") +
            ByteBuffer.allocate(8).putLong(gap).array() +
            hex("1549a966 80 1654ae6b 88 ae 86 d7 81 01 83 81 01 1f43b675 80")
        val end = hex("1c53bb6b 96 bb 88 b3 81 00 b7 83 f7 81 01 bb 8a b3 83 800000 b7 83 f7 81 01")
        var reads = 0
        val index = Matroska(start.size + gap + end.size) { buffer, at ->
            reads++
            val data = when (at) {
                0L -> header
                start.size + gap -> end
                else -> error("Unexpected read at $at")
            }
            buffer.put(data)
            data.size
        }
        assertEquals(listOf(0L, 8_388_608L), index.keyframes())
        assertEquals(2, reads)
    }

    @Test fun indexedMovieFindsSeekPointsAndText(): Unit = runBlocking {
        val sample = File("src/androidTest/assets/multitrack.mkv")
        FileChannel.open(sample.toPath()).use { channel ->
            val index = Matroska(channel)
            assertEquals(listOf(0L, 2002L, 4004L), index.keyframes().take(3))
            assertTrue("¡Segundo!" in index.subtitles(3).decodeToString())
            assertThrows(IllegalArgumentException::class.java) { runBlocking { index.subtitles(0) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { index.subtitles(99) } }
        }
    }

    @Test fun chainedSeekHeadLocatesCuesAndTextTrackIdAvoidsInBandCollision(): Unit = runBlocking {
        assertTrue(CastGateway.TEXT_TRACK >= 1000L)
        fun hex(data: String) = data.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val secondHeadPos = 1_000_000L
        val cuesPos = 2_000_000L
        val start = hex("1a45dfa3 80 18538067 ff")
        // Primary SeekHead points to a secondary SeekHead, which points to Cues.
        val header = start + hex("114d9b74 95 4dbb 92 53ab 84 114d9b74 53ac 88") +
            ByteBuffer.allocate(8).putLong(secondHeadPos).array() +
            hex("1549a966 80 1654ae6b 88 ae 86 d7 81 01 83 81 01 1f43b675 80")
        val secondHead = hex("114d9b74 95 4dbb 92 53ab 84 1c53bb6b 53ac 88") +
            ByteBuffer.allocate(8).putLong(cuesPos).array()
        val cues = hex("1c53bb6b 8a bb 88 b3 81 00 b7 83 f7 81 01")
        val index = Matroska(start.size + cuesPos + cues.size) { buffer, at ->
            val data = when (at) {
                0L -> header
                start.size + secondHeadPos -> secondHead
                start.size + cuesPos -> cues
                else -> error("Unexpected read at $at")
            }
            buffer.put(data)
            data.size
        }
        assertEquals(listOf(0L), index.keyframes())
    }
}
