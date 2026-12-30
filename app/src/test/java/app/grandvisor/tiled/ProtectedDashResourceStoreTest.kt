package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

/** The one-decoder rolling DASH endpoint must not clone every CMAF read or erase
 * an in-flight fragment when the rolling manifest advances. */
class ProtectedDashResourceStoreTest {
    private fun pkg(vararg resources: Pair<String, ByteArray>) =
        ProtectedHevcComposedDashPackageBuilder.Package(
            manifest = "<MPD/>", resources = linkedMapOf(*resources),
            width = 1920, height = 2176, sampleCount = 288,
            fragmentCount = resources.size, startNumber = 1,
            presentationTimeOffsetTicks = 0, availabilityStartTimeMs = 1
        )

    @Test fun overlappingBackingsAreChargedOnceAndSlowReadersCannotOverrunTheBudget(){
        val store=ProtectedDashResourceStore(maxBytes=12)
        val old=ByteArray(4){1}
        val active=ByteArray(4){2}
        store.replace(pkg("old" to old))
        val lease=requireNotNull(store.acquire("old"))
        store.replace(pkg("active" to active))
        val candidate=ByteArray(5){3}
        assertThrows(IllegalArgumentException::class.java){store.replace(pkg("next" to candidate))}
        assertArrayEquals(ByteArray(4){1},lease.bytes)
        store.acquire("active")!!.use { assertSame(active,it.bytes) }
        assertEquals(4L,store.snapshot().retiredReadBytes)
        lease.close()
        store.replace(pkg("next" to candidate))
        assertArrayEquals(ByteArray(4),active)
        store.close()
        assertArrayEquals(ByteArray(5),candidate)
        val shared=HeapFragmentLease.take(ByteArray(10){9})
        try {
            val same=ProtectedDashResourceStore(maxBytes=10)
            repeat(2){same.replace(pkg().copy(sharedHeapResources=mapOf("same" to shared.retain())))}
            assertEquals(10L,same.snapshot().uniqueHeapBytes)
            same.close()
        } finally { shared.close() }
    }

    @Test fun borrowedCmafIsNotCopiedAndIsRetainedUntilLastReaderCloses() {
        val bytes = byteArrayOf(17, 29, 41, 53)
        val store = ProtectedDashResourceStore()
        store.replace(pkg("segment-1.m4s" to bytes))
        val a = requireNotNull(store.acquire("segment-1.m4s"))
        val b = requireNotNull(store.acquire("segment-1.m4s"))
        assertSame("The protected endpoint must not copy megabytes for every reader",
            bytes, a.bytes)
        assertSame(bytes, b.bytes)
        store.replace(pkg("segment-2.m4s" to byteArrayOf(7, 8, 9)))
        assertArrayEquals(byteArrayOf(17, 29, 41, 53), bytes)
        a.close()
        assertArrayEquals(byteArrayOf(17, 29, 41, 53), bytes)
        b.close()
        assertArrayEquals("Retired encrypted bytes must be zeroed after last read",
            byteArrayOf(0, 0, 0, 0), bytes)
        b.close() // A duplicate close must not underflow the generation.
        store.close()
    }

    @Test fun closingEndpointCannotCorruptActiveReadersOrBeAcquiredAgain() {
        val first = byteArrayOf(31, 32, 33)
        val second = byteArrayOf(60, 61)
        val store = ProtectedDashResourceStore()
        store.replace(pkg("one.m4s" to first))
        assertNull(store.acquire("unknown"))
        val old = requireNotNull(store.acquire("one.m4s"))
        store.replace(pkg("two.m4s" to second))
        assertNull(store.acquire("one.m4s"))
        val live = requireNotNull(store.acquire("two.m4s"))
        store.close()
        assertNull(store.acquire("two.m4s"))
        assertArrayEquals(byteArrayOf(31, 32, 33), old.bytes)
        assertArrayEquals(byteArrayOf(60, 61), live.bytes)
        old.close()
        live.close()
        assertArrayEquals(byteArrayOf(0, 0, 0), first)
        assertArrayEquals(byteArrayOf(0, 0), second)
    }

    @Test fun fullyUnreferencedGenerationIsImmediatelyZeroed() {
        val bytes = byteArrayOf(1, 2, 3)
        val store = ProtectedDashResourceStore()
        store.replace(pkg("fragment" to bytes))
        store.close()
        assertArrayEquals(byteArrayOf(0, 0, 0), bytes)
    }

