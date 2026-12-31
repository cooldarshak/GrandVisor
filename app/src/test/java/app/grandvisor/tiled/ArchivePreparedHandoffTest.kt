package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ArchivePreparedHandoffTest {

    @Test fun optionalEarlierCutPinsOnlyExactResidentStorageWithoutDisplacingOtherCuts() {
        var releases = 0
        var reads = 0
        val slot = ArchivePreparedHandoff({ 100L })
        val indexed = byteArrayOf(3)
        val mismatched = ArchiveFragmentLease(indexed.copyOf()) { releases++ }
        assertFalse(slot.retainIfVacant(3, 2, indexed) { mismatched })
        assertEquals(1, releases)
        assertFalse(slot.matches(3, 2))

        val existing = ArchiveFragmentLease(byteArrayOf(4)) { releases++ }
        slot.install(4, 2, existing)
        val earlier = ArchiveFragmentLease(indexed) { releases++ }
        val read = { reads++; earlier }
        assertFalse(slot.retainIfVacant(3, 2, indexed, read))
        assertSame(existing, slot.take(4, 2))
        assertTrue(slot.retainIfVacant(3, 2, indexed, read))
        assertTrue(slot.retainIfVacant(3, 2, indexed, read))
        assertEquals(1, reads)
        assertNull(slot.take(4, 2))
        assertSame(earlier, slot.take(3, 2))
        existing.close()
        earlier.close()
        assertEquals(3, releases)
    }

    @Test fun shortWindowRequiresLiveIndexedStorageInThisEpoch() {
        var now=10L
        var released=0
        val slot=ArchivePreparedHandoff({now},10L)
        val bytes=byteArrayOf(1)
        slot.install(7,3L,ArchiveFragmentLease(bytes){released++})
        assertTrue(slot.holds(7,3L,bytes))
        assertFalse(slot.holds(7,4L,bytes))
        assertFalse(slot.holds(8,3L,bytes))
        assertFalse(slot.holds(7,3L,bytes.copyOf()))
        assertFalse(slot.holds(7,3L,null))
        now=20
        assertFalse(slot.holds(7,3L,bytes))
        assertNull(slot.take(7,3L))
        slot.clear()
        assertEquals(1,released)
    }

    @Test fun failingPreparedLeaseDoesNotSkipIndependentBaseOwnerRelease() {
        val slot=ArchivePreparedHandoff({100L})
        val primary=AssertionError("prepared owner")
        val secondary=IllegalStateException("base owner")
        var releases=0
        slot.install(7,2,ArchiveFragmentLease(byteArrayOf(1)){throw primary})
        val retirement=ArchiveRetirementSteps()
        retirement.run{slot.clear()}
        retirement.run{releases++;throw secondary}
        assertSame(primary,runCatching{retirement.finish()}.exceptionOrNull())
        assertEquals(listOf(secondary),primary.suppressed.toList())
        assertEquals(1,releases)
        assertNull(slot.take(7,2))
    }

    @Test fun transferRetainsSameStorageAndReleasesExactlyOnce() {
        var now = 100L
        var closed = 0
        val slot = ArchivePreparedHandoff({ now })
        val bytes = byteArrayOf(1, 2, 3)
        val lease = ArchiveFragmentLease(bytes) { closed++ }
        slot.install(4, 2, lease)
        val taken = slot.take(4, 2)!!
        assertSame(lease, taken)
        assertSame(bytes, taken.storageIdentity)
        assertNull(slot.take(4, 2))
        slot.clear()
        assertEquals(0, closed)
        taken.close()
        taken.close()
        assertEquals(1, closed)
    }

    @Test fun handoffReadinessRequiresExactUnexpiredPinnedLeaseWithoutConsumingIt() {
        var now = 100L
        var closed = 0
        val slot = ArchivePreparedHandoff({ now }, 50)
        val lease = ArchiveFragmentLease(byteArrayOf(7)) { closed++ }
        assertFalse(slot.matches(4, 2))
        slot.install(4, 2, lease)
        assertTrue(slot.matches(4, 2))
        assertFalse(slot.matches(5, 2))
        assertFalse(slot.matches(4, 3))
        assertEquals(0, closed)
        now = 150L
        assertFalse(slot.matches(4, 2))
        assertNull(slot.take(4, 2))
        assertEquals(1, closed)
    }

    @Test fun replacementWrongSegmentSeekAndExpiryNeverTransferStaleLease() {
        var now = 0L
        var closed = 0
        val slot = ArchivePreparedHandoff({ now }, 50)
        fun lease() = ArchiveFragmentLease(byteArrayOf(9)) { closed++ }
        slot.install(1, 0, lease())
        slot.install(2, 0, lease())
        assertEquals(1, closed)
        assertNull(slot.take(1, 0))
        assertEquals(1, closed)
        assertTrue(slot.matches(2, 0))
        slot.install(2, 0, lease())
        assertEquals(2, closed)
        assertNull(slot.take(2, 1))
        slot.install(2, 1, lease())
        now = 50
        slot.expire()
        assertNull(slot.take(2, 1))
        slot.clear()
        assertEquals(4, closed)
        val totals = slot.lookupTotals()
        assertEquals(4L, totals["INSTALLED"])
        assertEquals(1L, totals["WRONG_SEGMENT"])
        assertEquals(1L, totals["WRONG_EPOCH"])
        assertEquals(1L, totals["EXPIRED"])
        assertEquals(0L, totals["TRANSFERRED"])
    }
}
