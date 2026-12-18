package app.grandvisor

import org.json.JSONObject

/** Recover the private transaction sealed before cursor persistence. External
 * Downloads export remains at-least-once. Unexpected ownership fails closed. */
internal object PlanVTransportSealedAttempt {
    fun alreadyDelivered(before:JSONObject, envelope:JSONObject, name:String):Boolean {
        if(!envelope.getBoolean("advance") || before.has("pendingExport") ||
            before.getInt("cursor") != envelope.getInt("index")+1) return false
        val withReceipt=JSONObject(before.toString()).put("pendingExport",name)
            .put("pendingExportIndex",envelope.getInt("index"))
        recover(withReceipt,envelope,name)
        return true
    }

    fun recover(before:JSONObject, envelope:JSONObject, name:String):JSONObject {
        check(envelope.getString("kind")=="MEDIA_TRANSPORT_SEALED_ATTEMPT")
        val run=envelope.getLong("run");val index=envelope.getInt("index")
        val fingerprint=envelope.getString("fingerprint")
        check(name=="plan-v-transport-$run-$index.json")
        check(before.getLong("run")==run && before.getString("fingerprint")==fingerprint)
        val after=envelope.getJSONObject("checkpointAfter")
        val record=envelope.getJSONObject("record")
        check(after.getLong("run")==run && after.getString("fingerprint")==fingerprint &&
            after.getLong("seed")==before.getLong("seed") && after.getString("salt")==before.getString("salt") &&
            after.getLong("anchor")==before.getLong("anchor"))
        check(record.getLong("run")==run && record.getLong("seed")==before.getLong("seed") &&
            record.getString("inputsDigest")==fingerprint && after.getString("pendingExport")==name &&
            after.getInt("pendingExportIndex")==index)
        val advance=envelope.getBoolean("advance")
        val expectedCursor=index+if(advance)1 else 0
        check(after.getInt("cursor")==expectedCursor)
        val oldCursor=before.getInt("cursor")
        check(oldCursor==index || (oldCursor==expectedCursor && before.optString("pendingExport")==name))
        val old=before.getJSONArray("summaries");val next=after.getJSONArray("summaries")
        if(oldCursor==index && !(advance && before.optString("pendingExport")==name)) {
            check(next.length()==old.length()+if(advance)1 else 0)
            for(i in 0 until old.length()) check(old.getJSONObject(i).toString()==next.getJSONObject(i).toString())
        } else check(old.toString()==next.toString())
        if(advance) check(next.length()>0 && next.getJSONObject(next.length()-1).toString()==record.getJSONObject("attempt").getJSONObject("summary").toString())
        // Callers may clear the exported receipt; never mutate sealed bytes.
        return JSONObject(after.toString())
    }
}
