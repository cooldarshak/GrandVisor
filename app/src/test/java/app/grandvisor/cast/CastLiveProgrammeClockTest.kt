package app.grandvisor.cast

import app.grandvisor.ManifestProtocol
import app.grandvisor.tiled.CmafWindowTiming
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CastLiveProgrammeClockTest {
    private val utcBaseMs = 1_700_000_000_000L
    private val clock = CastLiveProgrammeClock(utcBaseMs, dashOffsetMs = 2_000L, hlsOffsetMs = -utcBaseMs)

    @Test fun localWindowRolloverKeepsTheSameProgrammePosition() {
        assertEquals(7_000L, clock.fromLocalWindow(utcBaseMs, 7_000L))
        assertEquals(7_000L, clock.fromLocalWindow(utcBaseMs + 6_000L, 1_000L))
        assertNull(clock.fromLocalWindow(null, 7_000L))
        assertNull(clock.fromLocalWindow(utcBaseMs - 2_000L, 1_000L))
    }

    @Test fun dashAndHlsCoverageMapToTheReceiversProgrammeClock() {
        val dash = CmafWindowTiming(5_000_000L, 7_000_000L)
        val hls = CmafWindowTiming((utcBaseMs + 7_000L) * 1_000L, (utcBaseMs + 9_000L) * 1_000L)
        val programme = CmafWindowTiming(7_000_000L, 9_000_000L)
        assertEquals(5_000L, clock.dashPosition(7_000L))
        assertEquals(utcBaseMs + 7_000L, clock.hlsPosition(7_000L))
        assertEquals(programme, clock.windowOnProgrammeClock(dash, ManifestProtocol.DASH))
        assertEquals(programme, clock.windowOnProgrammeClock(hls, ManifestProtocol.HLS))
        assertNull(clock.windowOnProgrammeClock(dash, ManifestProtocol.UNKNOWN))
    }

    @Test fun exactDashBoundaryKeepsSubMillisecondTimingAndThePublicationOrigin() {
        val programmeUs = 7_000_125L
        val sourceUs = clock.dashSourceTimeUs(programmeUs)
        assertEquals(5_000_125L, sourceUs)
        assertEquals(utcBaseMs + 2_000L, clock.dashPublicationOriginMs)
        assertEquals(utcBaseMs * 1_000L + programmeUs, clock.dashPublicationOriginMs * 1_000L + sourceUs)
        val source = CmafWindowTiming(sourceUs, sourceUs + 2_000_000L)
        assertEquals(programmeUs, clock.windowOnProgrammeClock(source, ManifestProtocol.DASH)?.startUs)
    }
}
