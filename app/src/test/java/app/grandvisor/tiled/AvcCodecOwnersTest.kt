package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class AvcCodecOwnersTest {
    @Test fun overlapCountsBothAndLateReleaseCannotClearReplacement() {
        val owners = AvcCodecOwners()
        val first = owners.created()
        assertEquals(1, owners.count)
        assertFalse(owners.singleRunning())
        owners.started(first)
        assertEquals(first, owners.activeGeneration())
        val next = owners.created()
        owners.started(next)
        assertEquals(2, owners.count)
        assertFalse(owners.singleRunning())
        owners.finish(first, false, true)
        assertThrows(IllegalStateException::class.java) { owners.finish(first, true, true) }
        assertEquals(next, owners.activeGeneration())
        owners.finish(next, true, true)
        assertEquals(0, owners.count)
    }

    @Test fun failedReleaseCannotCertifyANewSingleOwner() {
        val owners = AvcCodecOwners()
        owners.finish(owners.created(), false, false)
        owners.started(owners.created())
        assertEquals(2, owners.count)
        assertFalse(owners.singleRunning())
        assertEquals(AvcCodecOwners.Snapshot(2, 2, listOf(2L), listOf(2L), 1), owners.snapshot())
    }

    @Test fun terminalSnapshotKeepsSlotAcknowledgementsForItsExactGeneration() {
        val owners = AvcCodecOwners()
        val old = owners.created()
        val latest = owners.created()
        owners.finish(latest, false, true, AvcCodecOwners.Slots().apply {
            inputAcquired = 17
            inputQueued = 16
            outputAcquired = 12
            outputReturned = 12
        })
        owners.finish(old, true, true, AvcCodecOwners.Slots())
        val report = owners.report()
        assertTrue(report.contains("terminalGeneration=$latest inputAcquired=17 inputQueued=16"))
        assertTrue(report.contains("outputAcquired=12 outputReturned=12"))
        assertTrue(report.contains("terminalInterruptedOrFailed=true terminalReleased=true"))
        assertTrue(owners.report(old).contains("terminalGeneration=$old inputAcquired=0 inputQueued=0"))
        assertFalse(owners.report(0L).contains("terminalGeneration="))
    }
}
