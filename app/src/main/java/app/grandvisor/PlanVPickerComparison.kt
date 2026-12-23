package app.grandvisor

import android.os.SystemClock
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

internal object PlanVPickerComparison {
    data class Input(val dwellMs:Long, val warm:Boolean, val invalidate:Boolean=false,
                     val awaitPreparedCut: Boolean = false, val restoreDirectProgramme: Boolean = false)

    fun directPair(control: JSONObject, warm: JSONObject): JSONObject {
        val controlCallback = control.optDouble("firstDirectCodecCallbackMs")
        val warmCallback = warm.optDouble("firstDirectCodecCallbackMs")
        val warmSource = warm.optJSONObject("sourcePreload")
        val startMatches = PlanSTransitionEvidence.positionMatches(control.optLong("positionAtApplyMs", -1),
            warm.optLong("positionAtApplyMs", -1), 0)
        val sizesMatch = listOf("incumbentSize", "targetSize").all { key ->
            !control.isNull(key) && control.optString(key) == warm.optString(key)
        }
        val scope = when {
            listOf(control, warm).any { it.optString("result") != "DIRECT_OUTPUT_OBSERVED" } -> "DIRECT_ROUTE_UNVERIFIED"
            !startMatches || !sizesMatch -> "TIMELINE_OR_RENDITION_MISMATCH"
            control.optJSONObject("sourcePreload")?.optBoolean("consumed") == true -> "PRELOAD_USED_BY_CONTROL"
            warmSource?.optBoolean("preparedAtApply") != true || !warmSource.optBoolean("consumed") -> "SOURCE_PRELOAD_NOT_CONSUMED"
            !controlCallback.isFinite() || !warmCallback.isFinite() || controlCallback < 0 || warmCallback < 0 -> "CALLBACK_UNVERIFIED"
            else -> "MATCHED_CODEC_CALLBACK_ONLY"
        }
        return JSONObject().put("result", scope)
            .put("candidateMinusControlCallbackMs", if (scope == "MATCHED_CODEC_CALLBACK_ONLY") warmCallback - controlCallback else JSONObject.NULL)
    }
    internal fun fragmentProof(input:Input,fresh:Boolean,receipt:JSONObject?,output:JSONObject?):String {
        if(!input.warm || input.invalidate || !fresh || receipt==null) return "NO_CURRENT_PICKER_OWNER"
        if (!receipt.optBoolean("preparedFragment")) return "NOT_PREPARED"
        if (output==null) return if (receipt.optInt("fragments")>0) "TRANSFER_WITHOUT_PUBLICATION"
            else "NO_VERIFIED_CONSUMPTION"
        if (receipt.optLong("receipt")<=0 || receipt.optLong("receipt")!=output.optLong("receipt") ||
            receipt.optLong("cacheEpoch")<=0 || receipt.optLong("cacheEpoch")!=output.optLong("cacheEpoch") ||
            output.optString("scope")!="VERIFIED_GROUP_CACHE_PUBLICATION" || output.optInt("bytes")<=0)
            return "MISMATCHED_PICKER_OUTPUT"
        return if (output.optBoolean("nativeOutput")) "VERIFIED_NATIVE_GROUP" else "VERIFIED_REFERENCE_GROUP"
    }
    internal fun warmUseProof(input:Input,fresh:Boolean,receipt:JSONObject?,used:Long,discarded:Long):String {
        val exact=receipt!=null&&receipt.optString("scope")=="EXACT_PROMOTED_PICKER_RECEIPT"&&
            receipt.optLong("cacheEpoch",0L)>0L&&
            (receipt.optInt("playlists",0)>0||receipt.optInt("initializations",0)>0)
        return when{
            !input.warm->"CONTROL_NO_SPECULATIVE_PICKER_WARMUP"
            input.invalidate&&discarded>0&&used==0L->"GLOBAL_DISCARD_COUNTER_ONLY_NOT_SOURCE_PROOF"
            input.invalidate->"EXPLICIT_INVALIDATION_NO_MATCHED_DISCARD_EVIDENCE"
            fresh&&exact->"EXACT_PROMOTED_PICKER_RECEIPT_USED"
            fresh&&used>0->"UNSCOPED_CACHE_COUNTERS_ONLY_NOT_CONSUMPTION_PROOF"
            else->"NO_VERIFIED_WARM_HIT"
        }
    }
    suspend fun run(app:AppState,guard:()->Unit,channels:List<Channel>,anchor:Long,actions:JSONArray,seek:suspend(Long,String)->Unit,
                    select:suspend(List<Channel>,String,Input)->Unit) {
        if(channels.size<2){actions.put(JSONObject().put("action","PICKER").put("result","INAPPLICABLE_CHANNELS"));return}
        val sequence=listOf(Input(0,false),Input(0,true),Input(250,true),Input(1000,true),Input(2500,true),Input(2500,true,true))
        suspend fun selection(chosen:List<Channel>,name:String,input:Input) {
            val index=actions.length()
            select(chosen,name,input)
            if(index>=actions.length())return
            val row=actions.getJSONObject(index)
            val before=row.optJSONObject("before")
            val after=row.optJSONObject("after")
            var trace=after?.optJSONObject("latestFeedSelection")
            val fresh=trace!=null && trace.optLong("id",-1)>0 &&
                trace.optLong("id")!=before?.optJSONObject("latestFeedSelection")?.optLong("id")
            if (fresh && after?.optString("route")=="CLEAR_FINITE") {
                val expected=trace?.optLong("id")
                val deadline=SystemClock.elapsedRealtime()+4_000L
                while(trace?.optBoolean("hasMovingRequestedEglEdge")!=true && SystemClock.elapsedRealtime()<deadline){
                    guard()
                    val current=app.planVLatestSelectionTrace()
                    if(current==null || current.optLong("id")!=expected)break
                    trace=current
                    if(trace.optBoolean("hasMovingRequestedEglEdge") || trace.optString("outcome")!="IN_PROGRESS")break
                    delay(100L)
                }
            }
            val cacheA=before?.optJSONObject("finiteReplayCacheLifetimeTotals")
            val cacheB=after?.optJSONObject("finiteReplayCacheLifetimeTotals")
            fun delta(key:String):Long?=if(cacheA!=null && cacheB!=null && cacheA.has(key)&&cacheB.has(key))
                cacheB.getLong(key)-cacheA.getLong(key) else null
            val used=listOfNotNull(delta("WARMED_PLAYLIST_USED"),delta("WARMED_INIT_USED")).sum()
            val discarded=listOfNotNull(delta("WARMED_PLAYLIST_DISCARDED"),delta("WARMED_INIT_DISCARDED")).sum()
            val receipt=trace?.optJSONObject("warmedMetadataConsumption")
            row.put("pickerWarmRequested",input.warm).put("pickerDwellMs",input.dwellMs)
                .put("pickerExplicitInvalidation",input.invalidate).put("actualOutputRoute",after?.optString("route") ?: JSONObject.NULL)
                .put("pickerWarmProof",warmUseProof(input,fresh,receipt,used,discarded))
                .put("exactWarmReceipt",receipt?:JSONObject.NULL)
                .put("fragmentProof",fragmentProof(input,fresh,receipt,trace?.optJSONObject("verifiedPickerOutput")))
                .put("verifiedPickerOutput",trace?.optJSONObject("verifiedPickerOutput")?:JSONObject.NULL)
                .put("pickerDelivery",if(fresh) trace?.optJSONObject("pickerDelivery")?:JSONObject.NULL else JSONObject.NULL)
                .put("warmedPlaylistUses",delta("WARMED_PLAYLIST_USED") ?: JSONObject.NULL)
                .put("warmedInitUses",delta("WARMED_INIT_USED") ?: JSONObject.NULL)
                .put("newSelectionTrace",fresh).put("watchToMovingRequestedAtlasMs",
                    if(fresh)trace?.opt("firstMovingRequestedAtlasEglMs") ?: JSONObject.NULL else JSONObject.NULL)
                .put("longestObservedEglGapMs",if(fresh)trace?.opt("longestObservedEglGapWithinInteractionMs") ?: JSONObject.NULL else JSONObject.NULL)
        }
        for((i,input) in sequence.withIndex()){
            seek(anchor,"PICKER_MATCH_ANCHOR_$i")
            selection(channels.take(2),"PICKER_ADD_$i",input)
            if(channels.size>=3){
                selection(listOf(channels.first(),channels[2]),"PICKER_REPLACE_$i",input)
            }
            selection(channels.take(1),"PICKER_REMOVE_$i",Input(0,false))
        }
    }
}
