package app.grandvisor.cast.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RetainedLayoutSubmissionTest {
    @Test fun roundTripsOnlyTheExactLoadRevisionAndVisibleWindowCount() {
        val pending = RetainedLayoutSubmission("incumbent", 3_000_000_000, 2)
        assertEquals(pending, RetainedLayoutSubmission.decode(pending.packet()))
        assertNotEquals(pending, RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", 3)))
        assertNotEquals(pending, RetainedLayoutSubmission.decode(pending.packet().put("playbackId", "replacement")))
        assertNotEquals(pending, RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 1)))
    }

    @Test fun malformedReceiptsCannotBeCoercedIntoAValidRevision() {
        val pending = RetainedLayoutSubmission("incumbent", 3, 2)
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", "3")))
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", 3.1)))
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("layoutRevision", 0)))
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 0)))
        assertEquals(8, RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 8))?.visibleWindows)
        assertNull(RetainedLayoutSubmission.decode(pending.packet().put("visibleWindows", 9)))
    }
}
