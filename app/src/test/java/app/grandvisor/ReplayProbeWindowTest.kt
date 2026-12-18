package app.grandvisor

import org.junit.Test
import org.junit.Assert.*

class ReplayProbeWindowTest {
    @Test fun highLowHighPreservesEveryPictureAndBoundary() {
        val shown = mutableListOf<Long>()
        var start = 0L
        repeat(3) {
            val input = List(288) { it * 20_000L }
            val window = ReplayProbeWindow()
            input.chunked(3).forEach { group -> group.reversed().forEach(window::include) }
            val end = start + window.exclusiveEnd()
            assertEquals(5_760_000L, end - start)
            shown += input.map { it + start }.takeWhile { it < end }
            start = end
        }
        assertEquals(List(864) { it * 20_000L }, shown)
    }

    @Test fun missingCadenceFailsClosedAndBothGroupsFit() {
        val window = ReplayProbeWindow()
        repeat(10) { window.include(0L) }
        assertTrue(runCatching { window.exclusiveEnd() }.exceptionOrNull() is java.io.IOException)
        assertTrue(16_300_000 < ReplayProbeWindow.GROUP_BYTES)
        assertTrue(2L * ReplayProbeWindow.GROUP_BYTES <= ReplayProbeWindow.SEQUENCE_BYTES)
    }
}
