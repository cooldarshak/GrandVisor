package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** Main-looper Media3 callback times, never a claim about audible output.
 * Counters belong to one FeedPlayer. Missing or overwritten events remain visible. */
internal class A401AudioEvents {
    private data class Event(val serial:Long,val ns:Long,val sinceFeedMs:Long)
    private val recent=ArrayDeque<Event>()
    fun record(serial:Long,ns:Long,sinceFeedMs:Long) {
        if (recent.size>=32) recent.removeFirst()
        recent.addLast(Event(serial,ns,sinceFeedMs))
    }
    fun attach(row:JSONObject,action:JSONObject?) {
        val first=action?.optJSONObject("before")?.optJSONObject("decoderLifecycle")
            ?.optLong("audioUnderruns",-1) ?: return
        val count=action.optLong("audioUnderrunDelta",-1)
        val handler=row.optLong("handlerNs",-1)
        if(first<0 || count<0 || handler<0)return
        val arm=row.optDouble("handlerToArmMs",Double.NaN)
        val callback=arm+row.optDouble("armToCodecCallbackMs",Double.NaN)
        val moving=row.optDouble("handlerToMovingLayoutSubmissionMs",Double.NaN)
        val events=JSONArray()
        for(e in recent) if(e.serial>first && e.serial<=first+count) {
            val time=(e.ns-handler)/1e6
            events.put(JSONObject().put("fromHandlerMs",time).put("sinceLastFeedMs",e.sinceFeedMs)
                .put("callbackPhase",when {
                    time<0 -> "BEFORE_APPLY"
                    time>=moving -> "AFTER_MOTION"
                    time<arm -> "PREPARATION"
                    time<callback -> "WAIT_FOR_CALLBACK"
                    time>=callback -> "AFTER_CALLBACK"
                    else -> "UNKNOWN"
                }))
        }
        row.put("audioUnderrunDelta",count).put("audioUnderrunCallbacks",events)
            .put("missingUnderrunCallbacks",count-events.length())
    }
}

internal object A401EditEvidence {
    /** Use all observed prerequisite reads, independently of VIDEO reads. Cache
     * hits prove use, not readiness at input. Stored picker counts cover only
     * the specific promoted receipt, not necessarily every requested source. */
    fun prerequisitePath(timing:JSONObject?):String {
        val reads=timing?.optJSONArray("reads") ?: return "UNKNOWN"
        if(timing.optInt("dropped")!=0)return "UNKNOWN"
        val paths=mutableSetOf<String>()
        for(i in 0 until reads.length()) {
            val read=reads.getJSONObject(i)
            if(read.optString("role") !in parents)continue
            paths+=when {
                !read.optBoolean("completed")->"UNKNOWN"
                read.optString("source")=="CACHE"->"CACHE"
                read.optString("source")=="JOINED"->"JOINED"
                read.optLong("requestId")>0->"UPSTREAM"
                else->"UNKNOWN"
            }
        }
        return when {
            "UNKNOWN" in paths -> "UNKNOWN"
            paths.size>1 -> "MIXED"
            else -> paths.singleOrNull() ?: "NO_READ_OBSERVED"
        }
    }
    private val parents=setOf("MASTER","VIDEO_PLAYLIST","INIT","PROGRAMME")

    // This classifier describes observed inputs, not a promise of display.
    // Keep mixed reads separate from a complete resident video hit.
    fun cohort(row:JSONObject):String {
        val path=row.optString("videoReadPath")
        return when {
            row.optString("operation")=="REMOVE" -> "REMOVAL"
            row.optBoolean("installedProjectionVerified") -> "INSTALLED"
            row.optString("preparedAtActivation")=="PARTIAL_INSTALL" -> "PARTIAL"
            path=="MIXED" || path=="JOINED" -> "PARTIAL"
            row.optString("prerequisiteReadPath") in listOf("MIXED","JOINED") -> "PARTIAL"
            path=="CACHE" && row.optString("prerequisiteReadPath")=="UPSTREAM" -> "PARTIAL"
            path=="CACHE" && row.optString("prerequisiteReadPath")=="CACHE" -> "CACHED_VIDEO"
            path=="UPSTREAM" && row.optString("prerequisiteReadPath")=="CACHE" -> "PARTIAL"
            row.optString("activationEvidence")=="COLD_VIDEO_READ" &&
                row.optString("prerequisiteReadPath")=="UPSTREAM" -> "COLD_VIDEO"
            else -> "UNKNOWN"
        }
    }

