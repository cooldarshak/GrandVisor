package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TimingOverlayKeyTest {
    @Test fun repeatedLivePublicationsRetainPresentationKeyEvenWhenClockOriginChanges() {
        val owner = Any()
        val key = timingOverlayKey(owner, Any(), "session/Q", true, 1000L)
        repeat(1000) { i ->
            assertEquals(key, timingOverlayKey(owner, Any(), "session/Q", true, 1000L + i))
        }
    }

    @Test fun genuineSessionChangesResetPresentation() {
        val owner = Any()
        val source = Any()
        val key = timingOverlayKey(owner, source, "session/Q", true, 1000L)
        assertNotEquals(key, timingOverlayKey(Any(), source, "session/Q", true, 1000L))
        assertNotEquals(key, timingOverlayKey(owner, source, "session/R", true, 1000L))
        assertNotEquals(key, timingOverlayKey(owner, source, "session/Q", false, 1000L))
        val replay = timingOverlayKey(owner, source, "session/Q", false, 1000L)
        assertEquals(replay, timingOverlayKey(owner, Any(), "session/Q", false, 1000L))
        assertNotEquals(replay, timingOverlayKey(owner, source, "session/Q", false, 1001L))
        assertNotEquals(timingOverlayKey(null, source, "", true, 1000L),
            timingOverlayKey(null, Any(), "", true, 1000L))
    }

    @Test fun workerCompletionMustUseCurrentSnapshotWithinSameSessionOwner() {
        fun snapshot(live:Boolean,start:Long)=SessionTiming(
            type="Race",drivers=emptyMap(),tracks=emptyMap(),states=emptyMap(),
            outline=FloatArray(0),hasStartFinish=false,corners=emptyList(),
            startUtcMs=start,radioBase="session/R",live=live)
        val owner=Any()
        val captured=snapshot(true,1000)
        val key=currentTimingOverlayKey(owner,captured)
        assertEquals(key,currentTimingOverlayKey(owner,snapshot(true,2000)))
        assertNotEquals(key,currentTimingOverlayKey(owner,snapshot(false,1000)))
        assertNull(currentTimingOverlayKey(owner,null))
        assertNotEquals(currentTimingOverlayKey(owner,snapshot(false,1000)),currentTimingOverlayKey(owner,snapshot(false,2000)))
    }

    @Test fun loadingEvidenceThrottlesOnlyDiagnosticEmission() {
        val trace = ArchiveLoadEvidenceThrottle()
        assertTrue(trace.shouldReport(1000L, 0, -1L))
        assertFalse(trace.shouldReport(1100L, 1, 25_000_000L))
        assertTrue(trace.shouldReport(1250L, 1, 25_000_000L))
        assertFalse(trace.shouldReport(3249L, 1, 25_000_000L))
        assertTrue(trace.shouldReport(3250L, 1, 25_000_000L))
        assertTrue(trace.shouldReport(3500L, 1, -1L))
        trace.reset()
        assertTrue(trace.shouldReport(3501L, 1, -1L))
        assertTrue(trace.shouldReport(1L, 1, -1L))
    }
}
