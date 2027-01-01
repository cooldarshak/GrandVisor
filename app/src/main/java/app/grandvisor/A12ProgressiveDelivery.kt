package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** One Media3 reader, including a distinct identity for each range retry.
 * Uses elapsedRealtime throughout. No comparison with nanoTime, Cast sender
 * receipts or a receiver clock. A complete unit proves data-source delivery,
 * independently of codec submission, frame motion and physical presentation. */
internal class A12ProgressiveDelivery(
    private val intent: Long, private val atlas: Long, private val group: Int, private val epoch: Long,
) {
    internal val reader = java.util.UUID.randomUUID().toString()
    private var available = -1L
    private var firstSize = 0
    private var units = 0
    private var consumed = -1L
    private var received = -1L
    private var verified = false
    private var failed = false
    private var closed = false

    @Synchronized fun offered(bytes: Int) {
        if (units++ == 0) {
            firstSize = bytes
            available = android.os.SystemClock.elapsedRealtime()
        }
    }

    @Synchronized fun consumed() {
        if (consumed < 0L && units > 0 && !closed && !failed)
            consumed = android.os.SystemClock.elapsedRealtime()
    }

    @Synchronized fun received(at: Long) {
        if (received < 0 && at > 0L) received = at
    }

    @Synchronized fun verified() { verified = true }
    @Synchronized fun failed() { failed = true }
    @Synchronized fun closed() { closed = true }

    @Synchronized fun snapshot(): JSONObject {
        val status = when {
            failed -> "FAILED"
            !verified && closed -> "CLOSED_UNVERIFIED"
            !verified -> "PENDING_PARENT"
            units == 0 -> "WHOLE_PARENT"
            consumed < 0 -> if (closed) "NO_COMPLETE_PREFIX_READ" else "PENDING_READER"
            received < 0 -> "SOURCE_END_UNAVAILABLE"
            consumed < available -> "CLOCK_UNAVAILABLE"
            consumed == received -> "SAME_CLOCK_TICK"
            consumed < received -> "CONSUMED_BEFORE_EOF"
            else -> "CONSUMED_AFTER_EOF"
        }
        return JSONObject().put("reader",reader).put("intent",intent).put("atlas",atlas)
            .put("group",group).put("epoch",epoch).put("unitsOffered",units)
            .put("parentVerified",verified).put("status",status).also {
                if (firstSize > 0) it.put("firstUnitStart",0).put("firstUnitEndExclusive",firstSize)
                    .put("firstUnitReadyMs",available)
                if (consumed >= 0) it.put("firstUnitConsumedMs",consumed)
                if (received > 0) it.put("lastSourceByteMs",received)
            }
    }

    companion object {
        /** Motion can finalize before the last byte arrives. Refresh only
         * already-bound readers on a later save. Never match on group alone
         * or rewrite a closed attempt's outcome, deadline or frame proof. */
        fun checkpoint(run: JSONObject) {
            val rows = run.optJSONArray("attempts") ?: return
            val gap = when {
                run.optBoolean("remote") || run.optString("ownerMode") in setOf("BAKED","RECEIVER","COMPOSED","RELAY") ->
                    "RECEIVER_CONSUMPTION_UNAVAILABLE"
                run.optBoolean("secure") -> "PROTECTED_PREFIX_UNAVAILABLE"
                run.optBoolean("live") -> "LIVE_PREFIX_UNAVAILABLE"
                run.optString("route") !in setOf("PHONE","TV") -> "OWNER_UNAVAILABLE"
                else -> null
            }
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                if (!row.optBoolean("initiated") || row.optString("experiment") !in setOf("E2","E6")) continue
                val report = row.optJSONObject("report")
                val id = row.optLong("intent",-1L)
                val readers = report?.optJSONArray("progressiveReaders")
                val unavailable = gap ?: when {
                    report == null || id <= 0 || report.optLong("intent",-1L) != id ||
                        row.optString("evidence") == "INTENT_MISMATCH" -> "INTENT_UNAVAILABLE"
                    report.has("receiver") || report.optJSONObject("a7")?.opt("senderOnly") != false ->
                        "RECEIVER_CONSUMPTION_UNAVAILABLE"
                    report.optInt("dropped") != 0 || report.optBoolean("progressiveTruncated") -> "TRACE_TRUNCATED"
                    readers == null || readers.length() == 0 -> "NO_PROGRESSIVE_READER"
                    else -> null
                }
                if (unavailable != null || readers == null) {
                    row.put("progressiveDelivery",unavailable ?: "NO_PROGRESSIVE_READER")
                    continue
                }
                val queue = report.optJSONObject("cameraQueue")
                val group = queue?.optInt("group",-1) ?: -1
                val epoch = report.optLong("submittedProgressiveEpoch",-1L)
                val submittedReader = report.optString("submittedProgressiveReader")
                var matches = 0
                var status = "SUBMITTED_READER_UNAVAILABLE"
                for (n in 0 until readers.length()) {
                    var proof = readers.getJSONObject(n)
                    if (proof.optLong("intent",-1L) != id) continue
                    if (proof.optString("status").startsWith("PENDING_")) {
                        A12Trace.reader(id,proof.optString("reader"))?.let {
                            readers.put(n,it)
                            proof = it
                        }
                    }
                    if (group >= 0 && epoch >= 0L && proof.optInt("group",-1) == group &&
                        proof.optLong("epoch",-1L) == epoch && submittedReader.isNotEmpty() &&
                        proof.optString("reader") == submittedReader) {
                        matches++
                        status = proof.optString("status")
                    }
                }
                row.put("progressiveDelivery",if (matches > 1) "AMBIGUOUS_RETRY" else status)
            }
        }
    }
}
