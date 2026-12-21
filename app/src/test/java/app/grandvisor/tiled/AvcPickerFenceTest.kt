package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class AvcPickerFenceTest {
    private fun parent(start: Long, cameras: List<Int> = listOf(3, 7)) =
        AvcHlsSegments.Unread(start, 1_700_000_000_000_000L + start, 2_000_000L, cameras)

    @Test fun onlyOneUnsampledParentIsVisibleAcrossLookaheadTurns() {
        val fence = AvcHlsSegments.PickerFence()
        val first = requireNotNull(fence.begin(2_000_000L))
        val cameras = mutableListOf(3, 7)
        val current = parent(first.startUs, cameras)
        val successor = parent(4_000_000L)
        assertNull(fence.snapshot())
        fence.fetching(first, successor)
        assertNull(fence.snapshot())
        val before = System.nanoTime()
        fence.fetching(first, current)
        cameras.reverse()
        assertSame(current, fence.snapshot())
        assertTrue(current.publishedNs in before..System.nanoTime())
        assertEquals(listOf(3, 7), current.cameras)
        fence.advance(first, successor.startUs, successor)
        assertSame(current, fence.snapshot())
        fence.sampled(first)
        fence.fetching(first, current)
        assertNull(fence.snapshot())
        fence.advance(first, successor.startUs, successor)
        assertSame(successor, fence.snapshot())
        val second = requireNotNull(fence.begin(successor.startUs))
        assertNull(fence.snapshot())
        val selected = parent(second.startUs)
        fence.fetching(second, selected)
        fence.sampled(first)
        assertSame(selected, fence.snapshot())
        fence.sampled(second)
        fence.advance(second, 6_000_000L, null)
        assertNull(fence.snapshot())
        assertNull(fence.begin(8_000_000L))
        assertNull(fence.begin(6_000_000L))
    }

    @Test fun retirementWhileReadingOrSamplingRejectsLatePublication() {
        for (sampling in listOf(false, true)) {
            val fence = AvcHlsSegments.PickerFence()
            val turn = requireNotNull(fence.begin(2_000_000L))
            fence.fetching(turn, parent(turn.startUs))
            if (sampling) fence.sampled(turn)
            fence.retire()
            fence.fetching(turn, parent(turn.startUs))
            assertNull(fence.snapshot())
            fence.sampled(turn)
            fence.advance(turn, 4_000_000L, parent(4_000_000L))
            assertNull(fence.snapshot())
            assertNull(fence.begin(4_000_000L))
        }
    }
}