    @Test fun oneRetiredReaderCannotPinUnrelatedProtectedWindowResources() {
        val held = ByteArray(8) { 11 }
        val unrelated = ByteArray(16) { 12 }
        val manifest = ByteArray(3) { 13 }
        val store = ProtectedDashResourceStore()
        store.replace(pkg("a" to held, "b" to unrelated, "manifest" to manifest))
        val reader = requireNotNull(store.acquire("a"))
        store.replace(pkg("new" to ByteArray(10) { 14 }))
        assertArrayEquals(ByteArray(16), unrelated)
        assertArrayEquals(ByteArray(3), manifest)
        assertArrayEquals(ByteArray(8) { 11 }, reader.bytes)
        assertEquals(10L, store.snapshot().currentBytes)
        assertEquals(8L, store.snapshot().retiredReadBytes)
        assertEquals(1, store.snapshot().retiredResources)
        reader.close()
        assertArrayEquals(ByteArray(8), held)
        assertEquals(0L, store.snapshot().retiredReadBytes)
        store.close()
    }

    @Test fun aliasedPublicationCannotZeroOrReplaceCurrentOrLeasedBytes() {
        val bytes = ByteArray(6) { 7 }
        val store = ProtectedDashResourceStore()
        store.replace(pkg("old" to bytes))
        val old = requireNotNull(store.acquire("old"))
        assertThrows(IllegalArgumentException::class.java) {
            store.replace(pkg("alias" to bytes))
        }
        val stillCurrent = requireNotNull(store.acquire("old"))
        stillCurrent.close()
        store.replace(pkg("new" to byteArrayOf(4, 5)))
        assertThrows(IllegalArgumentException::class.java) {
            store.replace(pkg("retiredAlias" to bytes))
        }
        assertArrayEquals(ByteArray(6) { 7 }, old.bytes)
        old.close()
        assertArrayEquals(ByteArray(6), bytes)
        store.close()
    }

    @Test fun postCommitRetirementFailureNeverInvalidatesNewPublication() {
        val old=HeapFragmentLease.take(byteArrayOf(1,2,3))
        val next=byteArrayOf(8,9)
        val store=ProtectedDashResourceStore(retireLease={ lease ->
            if(lease===old) throw IllegalStateException("injected retirement failure")
            lease.close()
        })
        store.replace(pkg().copy(sharedHeapResources=mapOf("old" to old)))
        store.replace(pkg("next" to next))
        assertTrue(store.snapshot().retirementUnconfirmed)
        assertEquals(3L,store.snapshot().retiredReadBytes)
        assertEquals(2L,store.snapshot().currentBytes)
        store.acquire("next")!!.use { assertArrayEquals(byteArrayOf(8,9),it.bytes) }
        assertThrows(IllegalStateException::class.java) { store.replace(pkg("third" to byteArrayOf(7))) }
        store.acquire("next")!!.use { assertArrayEquals(byteArrayOf(8,9),it.bytes) }
        assertThrows(IllegalStateException::class.java) { store.close() }
        assertArrayEquals(ByteArray(2),next)
        // Test alone owns the injected failed lease; release it explicitly.
        old.close()
    }

    @Test fun retainedFragmentIsReusedAcrossWindowsAndPinnedUntilReadEnds() {
        val bytes = byteArrayOf(3,4,5)
        val history = HeapFragmentLease.take(bytes)
        val store = ProtectedDashResourceStore()
        store.replace(pkg().copy(sharedHeapResources = mapOf("a" to history.retain())))
        val reader = requireNotNull(store.acquire("a"))
        store.replace(pkg().copy(sharedHeapResources = mapOf("a" to history.retain())))
        assertEquals(3L,store.snapshot().uniqueHeapBytes)
        assertEquals(0L,store.snapshot().retiredReadBytes)
        history.close()
        store.replace(pkg("b" to byteArrayOf(9)))
        val target = ByteArray(3)
        reader.readTo(target,0,0,3)
        assertArrayEquals(byteArrayOf(3,4,5),target)
        reader.close()
        assertArrayEquals(ByteArray(3),bytes)
        store.close()
    }

}
