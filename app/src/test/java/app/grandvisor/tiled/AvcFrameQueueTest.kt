package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class AvcFrameQueueTest {
    private fun frame(time: Long, lane: Int, width: Int = 4) = AvcSequenceDecoder.Output(time, lane, width, 2)

    @Test fun reorderedMixedSizePicturesCannotPresentPartOfARow() {
        val q = AvcFrameQueue(36)
        val a = frame(0, 1)
        val b = frame(0, 2, 2)
        val c = frame(1, 1, 2)
        val d = frame(1, 2)
        q.register(listOf(a, c, b, d))
        listOf(c, d, b).forEach { f -> q.receive(f) { it.fill(f.camera.toByte()) } }
        q.drain({ true }) { _, _ -> fail() }
        assertThrows(IllegalArgumentException::class.java) { q.receive(d) {} }
        q.receive(a) { it.fill(1) }
        val times = mutableListOf<Long>()
        q.drain({ true }) { time, row ->
            times.add(time)
            assertEquals(listOf(1, 2), row.map { it.i420[0].toInt() })
            assertTrue(row.all { it.stamp.raceUs == time })
        }
        assertEquals(listOf(0L, 1L), times)
        assertTrue(q.empty)
        assertThrows(IllegalArgumentException::class.java) { q.register(listOf(a, b)) }
    }

    @Test fun ownershipAndBudgetFenceCameraPresentation() {
        val pair = listOf(frame(1, 2), frame(1, 3))
        val small = AvcFrameQueue(23)
        small.register(pair)
        small.receive(pair[0]) {}
        assertThrows(IllegalStateException::class.java) { small.receive(pair[1]) {} }
        val q = AvcFrameQueue(24)
        repeat(100) { group ->
            val frames = pair.map { it.copy(raceUs = group.toLong()) }
            q.register(frames)
            frames.forEach { f -> q.receive(f) {} }
            assertThrows(IllegalStateException::class.java) { q.drain({ false }) { _, _ -> fail() } }
            q.drain({ true }) { _, _ -> }
        }
        assertTrue(q.empty)
    }
}
