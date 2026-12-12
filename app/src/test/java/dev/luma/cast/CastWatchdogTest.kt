package dev.luma.cast

import dev.luma.cast.media.Destination
import dev.luma.cast.playback.*
import dev.luma.cast.playback.CastWatchdog.Action.*
import dev.luma.cast.playback.Phase.*
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class CastWatchdogTest {
    private val watch = CastWatchdog(0)

    @Test fun journalKeepsOnlyRecentDiagnosticsWithFixedFields() {
        val event = CastDiagnostic(CastEvent.SUSPENDED, Link.CONNECTED, PLAYING, 320_000, false,
            httpIdleSec = 4, code = 7)
        val timestamp = Instant.parse("2026-01-01T12:00:00Z")
        val lines = CastDiagnostics.history(List(60) { "old-$it" }, timestamp, event).trimEnd().lines()
        assertEquals(24, lines.size)
        assertEquals("old-37", lines.first())
        assertEquals("2026-01-01T12:00:00Z Cast event=SUSPENDED link=CONNECTED phase=PLAYING " +
            "positionMs=320000 screenOn=false httpIdleSec=4 code=7", lines.last())
    }

    @Test fun twoMissesTriggerRecoveryButOneSlowReplyDoesNot() {
        assertFalse(watch.due(9_999))
        assertTrue(watch.due(10_000))
        assertEquals(WAIT, watch.onMiss(10_000))
        assertFalse(watch.due(14_999))
        assertTrue(watch.due(15_000))
        assertEquals(WAIT, watch.onReply(15_000, CastReport(PLAYING, 13_500)))
        assertFalse(watch.due(34_999))
        assertEquals(WAIT, watch.onMiss(35_000))
        assertEquals(RECOVER, watch.onMiss(40_000))
        watch.resetAfterReconnect(100_000)
        assertEquals(WAIT, watch.onMiss(110_000))
        assertEquals(WAIT, watch.onReply(115_000, CastReport(PLAYING, 65_000)))
    }

    @Test fun twoHoursOfPlaybackAvoidUnnecessaryReloads() {
        var checks = 0
        for (second in 0L..7200L step 5) {
            val now = second * 1_000
            if (watch.due(now)) {
                checks++
                assertEquals(WAIT, watch.onReply(now, CastReport(PLAYING, now / 2)))
            }
        }
        assertEquals(360, checks)
    }

    @Test fun anUnmovingReceiverGetsOneReloadThenStops() {
        val stuck = CastReport(PLAYING, 120_000)
        assertEquals(WAIT, watch.onReply(10_000, stuck))
        assertEquals(WAIT, watch.onReply(30_000, stuck))
        assertEquals(WAIT, watch.onReply(54_999, stuck))
        assertEquals(RELOAD, watch.onReply(55_000, stuck))
        assertEquals(WAIT, watch.onReply(99_999, stuck))
        assertEquals(STOP, watch.onReply(100_000, stuck))
    }

    @Test fun startupBufferingIsBoundedAndMotionRestoresRetryBudget() {
        val loading = CastReport(BUFFERING, 0)
        assertEquals(WAIT, watch.onReply(10_000, loading))
        assertEquals(RELOAD, watch.onReply(45_000, loading))
        assertEquals(WAIT, watch.onReply(55_000, CastReport(PLAYING, 3_000)))
        assertEquals(WAIT, watch.onReply(75_000, CastReport(PLAYING, 24_000)))
        assertEquals(RELOAD, watch.onReply(120_000, CastReport(BUFFERING, 24_000)))
    }

    @Test fun resetToZeroAfterReloadIsNotProofOfProgress() {
        val stuck = CastReport(PLAYING, 80_000)
        assertEquals(WAIT, watch.onReply(10_000, stuck))
        assertEquals(RELOAD, watch.onReply(55_000, stuck))
        assertEquals(WAIT, watch.onReply(65_000, CastReport(PLAYING, 0)))
        assertEquals(STOP, watch.onReply(110_000, CastReport(PLAYING, 0)))
    }

    @Test fun pauseAndBackwardSeekAreNotStalls() {
        val paused = CastReport(PAUSED, 80_000)
        assertEquals(WAIT, watch.onReply(10_000, paused))
        assertFalse(watch.due(69_999))
        assertTrue(watch.due(70_000))
        assertEquals(WAIT, watch.onReply(600_000, paused))
        assertEquals(WAIT, watch.onReply(660_000, CastReport(PLAYING, 80_000)))
        assertEquals(WAIT, watch.onReply(680_000, CastReport(PLAYING, 2_000)))
    }

    @Test fun reattachmentPreservesTimeAndPauseUntilARealStatusArrives() {
        val point = ResumePoint(178_345, paused = true)
        assertEquals(point, point.updated(CastReport(BUFFERING, 0)))
        assertEquals(point, point.updated(CastReport(PAUSED, 0), restoring = true))
        assertEquals(ResumePoint(178_345), point.updated(CastReport(PLAYING, -1)))
        assertEquals(ResumePoint(1200), point.updated(CastReport(PLAYING, 1200)))
        assertEquals(ResumePoint(), point.updated(CastReport(PLAYING, 0)))
        assertEquals(178_345L, point.forRetry(180_000))
        assertNull(point.forRetry(178_345))
        assertNull(ResumePoint().forRetry(100_000))
    }

    @Test fun wifiProtectionIsLimitedToLockedActiveCastOnSupportedAndroid() {
        val play = PlayerState(destination = Destination.CAST, phase = PLAYING)
        assertEquals(PowerUse.OFF, PlayerState().powerUse(true, false))
        assertEquals(PowerUse.WIFI, play.powerUse(true, false))
        assertEquals(PowerUse.STREAMING, play.powerUse(true, true))
        assertEquals(PowerUse.STREAMING, play.powerUse(false, false))
        assertEquals(PowerUse.PAUSED, play.copy(phase = PAUSED).powerUse(true, false))
        assertEquals(PowerUse.WIFI, play.copy(phase = PAUSED, recovering = true).powerUse(true, false))
        assertEquals(PowerUse.STREAMING, play.copy(destination = Destination.BROWSER).powerUse(true, false))
    }
}
