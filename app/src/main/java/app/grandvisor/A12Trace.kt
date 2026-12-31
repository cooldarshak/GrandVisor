package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Diagnostic events only. Numeric counters and static labels, never media, URIs or request headers. */
internal object A12Trace {
    // These checks run on the playback looper as well as on workers.
    // Keep the export's ASCII allowlist without creating a regex matcher per field.
    private fun validLabel(value: String): Boolean {
        if (value.length !in 1..48) return false
        for (char in value) {
            if (char !in 'a'..'z' && char !in 'A'..'Z' && char !in '0'..'9' && char != '_') return false
        }
        return true
    }

    private class Event(val step: String, val atNs: Long, val fields: Array<out Pair<String, Long>>) {
        fun json(): JSONObject {
            val counters = JSONObject()
            for ((key, value) in fields) counters.put(key, value)
            return JSONObject().put("step", step).put("atNs", atNs).put("counters", counters)
        }
    }
    private val stageCount = java.util.concurrent.atomic.AtomicLong()
    fun stageCreated() { stageCount.incrementAndGet() }

    private class Journal {
        val stagesAtOpen = stageCount.get()
        var stagesAtClose: Long? = null
        val events = ArrayList<Event>()
        var dropped = 0
        val readers = ArrayList<A12ProgressiveDelivery>()
        var truncated = false
        var finalized = false
    }
    private val journals = linkedMapOf<Long, Journal>()
    // IDs from AppState increase for the lifetime of this process. Late
    // callbacks cannot recreate a complete-looking history after eviction.
    private var evictedThrough=0L
    private var evictions = 0L
    private var evictedEvents = 0L
    private var evictedTerminal = 0L
    private var terminal = 0L
    private var late = 0L
    private var lateFinalizations = 0L
    private var droppedEvents = 0L
    private var droppedReaders = 0L
    private val process by lazy { java.util.UUID.randomUUID().toString() }

    // Checkpoint cumulative process counters. An eviction may concern an
    // already saved intent and is distinct from a missing report in a run.
    @Synchronized fun checkpoint(run: JSONObject) {
        val history = run.optJSONArray("traceLoss") ?: JSONArray().also { run.put("traceLoss",it) }
        val previous = history.optJSONObject(history.length()-1)
        val snapshot = if (previous != null && previous.optString("process") == process) previous
            else JSONObject().put("process",process).also { history.put(it) }
        snapshot.put("scope","PROCESS_CUMULATIVE").put("terminal",terminal)
            .put("evictedIntents",evictions).put("evictedTerminal",evictedTerminal)
            .put("evictedEvents",evictedEvents).put("evictedThrough",evictedThrough)
            .put("lateAfterEviction",late).put("lateFinalizations",lateFinalizations)
            .put("droppedEvents",droppedEvents)
            .put("droppedReaders",droppedReaders)
    }

    @Synchronized fun event(intent: Long, step: String, atNs: Long = System.nanoTime(),
                            vararg fields: Pair<String, Long>) {
        if (intent <= 0) return
        // Late callbacks must not evict another live reader or recreate
        // an apparently complete history for a retired intent.
        if (intent <= evictedThrough && intent !in journals) {
            late++
            // After eviction we can count callbacks but cannot deduplicate
            // them against the discarded journal's terminal event.
            if (step == "finalize") lateFinalizations++
            droppedEvents++
            return
        }
        val journal = journals.getOrPut(intent) { Journal() }
        if (journals.size > 32) {
            val oldest=journals.keys.first()
            val retired = checkNotNull(journals.remove(oldest))
            evictions++
            evictedEvents += retired.events.size
            if (retired.finalized) evictedTerminal++
            evictedThrough=maxOf(evictedThrough,oldest)
        }
        if (step == "finalize" && !journal.finalized) {
            terminal++
            journal.finalized = true
            journal.stagesAtClose = stageCount.get()
        }
        if (journal.events.size >= 128 || !validLabel(step) || fields.size > 16 ||
            fields.any { !validLabel(it.first) }) {
            journal.dropped++
            droppedEvents++
            return
        }
        journal.events.add(Event(step, atNs, fields.copyOf()))
    }

    @Synchronized fun acceptingDelivery(intent: Long): Boolean = journals[intent]?.finalized == false

    @Synchronized fun bindReader(intent: Long, atlas: Long, group: Int, epoch: Long): A12ProgressiveDelivery? {
        val journal = journals[intent] ?: return null
        if (journal.finalized || atlas <= 0L || group < 0 || epoch < 0L) return null
        if (journal.readers.size >= 8) {
            journal.truncated = true
            droppedReaders++
            return null
        }
        return A12ProgressiveDelivery(intent,atlas,group,epoch).also { journal.readers.add(it) }
    }

    @Synchronized fun reader(intent: Long, token: String): JSONObject? =
        journals[intent]?.readers?.firstNotNullOfOrNull { reader ->
            reader.snapshot().takeIf { it.optString("reader") == token }
        }

    @Synchronized fun snapshot(intent: Long): JSONObject? = journals[intent]?.let {
        JSONObject().put("events",JSONArray(it.events.map(Event::json))).put("dropped",it.dropped)
            .put("progressiveReaders",JSONArray(it.readers.map { reader -> reader.snapshot() }))
            .put("progressiveTruncated",it.truncated)
            .put("stagesCreatedProcessWide",(it.stagesAtClose ?: stageCount.get()) - it.stagesAtOpen)
    } ?: if (intent in 1..evictedThrough) JSONObject().put("events",JSONArray()).put("dropped",1).put("evicted",true) else null
}
