package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class SpeculativeMemoryAdmissionTest {
    @Test fun sameGroupSharesOnlyItsOwnForecastAndPreservesOutstandingLeases() {
        for (releaseStreamFirst in listOf(false,true)) {
            val gate=SpeculativeMemoryAdmission()
            val competing=gate.beginForeground(10)
            val group=gate.beginGroup(60)
            assertNull(group.claim(91,100))
            val handle=requireNotNull(group.claim(80,100))
            assertEquals(10L,gate.budgetSnapshot().optionalRemaining(100))
            assertNull(group.claim(10,100))
            if (releaseStreamFirst) {
                handle.close()
                assertEquals(30L,gate.budgetSnapshot().optionalRemaining(100))
            }
            group.close()
            group.close()
            assertEquals(if (releaseStreamFirst) 90L else 10L,gate.budgetSnapshot().optionalRemaining(100))
            handle.close()
            handle.close()
            assertNull(group.claim(10,100))
            competing.close()
            assertEquals(100L,gate.budgetSnapshot().optionalRemaining(100))
        }
    }
    @Test fun build190SevenFeedChargeFitsWithoutChargingTheSameInputTwice() {
        val gate=SpeculativeMemoryAdmission()
        val group=gate.beginGroup(7L*8*1024*1024)
        assertNull(gate.tryReserve(121216698,170211264))
        val handle=requireNotNull(group.claim(121216698,170211264))
        group.close()
        handle.close()
        assertEquals(0L,gate.snapshot().first)
    }
    @Test fun overlappingForecastsShareOneLimitAndReleaseOnce() {
        val gate = SpeculativeMemoryAdmission()
        val first = requireNotNull(gate.tryReserve(40, 100))
        val second = requireNotNull(gate.tryReserve(60, 100))
        assertNull(gate.tryReserve(1, 100))
        assertNull(gate.tryReserve(1, 20))
        assertEquals(100L to 100L, gate.snapshot())
        first.close(); first.close()
        assertEquals(60L to 100L, gate.snapshot())
        second.close()
        assertEquals(0L to 100L, gate.snapshot())
        assertNull(gate.tryReserve(Long.MAX_VALUE, 100))
    }
    @Test fun invalidObservationsAndPressureDoNotCreateAReservation() {
        assertNull(SpeculativeMemoryAdmission.charge(0, 10))
        assertNull(SpeculativeMemoryAdmission.charge(Long.MAX_VALUE, 10))
        assertEquals(8L * 1024 * 1024 + 50L, SpeculativeMemoryAdmission.charge(10, 20))
        assertEquals(0L, SpeculativeMemoryAdmission.limit(NativeStitchingDeviceBudget.Headroom(true, true, 1000, 100, 1000)))
        assertEquals(50L, SpeculativeMemoryAdmission.limit(NativeStitchingDeviceBudget.Headroom(false, false, 1000, 200, 100)))
    }

    @Test fun foregroundIsNeverRejectedAndBlocksOnlyNewSpeculation() {
        val gate = SpeculativeMemoryAdmission()
        val optional = requireNotNull(gate.tryReserve(40, 100))
        val mandatory = gate.beginForeground(90)
        assertNull(gate.tryReserve(1, 100))
        assertEquals(90L to 90L, gate.foregroundSnapshot())
        mandatory.close(); mandatory.close()
        val later = requireNotNull(gate.tryReserve(60, 100))
        later.close(); optional.close()
        assertEquals(0L to 100L, gate.snapshot())
        assertEquals(0L to 90L, gate.foregroundSnapshot())
    }

    @Test fun combinedForecastSnapshotCannotOverstateRemainingOptionalHeadroom(){
        val gate=SpeculativeMemoryAdmission()
        val optional=checkNotNull(gate.tryReserve(40,100))
        val mandatory=gate.beginForeground(50)
        val first=gate.budgetSnapshot()
        assertEquals(10L,first.optionalRemaining(100))
        val more=gate.beginForeground(Long.MAX_VALUE-50)
        assertEquals(0L,gate.budgetSnapshot().optionalRemaining(100))
        more.close();mandatory.close();optional.close()
        assertEquals(100L,gate.budgetSnapshot().optionalRemaining(100))
        assertEquals(40L,first.optional)
    }
}
