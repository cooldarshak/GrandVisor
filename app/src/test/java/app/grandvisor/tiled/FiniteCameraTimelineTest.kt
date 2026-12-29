package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class FiniteCameraTimelineTest {
    private val duration = 5_760_000L

    @Test fun farFutureTransitionsEnterTheGuardOnlyWhenPlaybackApproaches() {
        fun last(group: Int) = FiniteCameraTimeline.guardLast(group, 1_250) { it * duration }
        // Actual #175 preflight anchors for selections 42 and 55.
        for ((first, conflict) in listOf(251 to 421, 263 to 1196)) {
            assertTrue(last(first) < conflict)
            assertTrue(last(conflict - 17) < conflict)
            assertTrue(last(conflict - 16) >= conflict)
        }
        assertEquals(1249, last(1249))
        assertEquals(1249, last(1240))
        assertEquals(451, FiniteCameraTimeline.guardLast(0, 500) { it * 200_000L })
        assertEquals(1, FiniteCameraTimeline.guardLast(0, 2) { it * (Long.MAX_VALUE - 1) })
    }

    @Test fun addingACameraWithAnUnmatched421TransitionIsUnsafeBeforeClaim() {
        // Model a finite replay with seven aligned tracks and two new ones.
        // Sequence offsets are arbitrary per playlist, even for aligned media.
        fun period(group: Int, lane: Int): Int = 3 * lane + if (lane == 8 && group >= 421) 1 else 0
        fun conflict(anchor: Int, group: Int, lane: Int) = FiniteCameraTimeline.conflict(
            period(group, 0), period(anchor, 0), period(group, lane), period(anchor, lane),
            duration, duration, gap = false, hasInit = true)
        fun firstUnsafe(anchor: Int, feeds: Int) = (anchor..422).firstOrNull { group ->
            (0 until feeds).any { lane -> conflict(anchor, group, lane) != null }
        }
        assertNull(firstUnsafe(417, 7))
        assertEquals(421, firstUnsafe(417, 9))
        assertNull(conflict(418, 420, 8))
        assertEquals(FiniteCameraTimeline.Conflict.PERIOD, conflict(418, 421, 8))
        assertEquals(FiniteCameraTimeline.Conflict.PERIOD, conflict(418, 422, 8))
        // A new session opened later independently proves its new CMAF input.
        assertNull(firstUnsafe(421, 9))
    }

    @Test fun synchronizedTransitionsStillRequireAnIntactTimeAndMap() {
        fun conflict(us: Long = duration, gap: Boolean = false, init: Boolean = true) =
            FiniteCameraTimeline.conflict(5, 4, 27, 26, duration, us, gap, init)
        assertNull(conflict())
        assertNull(conflict(duration + 1_000L))
        assertEquals(FiniteCameraTimeline.Conflict.DURATION, conflict(duration - 1_001L))
        assertEquals(FiniteCameraTimeline.Conflict.DURATION, conflict(0L))
        assertEquals(FiniteCameraTimeline.Conflict.GAP, conflict(gap = true))
        assertEquals(FiniteCameraTimeline.Conflict.MISSING_INIT, conflict(init = false))
    }

    @Test fun rendererAdvanceCanRetireOnlyAStillUnclaimedTarget() {
        val route = ArchiveVideoSplice<Any>()
        val cut = ArchiveVideoSplice.Spec(Any(), 418, 2_409_600_000L, 2_413_440_000L,
            setOf(0), adaptive = true, internalCut = true)
        val positionMs = 2_409_100L
        fun passed(read: Long) = ArchiveCameraChange.passedBeforeClaim(cut.startUs, positionMs, read)
        assertTrue(route.arm(cut))
        assertFalse(passed(-1L))
        assertFalse(passed(cut.startUs - 1))
        assertTrue(passed(cut.startUs))
        assertTrue(ArchiveCameraChange.passedBeforeClaim(cut.startUs, cut.startUs / 1_000L, -1L))
        assertTrue(route.cancelBeforeRead(cut.source))
        val next = cut.copy(startUs = cut.startUs + 1_920_000L)
        assertTrue(route.arm(next))
        assertEquals(next.group, route.discardFrom())
        assertSame(next.source, route.claimBoundary(next.group, next.startUs))
        assertTrue(ArchiveCameraChange.passedBeforeClaim(next.startUs, positionMs, next.startUs))
        assertFalse(route.cancelBeforeRead(next.source))
        route.opened(next.source, next.group, 33L)
        assertTrue(route.submitted(next.startUs, 34L))
        assertNotNull(route.publish(next.source))
    }
}
