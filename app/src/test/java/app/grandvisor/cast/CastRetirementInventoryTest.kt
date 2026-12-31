package app.grandvisor.cast
import org.junit.Assert.*
import org.junit.Test

class CastRetirementInventoryTest {
    private class Owner(var retired:Boolean=false)
    @Test fun closeRequestIsNotAcknowledgementAndCapacityCannotGrow() {
        val inventory=CastRetirementInventory<Owner>(2){it.retired}
        val a=Owner(); val b=Owner(); val c=Owner()
        assertTrue(inventory.track(a))
        assertFalse(inventory.track(a))
        assertTrue(inventory.track(b))
        assertTrue(inventory.hasPending())
        assertEquals(2,inventory.size())
        assertThrows(IllegalStateException::class.java){inventory.track(c)}
        a.retired=true
        assertTrue(inventory.track(c))
        assertEquals(2,inventory.size())
        b.retired=true; c.retired=true
        assertFalse(inventory.hasPending())
        assertFalse(inventory.track(b))
    }
}