    /** Runs on the summary writer. Count unknowns, don't silently promote
     * missing action measurements to successful zero-latency edits. */
    fun operationSummary(rows: JSONArray): String {
        val buckets = linkedMapOf("new/replace" to IntArray(2), "installed" to IntArray(2),
            "remove" to IntArray(2))
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val key = when {
                row.optString("operation") == "REMOVE" -> "remove"
                row.optBoolean("installedProjectionVerified") -> "installed"
                else -> "new/replace"
            }
            val counts = buckets.getValue(key)
            counts[1]++
            if (row.optString("verdict") == "WITHIN_INTERNAL_LIMIT") counts[0]++
        }
        return buckets.entries.joinToString(" · ") { (label, counts) -> "$label ${counts[0]}/${counts[1]}" }
    }

    fun cohorts(rows:JSONArray):JSONObject {
        val all=(0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
        val result=JSONObject()
        for((key,group) in all.groupBy(::cohort)) {
            val observed=group.filter { it.optString("verdict") in listOf("WITHIN_INTERNAL_LIMIT","SLOW") }
            val times=observed.map { it.optDouble("handlerToMovingLayoutSubmissionMs",Double.NaN) }
                .filter { it.isFinite() && it>=0 }.sorted()
            val windows=group.mapNotNull { it.optJSONObject("uiWindow") }
            val audio=group.map { it.optLong("audioUnderrunDelta",-1) }.filter { it>=0 }
            val counts=JSONObject().put("attempted",group.size).put("timed",times.size)
                .put("withinInternalLimit",observed.count { it.optString("verdict")=="WITHIN_INTERNAL_LIMIT" })
                .put("uiFrames",windows.sumOf { it.optInt("frames") })
                .put("uiOverDeadline",windows.sumOf { it.optInt("overDeadline") })
                .put("audioWindows",audio.size).put("audioUnderruns",audio.sum())
                .put("prerequisitePaths",JSONObject(group.groupingBy {
                    it.optString("prerequisiteReadPath","UNKNOWN")
                }.eachCount()))
            if(times.isNotEmpty())counts.put("medianMs",(times[(times.size-1)/2]+times[times.size/2])/2)
            result.put(key,counts)
        }
        return result
    }

    fun followRetirement(row:JSONObject?,next:JSONObject,sameOwner:Boolean,lastRetiredNs:Long) {
        if(row==null || row.optString("retirementCheck")!="INTERMEDIATE" ||
            row.optBoolean("singleSourceObserved") || !row.isNull("failureReason"))return
        val start=row.optLong("handlerNs",-1)
        val end=next.optLong("handlerNs",-1)
        if(start<0 || end<=start)return
        val intent=next.optJSONObject("switchTiming")?.optJSONObject("atIntent")
        val installed=intent?.optInt("installedCount",-1) ?: -1
        val stillInstalled=installed>1 && intent?.optInt("visibleCount")==1 && intent.optInt("incomingCount")>0
        val motion=next.optDouble("handlerToMovingLayoutSubmissionMs",Double.NaN)
        val retireAfterApplyMs=(lastRetiredNs-end)/1e6
        row.put("nextApplyMs",(end-start)/1e6)
            .put("multiSlotAtNextApply",if(sameOwner && installed>0)installed>1 else JSONObject.NULL)
            .put("retirementOutcome",when {
                !sameOwner -> "OWNER_CHANGED"
                row.optBoolean("videoRetirementFailed")->"FAILED"
                lastRetiredNs in start..end -> {
                    row.put("handlerToSingleVideoRetirementMs",(lastRetiredNs-start)/1e6)
                    "RETIRED_BEFORE_NEXT_APPLY"
                }
                // Build 29: the old publication was already claimed. One
                // hidden source was present at Apply but retired before the
                // new motion. Slot presence alone did not prove cancellation.
                stillInstalled && retireAfterApplyMs>0 && retireAfterApplyMs<=motion -> {
                    row.put("handlerToSingleVideoRetirementMs",(lastRetiredNs-start)/1e6)
                        .put("nextApplyToSingleVideoRetirementMs",retireAfterApplyMs)
                    "RETIRED_DURING_NEXT_APPLY"
                }
                stillInstalled -> "SUPERSEDED_STILL_INSTALLED"
                else -> "UNVERIFIED"
            })
        // Never promote a video-only receipt to a full single-graph observation.
    }

    // "Mixed" can mean one network read or almost the entire composition.
    // Require the same kind and number of requests, not just the same label.
    private fun observedReadMix(row:JSONObject):Map<Pair<String,String>,Int>? {
        val timing=row.optJSONObject("switchTiming") ?: return null
        val reads=timing.optJSONArray("reads") ?: return null
        if(reads.length()==0 || timing.optInt("dropped",-1)!=0)return null
        val mix=mutableMapOf<Pair<String,String>,Int>()
        for(index in 0 until reads.length()) {
            val read=reads.getJSONObject(index)
            val role=read.optString("role")
            if(!read.optBoolean("completed") || role.isBlank())return null
            val origin=when {
                read.optString("source")=="CACHE"->"CACHE"
                read.optString("source")=="JOINED"->"JOINED"
                read.optLong("requestId")>0->"UPSTREAM"
                else->return null
            }
            val key=role to origin
            mix[key]=(mix[key] ?: 0)+1
        }
        return mix
    }

    // Retry alternating arms only until the first comparable adjacent pair.
    // Never choose the faster pair.
    fun pacingAttempts(rows:JSONArray):JSONObject {
        if(rows.length()<2)return comparePacing(rows)
        // Prefer adjacent attempts. A seek can prime the next attempt very
        // differently, so also check opposite arms across repeats. Order by
        // distance, never by the measured latency or direction of the delta.
        fun pair(i:Int,j:Int)=comparePacing(JSONArray().put(rows.getJSONObject(i)).put(rows.getJSONObject(j)))
            .put("startIndex",i).put("endIndex",j)
        val first=pair(0,1)
        if(first.optString("status")=="MATCHED")return first
        var result=first
        for(distance in 1 until rows.length()) {
            for(i in 0 until rows.length()-distance) {
                val j=i+distance
                if(i==0 && j==1)continue
                if(rows.getJSONObject(i).opt("pacingEnabled")==rows.getJSONObject(j).opt("pacingEnabled"))continue
                result=pair(i,j).put("firstAttempt",first)
                if(result.optString("status")=="MATCHED")return result
            }
        }
        return result
    }

    /** Supplemental only. Preserve every attempted edit and decline the
     * paired delta if input, exposure or activation conditions differ. */
    fun comparePacing(rows:JSONArray):JSONObject {
        val result=JSONObject().put("scope","SAME_REPLAY_EDIT_OBSERVATIONAL")
        fun reject(reason:String)=result.put("status",reason)
        if(rows.length()!=2)return reject("INCOMPLETE")
        val a=rows.getJSONObject(0)
        val b=rows.getJSONObject(1)
        if(a.opt("pacingEnabled") !is Boolean || b.opt("pacingEnabled") !is Boolean ||
            a.getBoolean("pacingEnabled")==b.getBoolean("pacingEnabled"))return reject("NO_CONTRAST")
        val on=if(a.getBoolean("pacingEnabled")) a else b
        val off=if(a===on) b else a
        if(on.optLong("pacedRenders",-1)<=0 || off.optLong("pacedRenders",-1)!=0L)return reject("NO_EXPOSURE")
        for(key in listOf("requestedChannelIds","priorChannelIds","dwellMs","thermalBefore","thermalAfter",
            "networkEpoch","networkEpochAfter","activationEvidence","videoReadPath","prerequisiteReadPath")) {
            if(a.isNull(key) || b.isNull(key) || a.optString(key)=="UNKNOWN" ||
                a.optString(key)!=b.optString(key))return reject("UNMATCHED_$key")
        }
        if(a.optLong("networkEpoch")!=a.optLong("networkEpochAfter"))return reject("NETWORK_CHANGED")
        val reserveA=a.optLong("bufferBeforeMs",-1)
        val reserveB=b.optLong("bufferBeforeMs",-1)
        // Same configured route does not imply the same pre-edit reserve.
        // One source group of slack at most, also within 20% of the lower reserve.
        if(minOf(reserveA,reserveB)<4000L || abs(reserveA-reserveB)>minOf(5760L,minOf(reserveA,reserveB)/5))
            return reject("UNMATCHED_BUFFER")
        if(cohort(a)!=cohort(b) || cohort(a)=="UNKNOWN")return reject("UNMATCHED_READINESS")
        for(key in listOf("pickerPromoted","pickerFragmentsStoredBeforeApply","pickerPlaylistsBeforeApply","pickerInitsBeforeApply"))
            if(a.optJSONObject("switchTiming")?.opt(key)!=b.optJSONObject("switchTiming")?.opt(key))
                return reject("UNMATCHED_$key")
        val mix=observedReadMix(a)
        if(mix==null || mix!=observedReadMix(b))return reject("UNMATCHED_READ_MIX")
        val ids=a.getJSONArray("requestedChannelIds")
        for(i in 0 until ids.length()) {
            val id=ids.optInt(i,-1)
            if(id<=0)return reject("UNKNOWN_CHANNEL")
            val key="channel-$id"
            val height=a.optJSONObject("renditionHeights")?.optInt(key) ?: 0
            if(height<=0 || b.optJSONObject("renditionHeights")?.optInt(key)!=height)return reject("UNMATCHED_RENDITION")
        }
        val first=a.optLong("selectionPositionMs",-1)
        val second=b.optLong("selectionPositionMs",-1)
        if(first<0 || second<0 || abs(first-second)>250)return reject("UNMATCHED_POSITION")
        val deltas=JSONObject()
        for(key in listOf("handlerToMovingLayoutSubmissionMs","handlerToArmMs","armToCodecCallbackMs",
            "longestObservedEglGapWithinInteractionMs","audioUnderrunDelta")) {
            val enabled=on.optDouble(key,Double.NaN)
            val disabled=off.optDouble(key,Double.NaN)
            if(!enabled.isFinite() || !disabled.isFinite() || enabled<0 || disabled<0)return reject("MISSING_$key")
            deltas.put(key,enabled-disabled)
        }
        if(listOf(on,off).any { !it.optBoolean("allRequestedFramesVerified") ||
                it.optString("verdict") !in listOf("WITHIN_INTERNAL_LIMIT","SLOW") })
            return reject("UNVERIFIED_MOTION")
        // A different armed cut can itself be a consequence of pacing.
        // Report that outcome instead of excluding the slower treatment.
        fun cut(row:JSONObject):Long? {
            val arms=row.optJSONObject("switchTiming")?.optJSONArray("arms") ?: return null
            val group=row.optJSONObject("cameraQueue")?.optInt("group",-1) ?: return null
            if(group<0)return null
            return (0 until arms.length()).mapNotNull { arms.optJSONObject(it) }
                .singleOrNull { it.optInt("group",-1)==group }?.optLong("cutUs",-1)?.takeIf { it>=0 }
        }
        val enabledCut=cut(on)
        val disabledCut=cut(off)
        if(enabledCut!=null && disabledCut!=null)
            result.put("sameArmedCut",enabledCut==disabledCut).put("enabledMinusDisabledCutUs",enabledCut-disabledCut)
        return result.put("status","MATCHED").put("enabledMinusDisabled",deltas)
    }
}
