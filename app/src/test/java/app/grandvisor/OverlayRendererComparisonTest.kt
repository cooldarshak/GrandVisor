package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OverlayRendererComparisonTest {
    @Test fun identicalFramesDoNotRequeueButOutputRecreationDoes() {
        val gate = OverlayFrameDedup<List<Int>>()
        val original = listOf(1, 2, 3)
        assertTrue(gate.needsSubmission(original))
        gate.markSubmitted(original)
        repeat(1000) { assertFalse(gate.needsSubmission(listOf(1, 2, 3))) }
        assertTrue(gate.needsSubmission(listOf(3, 2, 1)))
        assertTrue(gate.needsSubmission(listOf(1, 2)))
        gate.invalidate()
        assertTrue(gate.needsSubmission(original))
    }
    @Test fun layoutRevisionTracksEmptyToFirstRowAndResizeWithoutScroll() {
        val clock = OverlayLayoutRevision()
        val empty = Any(); val first = Any(); val resize = Any()
        val initial = clock.observe(empty)
        assertEquals(initial, clock.observe(empty))
        assertEquals(initial + 1, clock.observe(first))
        assertEquals(initial + 1, clock.observe(first))
        assertEquals(initial + 2, clock.observe(resize))
    }
    @Test fun ordinaryTowerBaseCropsOnlyTransparentUnusedColumns() {
        for (width in listOf(181, 361, 722, 1083)) {
            val unit = width / 361f
            val right = towerSpriteBaseRight(width, unit, false, false)
            assertTrue(right >= 201f * unit)
            assertTrue(right < width)
            assertEquals(width, towerSpriteBaseRight(width, unit, true, false))
            assertEquals(width, towerSpriteBaseRight(width, unit, false, true))
        }
    }
    @Test fun existingUsersStayOnControlAndAllModesRoundTrip() {
        assertEquals(OverlayRendererMode.COMPOSE, OverlayRendererMode.fromPreference(null))
        assertEquals(OverlayRendererMode.COMPOSE, OverlayRendererMode.fromPreference("unsupported"))
        OverlayRendererMode.entries.forEach { assertEquals(it, OverlayRendererMode.fromPreference(it.name)) }
    }
    @Test fun terminalMailboxCannotBeReopenedByRacingPublisher() {
        repeat(50) {
            val queue = OverlayLatestFrame<Int>()
            val start = java.util.concurrent.CountDownLatch(1)
            val writer = Thread {
                start.await()
                repeat(1_000) { queue.publish(it) }
            }
            writer.start()
            start.countDown()
            queue.close()
            writer.join(2_000)
            assertFalse(writer.isAlive)
            queue.clear()
            assertFalse(queue.publish(5))
            assertFalse(queue.hasFrame())
            assertNull(queue.take())
        }
    }
    @Test fun latestFrameWinsAndPauseDoesNotReplayOldFrames() {
        val queue = OverlayLatestFrame<Int>()
        repeat(10_000) { queue.publish(it) }
        assertTrue(queue.hasFrame())
        assertEquals(9_999, queue.take())
        assertFalse(queue.hasFrame())
        assertNull(queue.take())
        queue.publish(1); queue.clear()
        assertNull(queue.take())
    }
}
