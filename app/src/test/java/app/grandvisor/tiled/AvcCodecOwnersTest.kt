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
    }
}
