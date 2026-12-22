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

    @Test fun multiGroupParentStartsAtFirstInternalIdrAndRequiresNextSync() {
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

    @Test fun shortOpeningGroupsCanReachALaterSafeSyncWithoutSkippingObservations() {
        val plan = schedule(4, 8, 20, 24, 36)
        val first = requireNotNull(AvcHlsSegments.laterCut(1_000_000L, 2_840_000L, listOf(plan, plan)))
        val observed = mutableListOf<Long>()
        val runway = { start: Long, end: Long ->
            observed += start
            end == 2_840_000L && start > 1_300_000L && end - start > 500_000L
        }
        assertEquals(1_640_000L, first.firstSafeUs(true, runway))
        assertEquals(listOf(1_080_000L, 1_240_000L, 1_640_000L), observed)
        val second = requireNotNull(first.next())
        assertEquals(1_240_000L, second.cutUs)
        assertEquals(1_640_000L, second.firstSafeUs(true, runway))
        val third = requireNotNull(second.next())
        assertEquals(32, third.prefixFrames)
        assertEquals(third.cutUs, third.firstSafeUs(true, runway))
        assertTrue(third.matchesExit(2_120_000L))
        assertFalse(third.matchesExit(null))
        assertNull(third.firstSafeUs(true) { _, _ -> false })
    }

    @Test fun pendingReadExcludesCurrentSyncAndExpiresAtFinalBoundary() {
        val plan = schedule(16, 24, 40)
        val first = requireNotNull(AvcHlsSegments.laterCut(0L, 1_600_000L, listOf(plan, plan)))
        assertEquals(320_000L, first.firstSafeUs(true) { _, _ -> true })
        assertEquals(800_000L, first.firstSafeUs(false) { _, _ -> true })
        assertNull(first.firstSafeUs(false) { start, end -> end - start > 800_000L })
        val last = requireNotNull(first.next())
        assertEquals(40, last.prefixFrames)
        assertEquals(800_000L, last.firstSafeUs(true) { _, _ -> true })
        assertTrue(last.matchesExit(null))
        assertFalse(last.matchesExit(last.endUs))
        assertNull(last.firstSafeUs(false) { _, _ -> true })
        assertNull(last.next())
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
        assertNull(AvcHlsSegments.laterCut(0L, 1_960_000L, List(app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS + 1) { original }))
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
