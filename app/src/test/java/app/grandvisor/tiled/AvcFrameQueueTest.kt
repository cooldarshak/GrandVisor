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
        listOf(c, d, b).forEach { f -> q.receive(f) { it.put(0, f.camera.toByte()) } }
        q.drain({ true }) { _, _ -> fail() }
        assertThrows(IllegalArgumentException::class.java) { q.receive(d) {} }
        q.receive(a) { it.put(0, 1.toByte()) }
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

    @Test fun directPlaneStorageIsReusedWithoutLeakingThePreviousViewport() {
        val queue = AvcFrameQueue(24)
        val owners = java.util.IdentityHashMap<java.nio.ByteBuffer, Boolean>()
        repeat(10) { tick ->
            val pair = listOf(frame(tick.toLong(), 1), frame(tick.toLong(), 2))
            queue.register(pair)
            pair.forEach { stamp ->
                queue.receive(stamp) { buffer ->
                    assertTrue(buffer.isDirect)
                    assertEquals(0, buffer.position())
                    assertEquals(12, buffer.remaining())
                    owners[buffer] = true
                }
            }
            queue.drain({ true }) { _, row ->
                row.forEach { it.i420.limit(6).position(3) }
            }
        }
        assertEquals(2, owners.size)
    }

    @Test(timeout = 5000) fun asyncRowsStayInsideOneSharedBudgetDuringSizeChanges() {
        val queue = AvcFrameQueue(54)
        val pipe = AvcPresentationPipe<List<AvcFrameQueue.Frame>> { true }
        var count = 0L
        pipe.run({
            repeat(50) { group ->
                val mixed = (0..1).flatMap { lane ->
                    List(2) { offset ->
                        frame(2L * group + offset, lane, if (group % 2 == lane) 4 else 2)
                    }
                }
                queue.register(mixed)
                for (stamp in mixed) {
                    queue.receive(stamp) { it.put(0, stamp.raceUs.toByte()) }
                    queue.drain(pipe::running, transfer = true) { _, row -> pipe.submit(row) }
                    pipe.reclaim(2, { queue.needsSpace(12) }, queue::recycle)
                }
            }
            pipe.reclaim(1, { true }, queue::recycle)
            assertTrue(queue.empty)
            assertFalse(queue.needsSpace(54))
        }) { row ->
            assertEquals(listOf(0,1), row.map { it.stamp.camera })
            assertTrue(row.all { it.stamp.raceUs == count && it.i420[0] == count.toByte() })
            count++
        }
        assertEquals(100L, count)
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

    @Test fun trimRetiresOnlyFreeStorageWhileTheRendererOwnsAnotherRow() {
        val accounting = app.grandvisor.MediaMemoryAccounting()
        val kind = app.grandvisor.MediaMemoryAccounting.Kind.AVC_DIRECT
        val queue = AvcFrameQueue(48, accounting)
        val stamps = listOf(frame(0,1),frame(0,2),frame(1,1),frame(1,2))
        queue.register(stamps)
        stamps.forEach { queue.receive(it) {} }
        val rows = mutableListOf<List<AvcFrameQueue.Frame>>()
        queue.drain({true}, transfer=true) { _, row -> rows.add(row) }
        queue.recycle(rows.first())
        assertEquals(48L, accounting.snapshot().getValue(kind).owned)
        assertEquals(24L, accounting.snapshot().getValue(kind).pinned)
        AvcFrameQueue.requestTrim()
        queue.trimIfRequested()
        assertEquals(24L, accounting.snapshot().getValue(kind).owned)
        queue.recycle(rows.last())
        queue.close()
        assertTrue(accounting.snapshot().isEmpty())
    }

    @Test fun obsoleteRenditionMappingsRetireWithoutDiscardingThePreviousPhase() {
        val freed = mutableListOf<Int>()
        AvcFrameQueue(96, unmap = { freed += it.capacity() }).use { queue ->
            fun phase(time: Long, width: Int) {
                val pair = listOf(frame(time, 1, width), frame(time, 2, width))
                queue.registerPhases(listOf(AvcFrameQueue.PhaseRow(time, pair)),
                    width.toLong() * 6, throughUs = time + 1, reserveOnCopy = true)
                pair.forEach { stamp -> queue.receive(stamp) {} }
                queue.drain({ true }) { _, row -> assertEquals(pair, row.map { it.stamp }) }
            }
            phase(0, 4)
            phase(1, 2)
            assertTrue(freed.isEmpty())
            phase(2, 2)
            assertEquals(listOf(12, 12), freed)
        }
        assertEquals(listOf(12, 12, 6, 6), freed)
    }

    @Test fun retiringOneRowTwiceCannotAliasAnotherRowsPlanes() {
        val queue = AvcFrameQueue(48)
        val stamps = listOf(frame(0, 1), frame(0, 2), frame(1, 1), frame(1, 2))
        val rows = mutableListOf<List<AvcFrameQueue.Frame>>()
        queue.use {
            it.register(stamps)
            stamps.forEach { stamp -> queue.receive(stamp) {} }
            queue.drain({ true }, transfer = true) { _, frames -> rows.add(frames) }
            queue.recycle(rows.first())
            assertThrows(IllegalStateException::class.java) { queue.recycle(rows.first()) }
            val next = listOf(frame(2, 1), frame(2, 2))
            queue.register(next)
            next.forEach { stamp -> queue.receive(stamp) {} }
            assertThrows(IllegalStateException::class.java) { queue.recycle(rows.first()) }
            queue.recycle(rows.last())
            queue.drain({ true }) { _, _ -> }
            assertFalse(queue.needsSpace(48))
        }
    }
    @Test fun trimAndCloseReleaseEachAllocationOnceEvenOnCopyFailure() {
        val freed = mutableListOf<java.nio.ByteBuffer>()
        val queue = AvcFrameQueue(36, unmap = { buffer ->
            assertTrue(freed.none { it === buffer })
            freed.add(buffer)
        })
        val first = listOf(frame(0,1),frame(0,2))
        queue.register(first)
        first.forEach { queue.receive(it) {} }
        queue.drain({ true }) { _, _ -> }
        AvcFrameQueue.requestTrim()
        queue.trimIfRequested()
        assertEquals(2, freed.size)
        val second = first.map { it.copy(raceUs = 1) }
        queue.register(second)
        assertThrows(IllegalStateException::class.java) { queue.receive(second.first()) { error("copy") } }
        queue.close()
        queue.close()
        assertEquals(3, freed.size)
    }
}
