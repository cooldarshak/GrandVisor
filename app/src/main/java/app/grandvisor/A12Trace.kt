package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Diagnostic events only. Numeric counters and static labels, never media, URIs or request headers. */
internal object A12Trace {
    private val label = Regex("[A-Za-z0-9_]{1,48}")
    private val stageCount = java.util.concurrent.atomic.AtomicLong()
    fun stageCreated() { stageCount.incrementAndGet() }

    private class Journal {
        val stagesAtOpen = stageCount.get()
        var stagesAtClose: Long? = null
        val events = ArrayList<JSONObject>()
        var dropped = 0
        val readers = ArrayList<A12ProgressiveDelivery>()
        var truncated = false
        var finalized = false
    }
    private val journals = linkedMapOf<Long, Journal>()
    // IDs from AppState increase for the lifetime of this process. Late
    // callbacks cannot recreate a complete-looking history after eviction.
    private var evictedThrough=0L

    @Synchronized fun event(intent: Long, step: String, atNs: Long = System.nanoTime(),
                            vararg fields: Pair<String, Long>) {
        if (intent <= 0) return
        val journal = journals.getOrPut(intent) {
            Journal().also { if (intent<=evictedThrough) it.dropped++ }
        }
        if (journals.size > 32) {
            val oldest=journals.keys.first()
            journals.remove(oldest)
            evictedThrough=maxOf(evictedThrough,oldest)
        }
        if (step == "finalize" && !journal.finalized) {
            journal.finalized = true
            journal.stagesAtClose = stageCount.get()
        }
        if (journal.events.size >= 128 || !step.matches(label) || fields.size > 16 ||
            fields.any { !it.first.matches(label) }) {
            journal.dropped++
            return
        }
        val counters = JSONObject()
        for ((key, value) in fields) counters.put(key, value)
        journal.events.add(JSONObject().put("step",step).put("atNs",atNs).put("counters",counters))
    }

    @Synchronized fun acceptingDelivery(intent: Long): Boolean = journals[intent]?.finalized == false

    @Synchronized fun bindReader(intent: Long, atlas: Long, group: Int, epoch: Long): A12ProgressiveDelivery? {
        val journal = journals[intent] ?: return null
        if (journal.finalized || atlas <= 0L || group < 0 || epoch < 0L) return null
        if (journal.readers.size >= 8) {
            journal.truncated = true
            return null
        }
        return A12ProgressiveDelivery(intent,atlas,group,epoch).also { journal.readers.add(it) }
    }

    @Synchronized fun reader(intent: Long, token: String): JSONObject? =
        journals[intent]?.readers?.firstNotNullOfOrNull { reader ->
            reader.snapshot().takeIf { it.optString("reader") == token }
        }

    @Synchronized fun snapshot(intent: Long): JSONObject? = journals[intent]?.let {
        JSONObject().put("events",JSONArray(it.events)).put("dropped",it.dropped)
            .put("progressiveReaders",JSONArray(it.readers.map { reader -> reader.snapshot() }))
            .put("progressiveTruncated",it.truncated)
            .put("stagesCreatedProcessWide",(it.stagesAtClose ?: stageCount.get()) - it.stagesAtOpen)
    } ?: if (intent in 1..evictedThrough) JSONObject().put("events",JSONArray()).put("dropped",1) else null
}
