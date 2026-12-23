package app.grandvisor

import org.json.JSONObject

/** Client clocks only. The union of read windows is occupancy, not an
 * assertion that removing the network would save that much wall time. */
internal object A4SwitchPhases {
    fun report(timing:JSONObject?,queue:JSONObject,handlerToIntentMs:Double):JSONObject? {
        if (timing==null || timing.optInt("dropped",-1)!=0 ||
            !handlerToIntentMs.isFinite() || handlerToIntentMs<0) return null
        val arm=queue.optLong("armedFromTapNs",-1)
        val claim=queue.optLong("claimFromTapNs",-1)
        val open=queue.optLong("openedFromTapNs",-1)
        val callback=queue.optLong("submittedFromTapNs",-1)
        if (arm<0 || claim<arm || open<claim || callback<open) return null
        val arms=timing.optJSONArray("arms") ?: return null
        val chosen=arms.optJSONObject(arms.length()-1) ?: return null
        val group=queue.optInt("group",-1)
        if (group<0 || chosen.optInt("group",-1)!=group) return null
        val reads=timing.optJSONArray("reads") ?: return null
        val windows=ArrayList<Pair<Double,Double>>(reads.length())
        val joined=ArrayList<Pair<Double,Double>>()
        val network=ArrayList<Pair<Double,Double>>()
        val armMs=arm/1e6
        var failed=0
        for (i in 0 until reads.length()) {
            val read=reads.optJSONObject(i) ?: return null
            if (read.optString("source")=="CACHE") continue
            val shared=read.optString("source")=="JOINED"
            val end=read.optDouble("endMs",Double.NaN)
            // Joined video has an end and a wait duration. Joined metadata
            // can carry an exact start. Do not count shared bytes as a new read.
            val wait=read.optDouble("waitMs",Double.NaN)
            val start=if(shared && !read.has("beginMs") && wait>=0 && wait.isFinite())
                (end-wait).coerceAtLeast(0.0) else read.optDouble("beginMs",Double.NaN)
            if (!start.isFinite() || !end.isFinite() || start<0 || end<start) return null
            if (start>=armMs) continue
            if (!read.optBoolean("completed")) failed++
            val interval=start to minOf(armMs,end)
            windows.add(interval)
            if(shared)joined.add(interval) else network.add(interval)
        }
        fun union(input:MutableList<Pair<Double,Double>>):Double {
            input.sortBy { it.first }
            var through=0.0
            var occupied=0.0
            for ((start,end) in input) {
                occupied+=(end-maxOf(through,start)).coerceAtLeast(0.0)
                through=maxOf(through,end)
            }
            return occupied
        }
        val occupied=union(windows)
        val result=JSONObject().put("scope","CLIENT_READ_UNION_AND_CODEC_RECEIPTS_NOT_DISPLAY")
            .put("handlerToIntentMs",handlerToIntentMs)
            .put("readUnionMs",occupied).put("readWindows",windows.size).put("failedWindows",failed)
            .put("joinedUnionMs",union(joined)).put("networkUnionMs",union(network))
            .put("otherPreArmMs",(armMs-occupied).coerceAtLeast(0.0))
            .put("armToClaimMs",(claim-arm)/1e6).put("claimToOpenMs",(open-claim)/1e6)
            .put("openToCallbackMs",(callback-open)/1e6)
        val scheduled=chosen.optDouble("expectedWaitMs",Double.NaN)
        if (scheduled.isFinite() && scheduled>=0) {
            result.put("scheduledAtArmMs",scheduled)
                .put("callbackMinusScheduleMs",(callback-arm)/1e6-scheduled)
        }
        return result
    }
}
