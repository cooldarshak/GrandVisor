package app.grandvisor.cast

import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class RelayResourceStoreTest {
    @Test fun leasedRetiredResourceSurvivesPublicationWhileOtherBytesAreWiped() {
        val store = RelayResourceStore(32, 4, 2)
        val old = byteArrayOf(1, 2, 3)
        val obsolete = byteArrayOf(4, 5)
        val retained = byteArrayOf(6, 7)
        store.publish(mapOf("old" to old, "obsolete" to obsolete, "retained" to retained))
        val lease = requireNotNull(store.acquire("old"))
        store.publish(mapOf("retained" to retained, "new" to byteArrayOf(8)))
        assertArrayEquals(byteArrayOf(0, 0), obsolete)
        assertArrayEquals(byteArrayOf(6, 7), retained)
        assertNull(store.acquire("old"))
        val output = ByteArrayOutputStream()
        lease.writeTo(output, 1, 2)
        assertArrayEquals(byteArrayOf(2, 3), output.toByteArray())
        assertEquals(3L, store.snapshot().pinnedBytes)
        assertEquals(3L, store.snapshot().retiredPinnedBytes)
        assertEquals(6L, store.snapshot().uniqueBytes)
        assertEquals(6L, store.snapshot().exclusiveHeapBytes)
        assertThrows(IllegalArgumentException::class.java) { store.publish(mapOf("alias" to old)) }
        lease.close(); lease.close()
        assertArrayEquals(ByteArray(3), old)
        assertEquals(0L, store.snapshot().pinnedBytes)
        store.close()
        assertArrayEquals(ByteArray(2), retained)
    }
    @Test fun byteAndReaderAdmissionIsBoundedAndCloseWaitsForLastLease() {
        val store = RelayResourceStore(8, 2, 2)
        val old = ByteArray(8) { 1 }
        store.publish(mapOf("a" to old))
        val a = requireNotNull(store.acquire("a"))
        val b = requireNotNull(store.acquire("a"))
        assertNull(store.acquire("a"))
        store.publish(mapOf("b" to ByteArray(8) { 2 }))
        a.close()
        assertNull(store.acquire("b"))
        store.close()
        assertArrayEquals(ByteArray(8) { 1 }, old)
        b.close()
        assertArrayEquals(ByteArray(8), old)
        assertEquals(0L, store.snapshot().pinnedBytes)
    }
    @Test fun temporaryAdmissionIsNotAFalseMissingSegment() {
        RelayResourceStore(8, 2, 1).use { store ->
            store.publish(mapOf("a" to byteArrayOf(1), "b" to byteArrayOf(2)))
            val a = store.tryAcquire("a") as RelayResourceStore.Acquisition.Available
            assertSame(RelayResourceStore.Acquisition.Busy, store.tryAcquire("b"))
            assertSame(RelayResourceStore.Acquisition.Missing, store.tryAcquire("missing"))
            a.lease.close()
            val b = store.tryAcquire("b") as RelayResourceStore.Acquisition.Available
            b.lease.close()
            store.publish(mapOf("c" to byteArrayOf(3)))
            assertSame(RelayResourceStore.Acquisition.Missing, store.tryAcquire("b"))
        }
    }
    @Test fun expiredDiskEntryCannotBeReacquiredButPinnedQuotaIsReleasedOnlyAfterFinalReader(){
        val parent=java.nio.file.Files.createTempDirectory("relay-expired-disk").toFile()
        try {
            val clock=java.util.concurrent.atomic.AtomicLong(0L)
            BakedCastDiskStore(parent,maxBytes=4,maxFiles=1).use { disk ->
                RelayResourceStore(nowUs=clock::get).use { relay ->
                    app.grandvisor.tiled.HeapFragmentLease.take(byteArrayOf(1,2,3,4)).use { source ->
                        val producer=disk.put(source)
                        try {
                            relay.publish(emptyMap(),disk=mapOf("old.ts" to producer.retain()))
                            val reader=requireNotNull(relay.acquire("old.ts"))
                            try {
                                producer.expireAt(100L)
                                clock.set(100L)
                                relay.expireDisk()
                                producer.close()
                                assertNull(relay.acquire("old.ts"))
                                assertEquals(4L,disk.bytesInUse())
                                assertThrows(BakedDiskQuotaException::class.java){disk.put(source)}
                                val out=ByteArrayOutputStream()
                                reader.writeTo(out,1,2)
                                assertArrayEquals(byteArrayOf(2,3),out.toByteArray())
                            } finally { reader.close() }
                            assertEquals(0L,disk.bytesInUse())
                            disk.put(source).use { assertEquals(4L,disk.bytesInUse()) }
                            assertEquals(0L,disk.bytesInUse())
                        } finally { producer.close() }
                    }
                }
            }
        } finally { parent.deleteRecursively() }
    }

    @Test fun malformedAndOverflowingRangesFailClosed() {
        assertEquals(RelayHttpRange(0, 99), RelayHttpRange.parse(null, 100))
        assertEquals(RelayHttpRange(5, 99), RelayHttpRange.parse("bytes=5-", 100))
        assertEquals(RelayHttpRange(5, 9), RelayHttpRange.parse("bytes=5-9", 100))
        for (range in listOf("bytes=999999999999999999999-", "bytes=0-999999999999999999999", "bytes=10-9", "bytes=-10", "bytes=0-100", "bytes=0-1,3-4"))
            assertNull(RelayHttpRange.parse(range, 100))
    }

    @Test fun producerAndRollingRelayShareOneBackingUntilTheLastReaderCloses() {
        val budget = RelayMediaBudget(6)
        val store = RelayResourceStore(16)
        val bytes = byteArrayOf(10, 20, 30)
        val audio = budget.own(bytes)
        store.publish(mapOf("manifest.mpd" to byteArrayOf(1)), mapOf("audio.m4s" to audio))
        val lease = requireNotNull(store.acquire("audio.m4s"))
        store.publish(mapOf("manifest.mpd" to byteArrayOf(2)), mapOf("audio.m4s" to audio))
        assertEquals(3L, budget.bytesInUse())
        assertEquals(3L, store.snapshot().sharedHeapBytes)
        assertEquals(1L, store.snapshot().exclusiveHeapBytes)
        assertEquals(4L, store.snapshot().uniqueBytes)
        audio.close()
        store.publish(mapOf("manifest.mpd" to byteArrayOf(3)))
        assertNull(store.acquire("audio.m4s"))
        val output = ByteArrayOutputStream()
        lease.writeTo(output, 0, 3)
        assertArrayEquals(byteArrayOf(10, 20, 30), output.toByteArray())
        assertThrows(IllegalArgumentException::class.java) { budget.own(ByteArray(4)) }
        store.close()
        assertArrayEquals(byteArrayOf(10, 20, 30), bytes)
        lease.close()
        assertEquals(0L, budget.bytesInUse())
        assertArrayEquals(ByteArray(3), bytes)
    }

    @Test fun failedPublicationRollsBackSharedReferencesAndKeepsTheCurrentWindow() {
        val budget = RelayMediaBudget(12)
        val store = RelayResourceStore(16)
        val current = byteArrayOf(1)
        store.publish(mapOf("manifest.mpd" to current))
        val next = byteArrayOf(2, 3)
        val first = budget.own(next)
        val retired = budget.own(byteArrayOf(4))
        retired.close()
        assertThrows(IllegalStateException::class.java) {
            store.publish(emptyMap(), mapOf("next" to first, "retired" to retired))
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.publish(mapOf("aliased" to next), mapOf("next" to first))
        }
        assertEquals(1L, store.snapshot().currentBytes)
        assertArrayEquals(byteArrayOf(1), current)
        first.close()
        assertArrayEquals(ByteArray(2), next)
        assertEquals(0L, budget.bytesInUse())
        store.close()
    }

    @Test fun sharedFragmentRollsWithoutCopyOrPrematureZeroing() {
        val bytes = byteArrayOf(3,4,5)
        val history = app.grandvisor.tiled.HeapFragmentLease.take(bytes)
        val store = RelayResourceStore(16)
        store.publish(emptyMap(),sharedHeap=mapOf("a" to history.retain()))
        val reader = requireNotNull(store.acquire("a"))
        store.publish(emptyMap(),sharedHeap=mapOf("a" to history.retain()))
        assertEquals(3L,store.snapshot().sharedHeapBytes)
        assertEquals(0L,store.snapshot().retiredPinnedBytes)
        history.close()
        store.close()
        val output = ByteArrayOutputStream()
        reader.writeTo(output,0,3)
        assertArrayEquals(byteArrayOf(3,4,5),output.toByteArray())
        reader.close()
        assertArrayEquals(ByteArray(3),bytes)
    }

}
