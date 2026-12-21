package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AvcLaterCutTest {
    private fun plan(period: Long = 20_000L, prefix: Int = 48, tail: Int = 50, bytes: Long = 500L) =
        AvcFragmentTiming.Plan(period, maxOf(prefix, tail), listOf(
            AvcFragmentTiming.Group(0L, prefix, bytes),
            AvcFragmentTiming.Group(period * prefix, tail, bytes + 100L)
        ))

    @Test fun finalAlignedGroupUsesOriginalClockAcrossDifferentWireSizes() {
        val lanes = List(8) { plan(bytes = 10_000L * (it + 1)) }
        assertEquals(AvcHlsSegments.LaterCut(40_000_000L, 40_960_000L, 41_960_000L, 20_000L, 48),
            AvcHlsSegments.laterCut(40_000_000L, 41_960_000L, lanes))
        val slower = plan(40_000L, 24, 25)
        assertEquals(AvcHlsSegments.LaterCut(0L, 960_000L, 1_960_000L, 40_000L, 24),
            AvcHlsSegments.laterCut(0L, 1_960_000L, listOf(slower, slower)))
    }

    @Test fun exactParentDurationDoesNotProveASecondAlignedSync() {
        val original = plan()
        val (first, second) = original.groups
        for (invalid in listOf(
            plan(40_000L, 24, 25),
            plan(prefix = 49, tail = 49),
            original.copy(groups = listOf(first.copy(frames = 98))),
            original.copy(groups = listOf(first, second, second)),
            original.copy(groups = listOf(first.copy(startUs = 1L), second)),
            original.copy(groups = listOf(first, second.copy(startUs = 960_001L))),
            original.copy(groups = listOf(first, second.copy(sampleWireBytes = -1L))),
            original.copy(largestGroup = 49)
        )) assertNull(AvcHlsSegments.laterCut(0L, 1_960_000L, listOf(original, invalid)))
        assertNull(AvcHlsSegments.laterCut(0L, 1_960_000L, listOf(original)))
        assertNull(AvcHlsSegments.laterCut(0L, 1_960_000L, List(9) { original }))
        assertNull(AvcHlsSegments.laterCut(-1L, 1_959_999L, List(2) { original }))
        assertNull(AvcHlsSegments.laterCut(0L, 1_960_001L, List(2) { original }))
        assertNull(AvcHlsSegments.laterCut(Long.MAX_VALUE - 1, Long.MAX_VALUE, List(2) { original }))
    }

    @Test fun readForecastExpiresAtOneSourceDurationAndNeverUsesFutureSamples() {
        val measured = AvcHlsSegments.ProgrammeRead(700L, 5_000L, 2L)
        assertNull(measured.recent(4_999L))
        assertEquals(700L, measured.recent(5_000L))
        assertEquals(700L, measured.recent(6_999L))
        assertNull(measured.recent(7_000L))
        assertNull(AvcHlsSegments.ProgrammeRead(0L, 5_000L, 2L).recent(5_001L))
    }
}
