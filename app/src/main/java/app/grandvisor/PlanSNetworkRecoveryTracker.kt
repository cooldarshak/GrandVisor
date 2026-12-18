package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** S-18/S-24: observed default-network changes, including same transport
 * replacements. No radio changes or traffic shaping are performed by this app.
 * Advancing playhead is not proof new-route bytes or physical presentation. */
internal class PlanSNetworkRecoveryTracker {
    data class Playback(
        val workload:String, val owner:Any?, val seekDispatch:Long,
        val playing:Boolean, val buffering:Boolean, val positionMs:Long,
    )
    private data class Episode(
        val startedMs:Long, val workload:String, val owner:Any?, val seekDispatch:Long,
        val changes:JSONArray = JSONArray(),
        var validatedAt:Long? = null, var bufferingObserved:Boolean = false,
        var priorPosition:Long? = null, var advancingSamples:Int = 0,
        var omittedChanges:Int = 0,
    )
    private var network:PlanSProgressiveNetwork?=null
    private var priorPlayback:Playback?=null
    private var active:Episode?=null
    private val episodes=JSONArray()
    private var omitted=0

    fun observe(at:Long, observed:PlanSProgressiveNetwork, playback:Playback) {
        val previous=network
        val prior=priorPlayback
        network=observed
        priorPlayback=playback
        if(previous!=null && previous!=observed){
            val previousPlayback=prior ?: playback
            val episode=active ?: Episode(at,previousPlayback.workload,previousPlayback.owner,previousPlayback.seekDispatch).also{active=it}
            if(episode.changes.length()<16)episode.changes.put(JSONObject()
                .put("elapsedMs",at).put("from",previous.json()).put("to",observed.json())
                .put("exactDefaultRouteObservationChanged",true))
            else episode.omittedChanges++
            // Require new advancement samples after each observed route/validation change.
            episode.priorPosition=null;episode.advancingSamples=0
            episode.validatedAt=null
        }
        val e=active?:return
        if(playback.workload!=e.workload||playback.owner!==e.owner||playback.seekDispatch!=e.seekDispatch||!playback.playing){
            finish(at,"WORKLOAD_OWNER_OR_PLAY_STATE_CHANGED")
            return
        }
        if(playback.buffering)e.bufferingObserved=true
        if(observed.validated && e.validatedAt==null)e.validatedAt=at
        val previousPosition=e.priorPosition
        val advancing=observed.validated&&!playback.buffering&&playback.positionMs>=0&&previousPosition!=null&&playback.positionMs>previousPosition
        e.advancingSamples=if(advancing)e.advancingSamples+1 else 0
        e.priorPosition=playback.positionMs.takeIf{it>=0&&!playback.buffering&&observed.validated}
        if(e.advancingSamples>=2)
            finish(at,if(e.bufferingObserved)"BUFFERING_THEN_ADVANCING_OBSERVED" else "CONTINUED_ADVANCING_OBSERVED")
    }

    private fun finish(at:Long, status:String){
        val e=active?:return
        active=null
        if(episodes.length()>=16){omitted++;return}
        episodes.put(JSONObject().put("firstChangeObservedElapsedMs",e.startedMs)
            .put("finalValidationObservedElapsedMs",e.validatedAt ?: JSONObject.NULL)
            .put("endObservedElapsedMs",at).put("observedDurationMs",(at-e.startedMs).coerceAtLeast(0L))
            .put("bufferingObserved",e.bufferingObserved).put("changes",e.changes)
            .put("omittedChanges",e.omittedChanges).put("status",status)
            .put("scope","SAMPLED_PLAYHEAD_NOT_NETWORK_BYTES_OR_PHYSICAL_PRESENTATION"))
    }

    fun snapshot(at:Long):JSONObject {
        finish(at,"NOT_REESTABLISHED_WITHIN_OBSERVATION")
        return JSONObject().put("episodes",episodes).put("omittedEpisodes",omitted)
            .put("scope","USER_CONTROLLED_ACTUAL_DEFAULT_NETWORK_OBSERVATION_NOT_INJECTED_FAULT")
    }
}
