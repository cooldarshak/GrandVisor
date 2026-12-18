package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class AcceptedTimingPreviewTest {
    @Test fun rejectedQueuedPreviewCannotSuppressReplenishmentAtNewSeek() {
        val receipt=AcceptedTimingPreview(0L..100L)
        receipt.acknowledge(200L..300L,false)
        assertEquals(0L..100L,receipt.current())
        assertFalse(receipt.current()!!.contains(250L))
        receipt.acknowledge(200L..300L,true)
        assertTrue(receipt.current()!!.contains(250L))
    }
    @Test fun rejectedFirstPreviewLeavesCoverageUnknown() {
        val receipt=AcceptedTimingPreview<LongRange>()
        receipt.acknowledge(0L..100L,false)
        assertNull(receipt.current())
    }
}
