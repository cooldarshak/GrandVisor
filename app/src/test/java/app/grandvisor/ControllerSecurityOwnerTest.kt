package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ControllerSecurityOwnerTest {
    @Test fun unavailableWindowIsConservativeAndDetachDropsCallback() {
        val owner=ControllerSecurityOwner()
        assertTrue(owner.secure())
        var reads=0
        var failed=false
        owner.attach { reads++;if(failed)error("window retired");false }
        assertFalse(owner.secure())
        failed=true
        assertTrue(owner.secure())
        owner.detach()
        val afterDetach=reads
        assertTrue(owner.secure())
        assertEquals(afterDetach,reads)
    }

    @Test fun actualLastWindowStateIsRetainedAcrossControllerDetach() {
        val owner=ControllerSecurityOwner()
        var secure=true
        owner.attach { secure }
        secure=false
        owner.detach()
        assertFalse(owner.secure())
        secure=true
        assertFalse(owner.secure())
        owner.attach { secure }
        assertTrue(owner.secure())
    }
}
