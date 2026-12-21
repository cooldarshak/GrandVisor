package app.grandvisor.tiled

import java.util.concurrent.Executor
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class AvcNextSegmentTest {
    @Test fun transferredAndStaleWindowsHaveExactlyOneOwner() {
        val queued = ArrayDeque<Runnable>()
        val discarded = mutableListOf<Int>()
        val lane = AvcNextSegment<String,Int>(Executor { queued.add(it) }) { discarded.add(it) }
        lane.schedule("a") { 1 }
        queued.removeFirst().run()
        assertEquals(1, lane.take("a") { true })
        assertNull(lane.take("a") { true })
        lane.schedule("a") { 2 }
        assertNull(lane.take("new-rendition") { true })
        queued.removeFirst().run()
        lane.schedule("a") { 3 }
        assertThrows(CancellationException::class.java) { lane.take("a") { false } }
        queued.removeFirst().run()
        lane.schedule("a") { 4 }
        queued.removeFirst().run()
        lane.close()
        lane.close()
        assertEquals(listOf(2,3,4),discarded)
    }
}
