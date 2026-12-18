package app.grandvisor

import app.grandvisor.cast.CastMapCoverage
import app.grandvisor.cast.local.CastTimingClockProbe
import org.junit.Assert.*
import org.junit.Test

class B972R4PolicyTest {
    @Test fun schedulerCountersUseCpuAndQueueNanosecondsWhenAvailable() {
        assertEquals(MainThreadSchedule(120,340), MainThreadSchedule.parse("120   340  4"))
        assertNull(MainThreadSchedule.parse("-1 300 2"))
        assertNull(MainThreadSchedule.parse("unavailable"))
    }

    @Test fun mailboxReportsReplacedFramesWithoutBuildingABacklog() {
        val mailbox = OverlayLatestFrame<Int>()
        assertFalse(mailbox.publish(1))
        repeat(1000) { assertTrue(mailbox.publish(it + 2)) }
        assertEquals(1001, mailbox.take())
        assertNull(mailbox.take())
        assertFalse(mailbox.publish(8))
        assertEquals(8, mailbox.take())
    }
    @Test fun oneMainHeartbeatPerStallAndRecovery() {
        val p = MainThreadStallPolicy()
        assertEquals(MainThreadStallPolicy.Event.POST, p.poll(0, true))
        assertEquals(MainThreadStallPolicy.Event.WAIT, p.poll(999, false))
        assertEquals(MainThreadStallPolicy.Event.STALL, p.poll(1000, false))
        assertEquals(MainThreadStallPolicy.Event.WAIT, p.poll(5000, false))
        assertEquals(MainThreadStallPolicy.Event.RECOVERED, p.poll(6000, true))
        assertEquals(MainThreadStallPolicy.Event.POST, p.poll(6250, true))
        // An acknowledged callback wins even if the background timer ran late.
        assertEquals(MainThreadStallPolicy.Event.WAIT, p.poll(9000, true))
    }
    @Test fun coverageReportsBothSidesAndUsesActualMeasuredIntervals() {
        assertEquals(19_900L, CastMapCoverage.sampleWindowStart(20_000, true, 1f))
        assertEquals(19_850L, CastMapCoverage.sampleWindowStart(20_000, true, 1.5f))
        assertEquals(20_000L, CastMapCoverage.sampleWindowStart(20_000, false, 1f))
        assertEquals(0L, CastMapCoverage.sampleWindowStart(10, true, 1f))
        assertFalse(CastMapCoverage.coverage(20_000, 21_200, 6).expired)
        assertTrue(CastMapCoverage.coverage(20_000, 21_201, 6).expired)
        assertTrue(CastMapCoverage.coverage(20_000, 19_699, 6).startsAhead)
        assertFalse(CastMapCoverage.coverage(20_000, 19_700, 6).startsAhead)
        assertFalse(CastMapCoverage.coverage(20_000, 50_000, 0).expired)
    }
    @Test fun clockControlTransitionRetiresInFlightReplyAndWrongStateSample() {
        var now = 100L
        val probe = CastTimingClockProbe { now }
        val first = requireNotNull(probe.request("a", 0))
        val old = requireNotNull(CastTimingClockProbe.reply(first, "a", 0, 20_000, true, 1f))
        probe.invalidate()
        val second = requireNotNull(probe.request("a", 0))
        now += 40
        assertFalse(probe.accept(old, "a", 0))
        val fresh = requireNotNull(CastTimingClockProbe.reply(second, "a", 0, 25_000, true, 1f))
        assertTrue(probe.accept(fresh, "a", 0))
        // A live rolling-window duration is not the absolute media position.
        assertEquals(25_020L, probe.position("a", 0, true, 1f, 1_000))
        assertNull(probe.position("a", 0, false, 1f, 1_000))
        assertNull(probe.position("a", 0, true, 1f, 1_000))
    }
    @Test fun malformedBooleanCannotBeAcceptedAsPausedClock() {
        var now = 100L
        val probe = CastTimingClockProbe { now }
        val request = requireNotNull(probe.request("a", 0))
        now += 10
        val reply = requireNotNull(CastTimingClockProbe.reply(request, "a", 0, 100, true, 1f))
        reply.put("running", "true")
        assertFalse(probe.accept(reply, "a", 0))
        assertNull(probe.position("a", 0, true, 1f, 1000))
    }
}
