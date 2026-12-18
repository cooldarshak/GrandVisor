package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DirectSelectionFrameReceiptTest {
    @Test fun rejectsStaleSurfaceSeekTimeAndWrongCamera() {
        val frame=DirectSelectionFrameReceipt("main",1,2,3,4,100,200)
        assertTrue(frame.matches(100,200,"main",3,4))
        assertFalse(frame.matches(101,200,"main",3,4))
        assertFalse(frame.matches(100,201,"main",3,4))
        assertFalse(frame.matches(100,200,"other",3,4))
        assertFalse(frame.matches(100,200,"main",4,4))
        assertFalse(frame.matches(100,200,"main",3,5))
    }

    @Test fun surfaceRecreateAndRebindInvalidatePreviousGeneration() {
        val epoch=DirectSurfaceEpoch()
        assertTrue(epoch.created(1))
        val first=epoch.generation
        assertFalse(epoch.created(2))
        assertEquals(first,epoch.generation)
        epoch.rebind(3)
        assertTrue(epoch.generation>first)
        val rebound=epoch.generation
        epoch.destroyed()
        assertTrue(epoch.generation>rebound)
        assertTrue(epoch.created(4))
        assertFalse(epoch.accepts(true,3))
    }
}
