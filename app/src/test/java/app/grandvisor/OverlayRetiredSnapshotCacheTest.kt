package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OverlayRetiredSnapshotCacheTest {
    @Test fun exactIndexAndSamplerOwnershipControlReuse() {
        val cache = OverlayRetiredSnapshotCache(2)
        var calls = 0
        fun read(slot: Int, index: Int) = cache.read(slot, index) { calls++; it == 2 }
        assertFalse(read(0, -1))
        assertFalse(read(0, -1))
        assertTrue(read(0, 2))
        assertTrue(read(0, 2))
        assertFalse(read(1, -1))
        assertEquals(3, calls)
        assertFalse(read(0, -1)) // Backward seek must decode the prior index again.
        assertEquals(4, calls)
        val replacement = OverlayRetiredSnapshotCache(2)
        assertTrue(replacement.read(0, -1) { true }) // New owner has no inherited value.
    }
}
