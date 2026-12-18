package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ControllerAttachmentTest {
    @Test fun olderStopAndDestroyCannotPauseOrRetireTheNewController() {
        val owner=ControllerAttachment()
        val first=Any()
        val second=Any()
        var predecessorRetired=0
        var successorRetired=0
        var pauses=0
        var sharedStops=0
        assertNull(owner.replace(first){ predecessorRetired++ })
        val retire=owner.replace(second){ successorRetired++ }
        assertFalse(owner.owns(first))
        assertTrue(owner.owns(second))
        // Replacement does not have to wait for the old onDestroy.
        requireNotNull(retire).invoke()
        assertEquals(1,predecessorRetired)
        assertEquals(0,successorRetired)
        // The old onStop's shared pause and onDestroy's process retirement
        // use the same token checks as MainActivity and PlaybackLifetime.
        if(owner.owns(first)) pauses++
        if(owner.detach(first)) sharedStops++
        assertEquals(0,pauses)
        assertEquals(0,sharedStops)
        assertTrue(owner.attached)
        assertTrue(owner.owns(second))
        assertTrue(owner.detach(second))
        assertFalse(owner.attached)
    }

    @Test fun reentrantAttachDuringPredecessorCleanupKeepsNewestOwner() {
        val owner=ControllerAttachment()
        val first=Any()
        val second=Any()
        val third=Any()
        var secondRetired=0
        var thirdRetired=0
        owner.replace(first) {
            assertTrue(owner.owns(second))
            requireNotNull(owner.replace(third) { thirdRetired++ }).invoke()
        }
        requireNotNull(owner.replace(second) { secondRetired++ }).invoke()
        assertFalse(owner.owns(first))
        assertFalse(owner.owns(second))
        assertTrue(owner.owns(third))
        assertFalse(owner.detach(second))
        assertEquals(1,secondRetired)
        assertEquals(0,thirdRetired)
        requireNotNull(owner.clear()).invoke()
        assertEquals(1,thirdRetired)
        assertFalse(owner.attached)
        assertNull(owner.clear())
    }

    @Test fun sameTokenRefreshDoesNotRetireCurrentController() {
        val owner=ControllerAttachment()
        val token=Any()
        var old=0
        var new=0
        assertNull(owner.replace(token) { old++ })
        assertNull(owner.replace(token) { new++ })
        requireNotNull(owner.clear()).invoke()
        assertEquals(0,old)
        assertEquals(1,new)
    }
}
