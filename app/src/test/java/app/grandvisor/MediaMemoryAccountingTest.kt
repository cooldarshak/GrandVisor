package app.grandvisor
import org.junit.Assert.*
import org.junit.Test
class MediaMemoryAccountingTest {
    @Test fun diagnosticsDistinguishSimultaneousPeakFromCurrentAndRetiredOwners() {
        val ledger = MediaMemoryAccounting()
        val a = Any(); val b = Any()
        val kind = MediaMemoryAccounting.Kind.CLEAR_SOURCE
        ledger.record(a, kind, 20)
        ledger.record(b, kind, 30, 10)
        assertTrue(ledger.diagnosticFields().contains("CLEAR_SOURCEPeakOwnedBytes=50"))
        ledger.record(a, kind, 0)
        val current = ledger.diagnosticFields()
        assertTrue(current.contains("CLEAR_SOURCEOwnedBytes=30"))
        assertTrue(current.contains("heapOwnerDetail=2:CLEAR_SOURCE:30:10"))
        ledger.record(b, kind, 0)
        assertTrue(ledger.diagnosticFields().contains("CLEAR_SOURCEOwnedBytes=0"))
        assertTrue(ledger.diagnosticFields().contains("CLEAR_SOURCEPeakOwnedBytes=50"))
        assertTrue(ledger.diagnosticFields().contains("heapOwnerDetail=NONE"))
    }

    @Test fun repeatedUpdatesAndEqualWeakKeysKeepExactTotals() {
        val ledger=MediaMemoryAccounting()
        val a=String(charArrayOf('a'));val equivalent=String(charArrayOf('a'))
        val b=Any()
        val kind=MediaMemoryAccounting.Kind.ARCHIVE_CACHE
        val other=MediaMemoryAccounting.Kind.SIDECAR
        ledger.record(a,kind,30,3)
        ledger.record(equivalent,kind,30,3)
        ledger.record(b,other,15,15)
        assertEquals(MediaMemoryAccounting.Usage(30,3),ledger.snapshot()[kind])
        repeat(20){ledger.record(a,kind,9,7)}
        assertEquals(MediaMemoryAccounting.Usage(9,7),ledger.snapshot()[kind])
        assertEquals(MediaMemoryAccounting.Usage(15,15),ledger.snapshot()[other])
        assertTrue(ledger.diagnosticFields().contains("ARCHIVE_CACHEPeakOwnedBytes=30"))
        ledger.record(equivalent,kind,0)
        ledger.record(b,other,0)
        assertTrue(ledger.snapshot().isEmpty())
        java.lang.ref.Reference.reachabilityFence(a)
        java.lang.ref.Reference.reachabilityFence(b)
    }
    @Test fun overflowCannotPartiallyPublishOwner() {
        val ledger=MediaMemoryAccounting()
        val a=Any();val b=Any()
        val kind=MediaMemoryAccounting.Kind.ARCHIVE_CACHE
        ledger.record(a,kind,Long.MAX_VALUE)
        try {
            ledger.record(b,kind,1)
            fail("overflow must reject publication")
        } catch (_:ArithmeticException) {}
        assertEquals(MediaMemoryAccounting.Usage(Long.MAX_VALUE,0),ledger.snapshot()[kind])
        ledger.record(a,kind,0)
        assertTrue(ledger.snapshot().isEmpty())
        java.lang.ref.Reference.reachabilityFence(a)
    }

    @Test fun transferRejectsEquivalentOwnerWithoutDoubleCharge() {
        val ledger=MediaMemoryAccounting()
        val a=String(charArrayOf('a'));val alias=String(charArrayOf('a'))
        val kind=MediaMemoryAccounting.Kind.CLEAR_SOURCE
        ledger.record(a,kind,44)
        assertThrows(IllegalArgumentException::class.java) { ledger.transfer(a,alias,kind,44) }
        assertEquals(MediaMemoryAccounting.Usage(44,0),ledger.snapshot()[kind])
        ledger.record(a,kind,0)
        assertTrue(ledger.snapshot().isEmpty())
    }

    @Test fun overlappingSourceTransfersKeepExactLiveAndPinnedOwnership() {
        val ledger=MediaMemoryAccounting()
        val kind=MediaMemoryAccounting.Kind.CLEAR_SOURCE
        val other=MediaMemoryAccounting.Kind.RELAY_EXCLUSIVE
        val retained=Any();val relay=Any()
        ledger.record(retained,kind,50,10)
        ledger.record(relay,other,17,17)
        val sources=List(8){Any()}
        sources.forEachIndexed{i,source->ledger.record(source,kind,(i+1L)*100L)}
        val before=ledger.snapshot()
        sources.forEachIndexed{i,source->
            ledger.transfer(source,retained,kind,(i+1L)*100L)
            assertEquals(before,ledger.snapshot())
        }
        ledger.record(retained,kind,0);ledger.record(relay,other,0)
        assertTrue(ledger.snapshot().isEmpty())
        java.lang.ref.Reference.reachabilityFence(sources)
    }

    @Test fun oneOwnerUpdatesInsteadOfAddingAndPinnedIsSubset() {
        val ledger = MediaMemoryAccounting()
        val a = Any(); val b = Any()
        val kind = MediaMemoryAccounting.Kind.ARCHIVE_CACHE
        ledger.record(a,kind,10,4)
        ledger.record(a,kind,12,5)
        ledger.record(b,kind,7,2)
        assertEquals(MediaMemoryAccounting.Usage(19,7),ledger.snapshot()[kind])
        ledger.record(a,kind,0)
        assertEquals(MediaMemoryAccounting.Usage(7,2),ledger.snapshot()[kind])
        ledger.record(b,kind,0)
        assertTrue(ledger.snapshot().isEmpty())
    }
}
