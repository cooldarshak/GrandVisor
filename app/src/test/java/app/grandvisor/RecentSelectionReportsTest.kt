package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecentSelectionReportsTest {
    @Test fun lateFrameUpdatesOnlyTheMatchingActionAndLeavesPublishedSnapshotAlone() {
        val reports = RecentSelectionReports()
        val input = PlanA31InputReceipt(null, 100_000_000L, "ANDROID_POINTER_DISPATCH")
        val first = JSONObject().put("id", 1L).put("outcome", "SUPERSEDED")
            .put("input", input.json("SUPERSEDED"))
        reports.record(first)
        reports.record(JSONObject().put("id", 2L))

        input.frameCommitted(145_000_000L)
        reports.recordFeedback(1L, input.json("ACCEPTED"))

        assertEquals(2L, reports.latest()!!.getLong("id"))
        val updated = reports.byId(1L)!!.getJSONObject("input")
        assertEquals(45.0, updated.getDouble("handlerToFrameCommitMs"), 0.001)
        assertEquals("SUPERSEDED", updated.getString("result"))
        assertEquals("UNVERIFIED", updated.getString("visibleAcknowledgement"))
        assertTrue(first.getJSONObject("input").isNull("feedbackFrameCommitNs"))
        assertFalse(reports.latest()!!.has("input"))

        for (id in 3L..12L) reports.record(JSONObject().put("id", id))
        reports.recordFeedback(1L, input.json("ACCEPTED"))
        assertNull(reports.byId(1L))
    }
}
