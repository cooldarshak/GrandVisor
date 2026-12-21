package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

class AvcLaterCutTest {
    private fun plan(period: Long = 20_000L, prefix: Int = 48, tail: Int = 50, bytes: Long = 500L) =
        AvcFragmentTiming.Plan(period, maxOf(prefix, tail), listOf(
            AvcFragmentTiming.Group(0L, prefix, bytes),
            AvcFragmentTiming.Group(period * prefix, tail, bytes + 100L)
        ))

    @Test fun finalAlignedGroupUsesOriginalClockAcrossDifferentWireSizes() {
        val lanes = List(8) { plan(bytes = 10_000L * (it + 1)) }
        val cut = requireNotNull(AvcHlsSegments.laterCut(40_000_000L, 41_960_000L, lanes))
        assertEquals(40_960_000L, cut.cutUs)
        assertEquals(41_960_000L, cut.groupEndUs)
        assertEquals(cut.endUs, cut.groupEndUs)
        assertTrue(cut.matchesExit(null))
        assertFalse(cut.matchesExit(cut.endUs))
        val slower = plan(40_000L, 24, 25)
        assertEquals(AvcHlsSegments.LaterCut(0L, 1_960_000L, 40_000L, listOf(24, 25)),
            AvcHlsSegments.laterCut(0L, 1_960_000L, listOf(slower, slower)))
    }

    private fun schedule(vararg frames: Int): AvcFragmentTiming.Plan {
        var offset = 0L
        val groups = frames.map { count ->
            AvcFragmentTiming.Group(offset, count, 500L).also { offset += count * 20_000L }
        }
        return AvcFragmentTiming.Plan(20_000L, frames.max(), groups)
    }

    @Test fun multiGroupParentProbesOnlyFirstInternalIdrAndRequiresNextSync() {
        val plan = schedule(32, 32, 32)
        val other = plan.copy(groups = plan.groups.map { it.copy(sampleWireBytes = 700L) })
        val cut = requireNotNull(AvcHlsSegments.laterCut(8_000_000L, 9_920_000L, listOf(plan, other)))
        assertEquals(8_640_000L, cut.cutUs)
        assertEquals(9_280_000L, cut.groupEndUs)
        assertEquals(9_920_000L, cut.endUs)
        assertTrue(cut.matchesExit(9_280_000L))
        assertFalse(cut.matchesExit(null))
        assertFalse(cut.matchesExit(9_280_001L))
        assertFalse(cut.matchesExit(cut.endUs))
    }

    @Test fun suffixMustAgreeEvenWhenProbedGroupAndParentEndMatch() {
        val plan = schedule(32, 32, 20, 12)
        val changed = schedule(32, 32, 16, 16)
        fun cut(other: AvcFragmentTiming.Plan) =
            AvcHlsSegments.laterCut(0L, 1_920_000L, listOf(plan, other))
        assertNull(cut(changed))
        assertNull(cut(schedule(32, 32, 32)))
        assertNull(cut(plan.copy(groups = plan.groups.mapIndexed { i, group ->
            if (i == 3) group.copy(startUs = group.startUs + 1L) else group
        })))
        val old = requireNotNull(cut(plan))
        val proposed = requireNotNull(AvcHlsSegments.laterCut(0L, 1_920_000L, listOf(changed, changed)))
        assertFalse(old == proposed)
    }

    @Test fun shortParentBoundIncludesPreviousLongestTwoGroupStream() {
        val longest = plan(40_000L, 100, 100)
        assertTrue(AvcHlsSegments.laterCut(0L, 8_000_000L, listOf(longest, longest)) != null)
        val longer = schedule(100, 100, 100, 100, 2)
        assertNull(AvcHlsSegments.laterCut(0L, 8_040_000L, listOf(longer, longer)))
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
