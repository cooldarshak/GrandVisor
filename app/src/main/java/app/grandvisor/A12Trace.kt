package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Diagnostic events only. Numeric counters and static labels, never media, URIs or request headers. */
internal object A12Trace {
    private val label = Regex("[A-Za-z0-9_]{1,48}")
    private class Journal {
        val events = ArrayList<JSONObject>()
        var dropped = 0
    }
    private val journals = linkedMapOf<Long, Journal>()

    @Synchronized fun event(intent: Long, step: String, atNs: Long = System.nanoTime(),
                            vararg fields: Pair<String, Long>) {
        if (intent <= 0) return
        val journal = journals.getOrPut(intent) { Journal() }
        if (journals.size > 32) journals.remove(journals.keys.first())
        if (journal.events.size >= 128 || !step.matches(label) || fields.size > 16 ||
            fields.any { !it.first.matches(label) }) {
            journal.dropped++
            return
        }
        val counters = JSONObject()
        for ((key, value) in fields) counters.put(key, value)
        journal.events.add(JSONObject().put("step",step).put("atNs",atNs).put("counters",counters))
    }

    @Synchronized fun snapshot(intent: Long): JSONObject? = journals[intent]?.let {
        JSONObject().put("events",JSONArray(it.events)).put("dropped",it.dropped)
    }
}
