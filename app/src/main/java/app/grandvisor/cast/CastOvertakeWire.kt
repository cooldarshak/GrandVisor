package app.grandvisor.cast

import app.grandvisor.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Optional v1 extension to an already negotiated timing frame. No media,
 * URLs, credentials, timing histories or sender wall-clock values cross it. */
internal object CastOvertakeWire {
    data class Payload(val size:Int,val opacity:Int,val sound:Boolean,val events:List<OvertakeEvent>,val durationMs:Int=OvertakeDuration.DEFAULT)
    fun encode(p:Payload):JSONObject=JSONObject().put("version",1).put("size",p.size)
        .put("opacity",p.opacity).put("sound",p.sound).put("durationMs",OvertakeDuration.normalize(p.durationMs)).put("events",JSONArray().apply{
            p.events.take(16).forEach{e->put(JSONArray(listOf(e.kind.ordinal,e.driver,e.opponent,e.utc,
                e.gap?:JSONObject.NULL,e.fromRank?:JSONObject.NULL,e.toRank?:JSONObject.NULL,e.condition.ordinal)))}
        })
    fun decode(j:JSONObject?):Payload?=runCatching{
        if(j==null)return null
        require(j.getInt("version")==1)
        val size=j.getInt("size").also{require(it in 60..150)}
        val opacity=j.getInt("opacity").also{require(it in 30..100)}
        val a=j.getJSONArray("events");require(a.length()<=16)
        val events=(0 until a.length()).map{i->
            val r=a.getJSONArray(i);require(r.length()==8)
            val kind=OvertakeKind.entries[r.getInt(0)]
            val driver=r.getString(1);val opponent=r.getString(2)
            require(driver.matches(Regex("[0-9]{1,3}"))&&opponent.matches(Regex("[0-9]{1,3}"))&&driver!=opponent)
            val position=r.getLong(3).also{require(it in 0..604800000L)}
            val gap=if(r.isNull(4))null else r.getInt(4).also{require(it in 0..5000)}
            val from=if(r.isNull(5))null else r.getInt(5).also{require(it in 1..24)}
            val to=if(r.isNull(6))null else r.getInt(6).also{require(it in 1..24)}
            require(if(kind==OvertakeKind.PREDICTION)gap!=null else from!=null&&to!=null&&to<from)
            OvertakeEvent(kind,driver,opponent,position,gap,from,to,OvertakeCondition.entries[r.getInt(7)])
        }
        val rawDuration=if(j.has("durationMs"))j.get("durationMs") else OvertakeDuration.DEFAULT
        val duration=(rawDuration as? Number)?.toDouble()?.takeIf{it.isFinite()&&it%1.0==0.0&&it in OvertakeDuration.MIN.toDouble()..OvertakeDuration.MAX.toDouble()}?.toInt()?.takeIf(OvertakeDuration::valid)?:OvertakeDuration.DEFAULT
        Payload(size,opacity,j.getBoolean("sound"),events,duration)
    }.getOrNull()
}

/** Per playback/seek owner. Sample only while a capable receiver has enabled
 * notifications. Keep short repeated history to tolerate dropped LAN packets. */
internal class CastOvertakePublication {
    private var key:Any?=null
    private var options:OvertakeOptions?=null
    private var engine:OvertakeEngine?=null
    private var sampler:OvertakeFrameSampler?=null
    private val recent=ArrayList<OvertakeEvent>()
    fun clear(){key=null;options=null;engine=null;sampler=null;recent.clear()}
    suspend fun sample(owner:Any,options:OvertakeOptions,timing:SessionTiming,utc:Long,
        position:Long,native:Boolean,ready:Boolean):CastOvertakeWire.Payload?{
        if(!options.enabled||!ready||utc<=0){clear();return null}
        val detectorOptions=options.copy(durationMs=OvertakeDuration.DEFAULT)
        if(key!=owner||this.options!=detectorOptions){
            clear();key=owner;this.options=detectorOptions;engine=OvertakeEngine(detectorOptions);sampler=OvertakeFrameSampler()
        }
        val localEngine=requireNotNull(engine);val localSampler=requireNotNull(sampler)
        val batchResult=withContext(Dispatchers.Default){
            val batch=localSampler.through(timing,utc,native,localEngine)
            if(batch==null||!localEngine.allowed(batch.frame.condition)){localEngine.reset();localSampler.reset();null}
            else batch
        }
        // Default-dispatcher completion is not authority to touch a
        // replacement receiver/session owner's notification history.
        if(engine!==localEngine||sampler!==localSampler||key!=owner||this.options!=detectorOptions)return null
        if(batchResult==null){recent.clear();return null}
        recent.removeAll{position-it.utc !in 0..2000L||
            (it.kind==OvertakeKind.PREDICTION&&!overtakeStillBattling(it,batchResult.frame,options.thresholdMs))}
        batchResult.events.filter{it.kind==OvertakeKind.CONFIRMED||overtakeStillBattling(it,batchResult.frame,options.thresholdMs)}.forEach{event->
            if(event.kind==OvertakeKind.CONFIRMED)recent.removeAll{
                it.kind==OvertakeKind.PREDICTION&&it.driver==event.driver&&it.opponent==event.opponent}
            recent+=event.copy(utc=position+(event.utc-utc))
        }
        recent.sortWith(compareByDescending<OvertakeEvent>{it.kind==OvertakeKind.CONFIRMED}.thenByDescending{it.utc})
        while(recent.size>16)recent.removeAt(recent.lastIndex)
        return CastOvertakeWire.Payload(options.size,options.opacity,options.sound,recent.toList(),options.durationMs)
    }
}
