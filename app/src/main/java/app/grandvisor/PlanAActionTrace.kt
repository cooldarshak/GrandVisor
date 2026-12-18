package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject

/** Bounded, opt-in action-stage receipts. Values are opaque local identities and
 * monotonic times only; this object never accepts URLs or media payloads. */
internal class PlanAActionTrace(
    private val action:Long, private var owner:Long, private var atlas:Long,
    private var epoch:Long, private val startedNs:Long, private val now:()->Long=System::nanoTime,
) {
    enum class Stage { OFFER_WAIT, OFFER_FETCH, LOCAL_LOOKUP, MANIFEST, BODY, INSPECTION, PROGRAMME, CLOCK, LEASE, INSTALL, CODEC, EGL_MOTION_CONFIRMATION }
    enum class End { COMPLETE, MISSED, CANCELLED, FAILED }
    private data class Key(val stage:Stage,val lane:Int)
    private data class Span(val key:Key,val begin:Long,val end:Long,val result:End)
    private val open=linkedMapOf<Key,Long>()
    private val spans=mutableListOf<Span>()
    private var last=startedNs
    private var terminal:End?=null
    private var omitted=0
    @Synchronized fun bind(ownerId:Long,atlasGeneration:Long,codecEpoch:Long):Boolean {
        if(terminal!=null || ownerId<0 || atlasGeneration<0 || codecEpoch<0) return false
        if(owner>=0 || atlas>=0 || epoch>=0) return owner==ownerId && atlas==atlasGeneration && epoch==codecEpoch
        owner=ownerId;atlas=atlasGeneration;epoch=codecEpoch;return true
    }
    @Synchronized fun begin(stage:Stage,lane:Int=0):Boolean {
        val key=Key(stage,lane)
        if(lane !in 0..7 || terminal!=null || key in open || open.size+spans.size>=CAPACITY) { omitted++;return false }
        val stamp=now()
        if(stamp<last){omitted++;return false}
        last=stamp;open[key]=stamp;return true
    }
    @Synchronized fun end(stage:Stage,result:End,lane:Int=0):Boolean {
        val key=Key(stage,lane)
        val begin=open[key] ?: return false
        val stamp=now()
        if(terminal!=null || stamp<last) { omitted++;return false }
        open.remove(key);last=stamp;spans+=Span(key,begin,stamp,result);return true
    }
    @Synchronized fun finish(result:End) {
        if(terminal!=null)return
        val stamp=now().coerceAtLeast(last)
        for((key,begin) in open)spans+=Span(key,begin,stamp,if(result==End.COMPLETE) End.MISSED else result)
        open.clear();last=stamp;terminal=result
    }
    @Synchronized fun receipt():JSONObject {
        val rows=JSONArray()
        for(span in spans)rows.put(JSONObject().put("stage",span.key.stage.name).put("lane",span.key.lane).put("beginNs",span.begin-startedNs)
            .put("endNs",span.end-startedNs).put("result",span.result.name))
        return JSONObject().put("action",action).put("owner",owner.takeIf{it>=0} ?: JSONObject.NULL)
            .put("atlas",atlas.takeIf{it>=0} ?: JSONObject.NULL).put("epoch",epoch.takeIf{it>=0} ?: JSONObject.NULL)
            .put("startMonotonicNs",startedNs).put("terminal",terminal?.name ?: "IN_PROGRESS")
            .put("openStages",JSONArray(open.keys.map{"${it.stage.name}:${it.lane}"}))
            .put("unobservedStages",JSONArray(Stage.entries.filter { stage -> spans.none { it.key.stage==stage } && open.keys.none { it.stage==stage } }.map{it.name}))
            .put("omitted",omitted).put("spans",rows)
    }
    companion object { private const val CAPACITY=32 }
}
