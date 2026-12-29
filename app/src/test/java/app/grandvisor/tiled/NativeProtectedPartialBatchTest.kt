package app.grandvisor.tiled

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class NativeProtectedPartialBatchTest {
    private val sets = List(3) { byteArrayOf(0x40, 1, it.toByte()) }
    private val sources = listOf(sets, sets)
    private val nal = ProtectedHevcSampleLayout.NalUnit(0, 0, 4, 8, 19, 0, 1, 4, listOf(
        ProtectedHevcSampleLayout.ProtectionRange(0, 4, true),
        ProtectedHevcSampleLayout.ProtectionRange(4, 4, false)))
    private val lanes = List(4) { address ->
        val sample = ByteArray(12) { 0x18 }
        NativeProtectedPlan.BatchInput(address % 2, sample, nal, 3, address, true)
    }

    private val requests = mutableListOf<List<Int>>()
    private fun generate(packet: ByteArray, kind: Int): ByteArray {
        assertEquals(3, kind)
        val reader = ByteBuffer.wrap(packet)
        assertEquals(0x47425332, reader.int)
        assertEquals(sources.size, reader.int)
        val count = reader.int
        repeat((sources.size + 1) * 3) {
            val size = reader.int
            reader.position(reader.position() + size)
        }
        val destinations = List(count) {
            reader.int
            val address = reader.int
            assertEquals(1, reader.int)
            assertEquals(0, reader.int)
            assertEquals(3, reader.int)
            reader.position(reader.position() + 3)
            address
        }
        assertFalse(reader.hasRemaining())
        requests += destinations
        val output = ByteBuffer.allocate(4 + count * 10).putInt(count)
        for (destination in destinations)
            output.putInt(6).putInt(3).put(0x26).put(destination.toByte())
        return output.array()
    }

    @Test fun lookupUsesOwnerIdentityAndStillRequiresTheExactSpliceAndFilter() {
        val key = lanes.first()
        val hash = key.hashCode()
        // Changing a synthetic byte before planning must have no bearing
        // on the owner's identity hash. A copied sample is a new owner.
        key.sample[key.sample.lastIndex] = 0x7a
        assertEquals(hash, key.hashCode())
        val owners = setOf(key)
        assertTrue(key.copy() in owners)
        assertFalse(key.copy(sample = key.sample.copyOf()) in owners)
        assertFalse(key.copy(tail = key.tail + 1) in owners)
        assertFalse(key.copy(filter = false) in owners)
        assertFalse(key.copy(mapped = key.mapped.copy(index = 1)) in owners)
    }

    @Test fun lateCameraGeneratesOnlyItsOwnHeadersAndReassemblesInDestinationOrder() {
        val cache = NativeProtectedPlan.EarlySlices(sources, sets, ::generate)
        val plan = NativeProtectedPlan(sets, { true }, { fail() }, true,
            earlySlices = cache, requireNativeOutput = true, generate = ::generate)
        try {
            cache.prefetch(listOf(lanes[0], lanes[2])) { true }
            plan.prepareBatch(sources, lanes)
            assertEquals(listOf(listOf(0, 2), listOf(1, 3)), requests)
            assertEquals(2, plan.earlyMatchedSlices)
            assertEquals(1, plan.matchedBatches)
            lanes.forEach { lane ->
                val parts = plan.directSlice(sets, lane.sample, 4, 4, 8, 3, lane.destination, true, null) { header, tail ->
                    assertArrayEquals(byteArrayOf(0x26, lane.destination.toByte()), header)
                    HevcSliceHeaderRewriter.Parts(header, lane.sample, 4 + tail, 8 - tail,
                        lane.destination, 3, 2, tail, 0)
                }
                checkNotNull(parts).close()
            }
            assertEquals(4, plan.matchedSlices)
        } finally { plan.clearBatch(); cache.clear() }
    }

    @Test fun changedSampleIdentityForcesRegenerationOnlyForThatInput() {
        val cache = NativeProtectedPlan.EarlySlices(sources, sets, ::generate)
        val plan = NativeProtectedPlan(sets, { true }, { fail() }, true,
            earlySlices = cache, requireNativeOutput = true, generate = ::generate)
        try {
            cache.prefetch(lanes) { true }
            plan.prepareBatch(sources, lanes.map { if (it.destination == 2) it.copy(sample = it.sample.copyOf()) else it })
            assertEquals(listOf(2), requests.last())
            assertEquals(3, plan.earlyMatchedSlices)
        } finally { plan.clearBatch(); cache.clear() }
    }

    @Test fun nativeRejectionDropsTheEntirePictureIncludingStagedWork() {
        val cache = NativeProtectedPlan.EarlySlices(sources, sets, ::generate)
        var rejected = 0
        val plan = NativeProtectedPlan(sets, { true }, { rejected++ }, true,
            earlySlices = cache, requireNativeOutput = true, generate = { _, _ -> null })
        try {
            cache.prefetch(listOf(lanes.first())) { true }
            plan.prepareBatch(sources, lanes)
            assertEquals(1, rejected)
            assertEquals(0, plan.earlyMatchedSlices)
            assertEquals(0, plan.matchedBatches)
            assertNull(cache.take(sources, sets, listOf(lanes.first())))
        } finally { plan.clearBatch(); cache.clear() }
    }
}
