package app.grandvisor

import org.json.JSONObject

/** Find export receipts independently of the active workload fingerprint. */
internal object PlanVTransportPendingExports {
    fun find(values:Map<String,*>, currentKey:String, current:JSONObject):List<Pair<String,JSONObject>> =
        values.toSortedMap().mapNotNull { (key,value) ->
            if(!key.startsWith("checkpoint-") || value !is String) return@mapNotNull null
            val checkpoint=if(key==currentKey) current else runCatching { JSONObject(value) }.getOrNull() ?: return@mapNotNull null
            if(checkpoint.has("pendingExport")) key to checkpoint else null
        }
}
