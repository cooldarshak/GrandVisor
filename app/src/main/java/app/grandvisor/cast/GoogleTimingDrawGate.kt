package app.grandvisor.cast

import org.json.JSONObject

/** Bounded actual sent-frame inventory. A draw ACK may arrive before the SDK
 * result callback, but never before the final packet of that frame is offered.
 * A failed/retired batch cannot authorize a later load or seek. Main owner only. */
internal class GoogleTimingDrawGate(private val limit:Int=16){
    init{require(limit in 1..64)}
    private data class Issued(val id:String,val epoch:Long,val sequence:Long,val serial:Long,
        val map:Boolean,val tower:Boolean,val geometry:String,val table:Long)
    private val issued=ArrayDeque<Issued>()
    private var lastAccepted=0L
    private var wake = kotlinx.coroutines.CompletableDeferred<Unit>()
    private var sending: Long? = null
    private var early: Long? = null
    val lastDrawDelivered get() = confirmed && early == null
    var confirmed = false
        private set

    suspend fun awaitDrawOrReset() = wake.await()
    fun clear() {
        val previous = wake
        wake = kotlinx.coroutines.CompletableDeferred()
        issued.clear()
        lastAccepted = 0L
        sending = null
        early = null
        confirmed = false
        previous.complete(Unit)
    }

    // The sender awaits each final packet before offering the next batch.
    fun sent(serial: Long): Boolean {
        if (sending != serial) return false
        sending = null
        val received = early == serial
        early = null
        if (received) confirm()
        return received
    }

    private fun confirm() {
        confirmed = true
        wake.complete(Unit)
    }
    fun issue(id:String,epoch:Long,sequence:Long,serial:Long,map:Boolean,tower:Boolean,geometry:String,table:Long){
        sending?.let { retire(it) }
        sending = serial
        early = null
        require(id.isNotBlank()&&epoch>=0&&sequence>0&&table>=0)
        if(issued.size==limit)issued.removeFirst()
        issued.addLast(Issued(id,epoch,sequence,serial,map,tower,geometry,table))
    }
    fun retire(serial: Long) {
        issued.removeAll { it.serial == serial }
        if (sending == serial) sending = null
        if (early == serial) early = null
    }
    fun accept(packet:JSONObject,id:String,epoch:Long,map:Boolean,tower:Boolean):Boolean{
        val seq=integer(packet,"sequence")?:return false
        if(id.isBlank()||packet.optString("playbackId")!=id||integer(packet,"epoch")!=epoch||
            integer(packet,"version")!=1L||seq<=lastAccepted||
            (integer(packet,"rows")?:-1L) !in 0L..24L||
            (integer(packet,"cars")?:-1L) !in 0L..24L)return false
        val sent=issued.firstOrNull{it.id==id&&it.epoch==epoch&&it.sequence==seq}?:return false
        if(sent.map!=map||sent.tower!=tower||packet.opt("geometry")!=sent.geometry||integer(packet,"tableId")!=sent.table)return false
        if(map&&packet.opt("mapDrawn")!=true||tower&&packet.opt("towerDrawn")!=true)return false
        lastAccepted=seq
        issued.removeAll{it.sequence<=seq}
        if (sent.serial == sending) early = sent.serial else confirm()
        return true
    }
    companion object{
        fun integer(packet:JSONObject,key:String):Long?{
            val value=(packet.opt(key) as? Number)?.toDouble()?:return null
            return value.takeIf{it.isFinite()&&it>=0&&it<=9_007_199_254_740_991.0&&it==kotlin.math.floor(it)}?.toLong()
        }
    }
}
