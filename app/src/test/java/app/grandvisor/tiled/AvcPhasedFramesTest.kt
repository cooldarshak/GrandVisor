package app.grandvisor.tiled

import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class AvcPhasedFramesTest {
    @Test fun expiredMissingPictureCannotBlockACompleteNewerRow() {
        val first = AvcSequenceDecoder.Output(0, 0, 2, 2)
        val second = first.copy(raceUs = 20_000)
        val shared = first.copy(camera = 1)
        val rows = listOf(AvcFrameQueue.PhaseRow(0, listOf(first, shared)),
            AvcFrameQueue.PhaseRow(20_000, listOf(second, shared)))
        val pictures = listOf(
            AvcPhasedRows.Picture(first, 20_000, 0),
            AvcPhasedRows.Picture(second, 40_000, 1),
            AvcPhasedRows.Picture(shared, 40_000, 0),
        )
        val expired = mutableListOf<Long>()
        AvcFrameQueue(18).use { queue ->
            queue.registerPhases(rows, 18, pictures, 40_000, reserveOnCopy = true)
            queue.receive(second) { }
            queue.receive(shared) { }
            queue.drain({ true }) { _, _ -> fail("Older row still waits for its picture") }
            queue.dropExpiredPhaseRows(70_000, 60_000) { expired.add(it) }
            assertFalse(queue.retainsPhasedPicture(first))
            queue.drain({ true }) { time, frames ->
                assertEquals(20_000L, time)
                assertEquals(listOf(second, shared), frames.map { it.stamp })
            }
            assertEquals(listOf(0L), expired)
            assertTrue(queue.empty)
            assertFalse(queue.needsSpace(18))
        }
    }

    @Test fun streamingRegistrationKeepsEarlyPrerollOutOfTheResidentPool() {
        val first = List(2) { AvcSequenceDecoder.Output(0, it, 2, 2) }
        val second = first.map { it.copy(raceUs = 20_000) }
        val neverPresented = first[0].copy(raceUs = 10_000)
        fun pictures(stamps: List<AvcSequenceDecoder.Output>, end: Long) =
            stamps.map { AvcPhasedRows.Picture(it, end, 0) }
        var firstFrames: List<AvcFrameQueue.Frame> = emptyList()
        var allocated = 0
        AvcFrameQueue(12, allocate = { size -> allocated += size; ByteBuffer.allocateDirect(size) }).use { queue ->
            queue.registerPhases(listOf(AvcFrameQueue.PhaseRow(0, first)), 12,
                pictures(first, 20_000), 20_000, reserveOnCopy = true)
            first.forEach { queue.receive(it) { } }
            queue.drain({ true }, transfer = true) { _, frames -> firstFrames = frames }
            queue.registerPhases(listOf(AvcFrameQueue.PhaseRow(20_000, second)), 12,
                pictures(second, 40_000), 40_000, reserveOnCopy = true)
            assertFalse(queue.retainsPhasedPicture(neverPresented))
            assertTrue(queue.needsSpace(6))
            queue.recycle(firstFrames)
            second.forEach { queue.receive(it) { } }
            queue.drain({ true }) { time, frames ->
                assertEquals(20_000L, time)
                assertEquals(second, frames.map { it.stamp })
            }
            assertEquals(12, allocated)
            assertTrue(queue.empty)
        }
    }

    @Test(timeout = 5000) fun staggeredRolloverDecodesAheadAndWaitsForBorrowedPicturesWithinBudget() {
        val rowsPerWindow = 90
        val rowBytes = 12L
        val budget = (rowsPerWindow + 1) * rowBytes
        val firstWindowDecoded = CountDownLatch(1)
        val waitingForRoom = CountDownLatch(1)
        val pipe = AvcPresentationPipe<List<AvcFrameQueue.Frame>> { true }
        var allocations = 0L
        var nextRow = 0L
        AvcFrameQueue(budget, allocate = { size ->
            allocations += size
            assertTrue(allocations <= budget)
            ByteBuffer.allocateDirect(size)
        }).use { queue ->
            pipe.run({
                repeat(2) { window ->
                    val rows = List(rowsPerWindow) { index ->
                        val time = (window * rowsPerWindow + index) * 20_000L
                        AvcFrameQueue.PhaseRow(time, List(2) { lane ->
                            AvcSequenceDecoder.Output(time, lane, 2, 2)
                        })
                    }
                    val pictures = rows.flatMap { row ->
                        row.shown.map { AvcPhasedRows.Picture(it, row.programmeUs + 20_000L, 0) }
                    }
                    queue.registerPhases(rows, rowsPerWindow * rowBytes, pictures,
                        rows.last().programmeUs + 20_000L) {
                        waitingForRoom.countDown()
                        pipe.reclaimOne(queue::recycle)
                    }
                    for (row in rows) {
                        row.shown.forEach { stamp ->
                            queue.receive(stamp) { it.put(0, (stamp.raceUs / 20_000L).toByte()) }
                        }
                        queue.drain(pipe::running, transfer = true) { _, frames -> pipe.submit(frames) }
                        pipe.reclaim(AvcPhasedRows.MAX_ROWS, { false }, queue::recycle)
                    }
                    if (window == 0) firstWindowDecoded.countDown()
                }
                pipe.reclaim(1, { false }, queue::recycle)
                assertTrue(queue.empty)
                assertFalse(queue.needsSpace(budget))
            }) { frames ->
                if (nextRow == 0L) {
                    // Hold the audio clock at the first visible row until the
                    // producer reaches the successor. A two-row cap stalls here.
                    assertTrue(firstWindowDecoded.await(2, TimeUnit.SECONDS))
                    assertTrue(waitingForRoom.await(2, TimeUnit.SECONDS))
                }
                assertEquals(listOf(0, 1), frames.map { it.stamp.camera })
                assertTrue(frames.all { it.stamp.raceUs == nextRow * 20_000L &&
                    it.i420.get(0) == nextRow.toByte() })
                nextRow++
            }
        }
        assertEquals(2L * rowsPerWindow, nextRow)
    }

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
