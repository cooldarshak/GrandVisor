package app.grandvisor

import org.json.JSONObject

/** Main-thread reports for overlapping edits. Published diagnostic snapshots stay immutable. */
internal class RecentSelectionReports {
    private val reports = linkedMapOf<Long, JSONObject>()

    fun latest(): JSONObject? = reports.values.lastOrNull()
    fun byId(id: Long): JSONObject? = reports[id]

    fun record(report: JSONObject) {
        reports[report.getLong("id")] = report
        if (reports.size > HISTORY_LIMIT) reports.remove(reports.keys.first())
    }

    fun recordFeedback(id: Long, receipt: JSONObject) {
        val report = reports[id] ?: return
        val input = report.optJSONObject("input") ?: return
        if (receipt.isNull("feedbackFrameCommitNs") || !input.isNull("feedbackFrameCommitNs")) return
        val updated = JSONObject(input, input.keys().asSequence().toList().toTypedArray())
        for (key in FRAME_RECEIPT_FIELDS) updated.put(key, receipt.opt(key) ?: JSONObject.NULL)
        reports[id] = JSONObject(report, report.keys().asSequence().toList().toTypedArray())
            .put("input", updated)
    }

    private companion object {
        const val HISTORY_LIMIT = 8
        val FRAME_RECEIPT_FIELDS = listOf("feedbackFrameCommitNs", "feedbackScope",
            "handlerToFrameCommitMs", "touchUpDispatchToFrameCommitMs")
    }
}
