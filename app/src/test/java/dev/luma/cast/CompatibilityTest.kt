package dev.luma.cast

import dev.luma.cast.media.*
import dev.luma.cast.media.Destination.*
import dev.luma.cast.media.Profile.*
import org.junit.Assert.*
import org.junit.Test

class CompatibilityTest {
    private val movie = Video("content://test/1", "sample.mp4", 9_000_000, 60_000, 1920, 1080,
        "mov,mp4,m4a,3gp,3g2,mj2", "h264", "aac", "yuv420p", 30.0, audioChannels = 2)

    @Test fun distinguishScreensFromSpeakersWithoutBlockingUnknownReceivers() {
        assertEquals(Receiver.AUDIO_ONLY, receiverType("Speaker", true, false))
        assertEquals(Receiver.OTHER, receiverType(null, false, false))
        assertEquals(Receiver.OTHER, receiverType("Chromecast Ultra", true, true))
        assertEquals(Receiver.CHROMECAST, receiverType(" Chromecast ", true, true))
        assertEquals(Receiver.HUB, receiverType("Google Nest Hub", false, true))
        assertEquals(Receiver.HUB_MAX, receiverType("Nest Hub Max", true, true))
    }

    @Test fun originalChromecastPreservesFullHd30AndAdaptsHigherRates() {
        assertEquals(STANDARD, movie.recommendedProfile(Receiver.CHROMECAST))
        assertEquals(SMOOTH, movie.copy(frameRate = 60.0).recommendedProfile(Receiver.CHROMECAST))
        assertEquals(STANDARD, movie.copy(width = 1280, height = 720, frameRate = 59.94)
            .recommendedProfile(Receiver.CHROMECAST))
        val fourK = movie.copy(videoCodec = "hevc", width = 3840, height = 2160)
        assertEquals(COMPATIBLE, fourK.recommendedProfile(Receiver.CHROMECAST))
        assertEquals(STANDARD, fourK.recommendedProfile(Receiver.OTHER))
        assertEquals(Mode.MP4, fourK.playbackMode(CAST, STANDARD))
    }

    @Test fun smallDisplaysAndManualFallbackAreIndependentOfSmoothPlayback() {
        val fast = movie.copy(frameRate = 60.0, width = 1280, height = 720)
        assertEquals(STANDARD, fast.recommendedProfile(Receiver.HUB))
        assertEquals(COMPATIBLE, fast.recommendedProfile(Receiver.HUB_MAX))
        for (destination in Destination.entries) {
            assertEquals(Mode.COMPATIBLE, fast.playbackMode(destination, COMPATIBLE, 90))
            assertEquals(Mode.SMOOTH, fast.playbackMode(destination, SMOOTH, 90))
            assertEquals(Mode.MP4, fast.playbackMode(destination, STANDARD))
        }
    }

    @Test fun multichannelAudioGetsStereoWithoutReencodingCompatibleVideo() {
        for (destination in Destination.entries) {
            for (channels in listOf(1, 2)) {
                assertEquals(Mode.MP4, movie.copy(audioChannels = channels).playbackMode(destination))
            }
            for (channels in listOf(6, 8)) {
                val surround = movie.copy(audioChannels = channels, frameRate = 60.0, size = 900_000_000)
                assertFalse(surround.supportsSmoothPlayback)
                assertEquals(Mode.AUDIO, surround.playbackMode(destination))
            }
            assertEquals(Mode.MP4, movie.copy(audioCodec = null, audioChannels = 0).playbackMode(destination))
        }
    }

    @Test fun browserAndCastMakeDifferentCodecDecisions() {
        val hevc = movie.copy(videoCodec = "hevc", pixelFormat = "yuv420p10le")
        assertEquals(Mode.MP4, hevc.playbackMode(CAST))
        assertEquals(Mode.TRANSCODE, hevc.playbackMode(BROWSER))
        assertEquals(Mode.TRANSCODE, hevc.copy(pixelFormat = "yuv444p12le").playbackMode(CAST))
        val mp3 = movie.copy(audioCodec = "mp3")
        assertEquals(Mode.AUDIO, mp3.playbackMode(BROWSER))
        assertEquals(Mode.MP4, mp3.playbackMode(CAST))
    }

    @Test fun encoderAlternativesKeepOrientationAndRespectOlderChipsets() {
        val narrow = movie.copy(width = 2560, height = 1080)
        val sizes = narrow.encoderSizes(0)
        assertEquals(1280 to 540, sizes.first())
        assertEquals(1280 to 544, sizes[1])
        assertEquals(sizes.map { it.second to it.first }, narrow.encoderSizes(90))
        assertTrue(sizes.drop(1).all { (w, h) -> w % 16 == 0 && h % 16 == 0 && w <= 1280 && h <= 720 })
        assertEquals(listOf(160 to 96, 160 to 128), movie.copy(width = 160, height = 96).encoderSizes(0))
        assertTrue(movie.copy(height = 0).encoderSizes(0).isEmpty())
    }
}
