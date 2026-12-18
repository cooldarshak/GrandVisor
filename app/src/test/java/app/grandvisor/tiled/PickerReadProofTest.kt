package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PickerReadProofTest {
    private fun publication() = PickerReadProof(1,10,2,3,4,5,6,1,16,32,true)

    @Test fun fullLeaseAfterContentionAndPartialRetryCanClaimExactlyOnce() {
        val cache = BoundedArchiveFragmentCache(maxEntries=2,maxBytes=128)
        val registered = CountDownLatch(2)
        val flights = ArchiveSegmentSingleFlight { registered.countDown() }
        val pool = Executors.newFixedThreadPool(2)
        val proof = publication()
        try {
            val producer = pool.submit {
                flights.run(6,generation=5) {
                    check(registered.await(5,TimeUnit.SECONDS))
                    cache.put(6,ByteArray(32) { it.toByte() })
                    cache.markPickerPublication(proof)
                }
            }
            val deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
            while (registered.count == 2L && System.nanoTime() < deadline) Thread.yield()
            val start = System.nanoTime()
            val foreground = pool.submit {
                flights.run(6,generation=5) { error("Duplicate producer") }
            }
            foreground.get(5,TimeUnit.SECONDS)
            producer.get(5,TimeUnit.SECONDS)
            requireNotNull(cache.readLease(6)).use { lease ->
                val current = requireNotNull(cache.pickerPublication(6,lease))
                val reader = requireNotNull(current.open(1,start,System.nanoTime()))
                lease.readInto(ByteArray(10),0,0,10)
                assertNull(reader.complete(10,1,System.nanoTime()))
            }
            requireNotNull(cache.readLease(6)).use { lease ->
                val reader = requireNotNull(proof.open(1,start,System.nanoTime()))
                val target = ByteArray(32)
                lease.readInto(target,0,0,32)
                assertArrayEquals(ByteArray(32) { it.toByte() },target)
                assertTrue(reader.belongsTo(cache.pickerPublication(6,lease)))
                assertNull(reader.complete(32,2,System.nanoTime()))
                val competing = requireNotNull(proof.open(1,start,System.nanoTime()))
                val reports = listOf(reader,competing).map { candidate ->
                    pool.submit<org.json.JSONObject?> { candidate.complete(32,1,System.nanoTime()) }
                }.mapNotNull { it.get(5,TimeUnit.SECONDS) }
                val row = reports.single()
                assertTrue(row.getInt("reader") in 2..3)
                assertEquals(32,row.getInt("readBytes"))
                assertEquals(16,row.getInt("bytes"))
                assertTrue(row.getLong("leaseNs") >= row.getLong("requestNs"))
                assertNull(reader.complete(32,1,System.nanoTime()))
            }
        } finally {
            flights.close()
            pool.shutdownNow()
            cache.clear()
        }
    }

    @Test fun sameNumberAndSizeAfterReplacementCannotInheritTheOldReadersCredit() {
        val cache = BoundedArchiveFragmentCache(maxEntries=2,maxBytes=128)
        val proof = publication()
        assertNull(proof.open(1,9,20))
        assertNull(proof.open(1,20,19))
        cache.put(6,ByteArray(32))
        cache.markPickerPublication(proof)
        requireNotNull(cache.readLease(6)).use { old ->
            val reader = requireNotNull(proof.open(1,10,11))
            assertTrue(reader.belongsTo(cache.pickerPublication(6,old)))
            cache.put(6,ByteArray(32))
            cache.markPickerPublication(publication())
            assertNull(cache.pickerPublication(6,old))
            requireNotNull(cache.readLease(6)).use { replacement ->
                assertFalse(reader.belongsTo(cache.pickerPublication(6,replacement)))
            }
        }
        cache.clear()
        assertEquals(0L,cache.memorySnapshot().unique)
    }
}
