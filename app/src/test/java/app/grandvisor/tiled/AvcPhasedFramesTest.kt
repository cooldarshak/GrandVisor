package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class AvcPhasedFramesTest {
    @Test fun retainedPictureCanServeNextProgrammeWindowWithoutDecodingAgain() {
        val first = AvcSequenceDecoder.Output(20_000, 1, 2, 2)
        val second = first.copy(raceUs = 40_000)
        val onboard = AvcSequenceDecoder.Output(10_000, 2, 2, 2)
        val firstRow = AvcFrameQueue.PhaseRow(20_000, listOf(first, onboard))
        val secondRow = AvcFrameQueue.PhaseRow(40_000, listOf(second, onboard))
        val phase = AvcPhasedRows.Picture(onboard, 50_000, 0)
        val firstPictures = listOf(AvcPhasedRows.Picture(first, 40_000, 0), phase)
        val secondPictures = listOf(AvcPhasedRows.Picture(second, 60_000, 0), phase)
        val presented = mutableListOf<AvcFrameQueue.Frame>()
        AvcFrameQueue(12).use { queue ->
            queue.registerPhases(listOf(firstRow), 12, firstPictures, 40_000)
            queue.receive(onboard) { it.put(3) }
            queue.receive(first) { it.put(2) }
            queue.drain({ true }) { at, frames ->
                assertEquals(20_000L, at)
                assertEquals(3.toByte(), frames.last().i420.get(0))
                presented.add(frames.last())
            }
            assertTrue(queue.empty)
            assertThrows(IllegalArgumentException::class.java) {
                queue.registerPhases(listOf(secondRow), 11, secondPictures, 60_000)
            }
            queue.registerPhases(listOf(secondRow), 12, secondPictures, 60_000)
            queue.receive(second) { it.put(4) }
            queue.drain({ true }) { at, frames ->
                assertEquals(40_000L, at)
                assertSame(presented.single(), frames.last())
                assertEquals(3.toByte(), frames.last().i420.get(0))
                assertEquals(4.toByte(), frames.first().i420.get(0))
            }
            assertTrue(queue.empty)
        }
    }
}
