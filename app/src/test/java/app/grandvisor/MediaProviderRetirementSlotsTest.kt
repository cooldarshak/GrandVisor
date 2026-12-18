package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MediaProviderRetirementSlotsTest {
    @Test fun failedOrPendingRetirementRetainsBoundedAdmission() {
        val slots=MediaProviderRetirementSlots(3)
        val active=requireNotNull(slots.reserve())
        val building=requireNotNull(slots.reserve())
        val pending=requireNotNull(slots.reserve())
        assertNull(slots.reserve())
        // Construction failure has no live provider.
        slots.retired(building)
        val replacement=requireNotNull(slots.reserve())
        assertNull(slots.reserve())
        // Pending/failed shutdown is intentionally never released.
        assertEquals(3,slots.activeOwners())
        slots.retired(active)
        assertEquals(2,slots.activeOwners())
        assertThrows(IllegalStateException::class.java){slots.retired(active)}
        slots.retired(pending)
        slots.retired(replacement)
        assertEquals(0,slots.activeOwners())
    }
}
