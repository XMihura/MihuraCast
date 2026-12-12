package dev.luma.cast

import dev.luma.cast.media.*
import dev.luma.cast.media.Destination.*
import dev.luma.cast.media.Mode.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackTest {
    private val mp4 = Video(
        "content://video/1", "Trip.MP4", 1_000L, 65_000, 1920, 1080,
        "mov,mp4,m4a,3gp,3g2,mj2", "h264", "aac", "yuv420p"
    )

    @Test fun compatibleTracksPreferDirectStreaming() {
        assertEquals(MP4, mp4.playbackMode(CAST, Profile.STANDARD))
        assertEquals(MP4, mp4.copy(audioCodec = null).playbackMode(BROWSER, Profile.STANDARD))
        val webm = mp4.copy(name = "clip.webm", format = "matroska,webm", videoCodec = "vp9", audioCodec = "opus")
        assertEquals(WEBM, webm.playbackMode(CAST, Profile.STANDARD))
        assertEquals(COMPATIBLE, webm.playbackMode(CAST, Profile.COMPATIBLE))
    }

    @Test fun keepCompatibleVideoWhenPossible() {
        val mkv = mp4.copy(name = "Movie.mkv", format = "matroska,webm")
        assertEquals(REMUX, mkv.playbackMode(CAST, Profile.STANDARD))
        assertEquals(AUDIO, mkv.copy(audioCodec = "dts").playbackMode(CAST, Profile.STANDARD))
        assertEquals(REMUX, mp4.copy(name = "clip.mov").playbackMode(CAST, Profile.STANDARD))
        assertEquals(REMUX, mkv.copy(name = "clip.MP4").playbackMode(CAST, Profile.STANDARD))
        assertEquals(MP4, mp4.copy(videoCodec = "hevc").playbackMode(CAST, Profile.STANDARD))
        assertEquals(TRANSCODE, mp4.copy(videoCodec = "hevc").playbackMode(BROWSER, Profile.STANDARD))
    }

    @Test fun transcodeUnsupportedVideoAndManualFallback() {
        assertEquals(TRANSCODE, mp4.copy(pixelFormat = "yuv420p10le").playbackMode(CAST, Profile.STANDARD))
        val avi = mp4.copy(name = "clip.avi", format = "avi", videoCodec = "mpeg4", audioCodec = "mp3")
        assertEquals(TRANSCODE, avi.playbackMode(CAST, Profile.STANDARD))
        assertEquals(COMPATIBLE, mp4.playbackMode(CAST, Profile.COMPATIBLE))
    }

    @Test fun cameraClipChoosesSmoothPlaybackWithOriginalQualityAvailable() {
        val camera = mp4.copy(size = 840_000_000, durationMs = 120_000, videoCodec = "hevc",
            pixelFormat = "yuv420p10le", frameRate = frameRateOf("60000/1001"))
        assertEquals(59.94, camera.frameRate, 0.01)
        assertEquals(SMOOTH, camera.playbackMode(CAST))
        assertEquals(MP4, camera.playbackMode(CAST, Profile.STANDARD))
        assertEquals(MP4, camera.copy(frameRate = 30.0).playbackMode(CAST))
        assertEquals(MP4, camera.copy(size = 95_000_000).playbackMode(CAST))
        assertEquals(SMOOTH, camera.copy(size = 95_000_000).playbackMode(CAST, Profile.SMOOTH))
    }

    @Test fun frameRateParsingDoesNotInventFrames() {
        assertEquals(59.94, frameRateOf("60000/1001"), .001)
        assertEquals(60.0, frameRateOf("60"), .0)
        listOf("", "N/A", "0/0", "1/0", "-1/1", "NaN", "Infinity").forEach {
            assertEquals(0.0, frameRateOf(it), 0.0)
        }
        assertEquals(COMPATIBLE, mp4.copy(frameRate = 30.0).playbackMode(CAST, Profile.COMPATIBLE))
        assertFalse(mp4.copy(durationMs = 0, frameRate = 60.0).preferSmoothPlayback)
        assertFalse(mp4.copy(videoCodec = "mpeg4", frameRate = 60.0).supportsSmoothPlayback)
    }

    @Test fun sourceBitrateUsesTheWholeFileAndNeedsAValidDuration() {
        val clip = mp4.copy(size = 347_100_000, durationMs = 24_000, frameRate = 60.0)
        assertEquals(115.7, checkNotNull(clip.sourceMbps), 0.001)
        assertNull(clip.copy(durationMs = 0).sourceMbps)
        assertNull(clip.copy(size = -1).sourceMbps)
        assertTrue(clip.copy(size = 72_000_000).preferSmoothPlayback)
        assertFalse(clip.copy(size = 71_999_999).preferSmoothPlayback)
    }

    @Test fun encoderSelectionUsesOutputSizeWithoutEnlargingSmallVideos() {
        assertEquals(160 to 96, mp4.copy(width = 160, height = 96).encodingSize())
        assertEquals(1280 to 720, mp4.encodingSize())
        assertEquals(406 to 720, mp4.copy(width = 1080, height = 1920).encodingSize())
        assertEquals(320 to 240, mp4.copy(width = 321, height = 241).encodingSize())
        assertNull(mp4.copy(width = 0).encodingSize())
        assertEquals(1280 to 540, mp4.copy(width = 2560, height = 1080).encodingSize())
    }

    @Test fun fractionalLastSegmentAndExactEnd() {
        val timeline = Timeline(2 * Timeline.STEP_MS + 527)
        assertEquals(3, timeline.count)
        assertEquals(Timeline.STEP_MS, timeline.startMs(1))
        assertEquals(527L, timeline.lengthMs(2))
        assertTrue(timeline.playlist().endsWith("#EXTINF:0.527,\n2.ts\n#EXT-X-ENDLIST\n"))
        assertEquals(2, Timeline(Timeline.STEP_MS * 2).count)
        val padding = Timeline(Timeline.STEP_MS + 35)
        assertEquals(1, padding.count)
        assertEquals(Timeline.STEP_MS + 35, padding.lengthMs(0))
        assertEquals(1, Timeline(1).count)
        assertThrows(IllegalArgumentException::class.java) { Timeline(0) }
    }

    @Test fun turningThePictureKeepsTheOriginalUntouched() {
        assertEquals(Mode.MP4, mp4.playbackMode(CAST))
        assertEquals(Mode.TRANSCODE, mp4.playbackMode(CAST, rotation = 90))
        assertEquals(Mode.TRANSCODE, mp4.playbackMode(BROWSER, rotation = 180))
        assertEquals(720 to 1280, mp4.encodingSize(270))
        assertEquals(1280 to 720, mp4.copy(swapsAxes = true).encodingSize(90))
        assertEquals(Mode.SMOOTH, mp4.copy(frameRate = 60.0).playbackMode(CAST, Profile.SMOOTH, 90))
    }

    @Test fun rotatedShortClipsHaveABoundedPreparationCost() {
        val short = mp4.copy(width = 640, height = 360, frameRate = 24.0, durationMs = 52_000)
        assertTrue(short.preferRotatedFile(90))
        assertTrue(short.copy(width = 360, height = 640).preferRotatedFile(270))
        assertFalse(short.preferRotatedFile(0))
        assertFalse(short.copy(durationMs = 60_001).preferRotatedFile(90))
        assertFalse(short.copy(width = 1280, height = 720).preferRotatedFile(90))
        assertFalse(short.copy(frameRate = 0.0).preferRotatedFile(180))
        assertFalse(short.copy(frameRate = 60.0).preferRotatedFile(180))
        assertFalse(short.copy(width = 3840, height = 2160, durationMs = 1_000).preferRotatedFile(90))
    }

    @Test fun subtitleLanguagesAndPlaybackRanges() {
        assertEquals("es", languageTag("spa"))
        assertEquals("en", languageTag("eng"))
        assertEquals("und", languageTag("invalid\""))
        assertEquals("und", languageTag(null))
        assertThrows(IllegalArgumentException::class.java) { PlaybackOptions(speed = 0.0) }
        assertThrows(IllegalArgumentException::class.java) { PlaybackOptions(rotation = -5) }
    }

    @Test fun subtitleEncodingsPreserveAccentsAndSkipTheByteOrderMark() {
        val text = "¡Acción!\r\nLínea nº 2"
        assertEquals(text, subtitleText(text.toByteArray()))
        assertEquals(text, subtitleText(("\uFEFF" + text).toByteArray()))
        assertEquals(text, subtitleText(text.toByteArray(Charsets.UTF_16)))
        assertEquals(text, subtitleText(text.toByteArray(charset("windows-1252"))))
    }

    @Test fun emptyOrBinarySubtitleFilesAreRejectedBeforeConversion() {
        for (text in listOf("", "\uFEFF", "  \r\n ", "a\u0000b")) {
            assertThrows(IllegalArgumentException::class.java) { subtitleText(text.toByteArray()) }
        }
    }

    @Test fun formatDurations() {
        assertEquals("0:00", clockTime(-2))
        assertEquals("1:05", clockTime(65_944))
        assertEquals("12:03:59", clockTime(43_439_000))
    }
}
