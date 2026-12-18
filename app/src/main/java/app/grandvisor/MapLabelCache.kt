package app.grandvisor

/** Scoped to one map style. Each resident marker variant owns one
 * reference. Only the last eviction drops the shared label raster. */
internal class MapLabelCache<T:Any>(private val sizeOf:(T)->Long) {
    private data class Key(val number:String,val dimmed:Boolean)
    private class Label<T>(val value:T,val bytes:Long,var references:Int=1)
    private val labels=HashMap<Key,Label<T>>()
    var bytes=0L
        private set

    fun acquire(number:String,state:LapState,create:()->T):T {
        val key=Key(number,mapLabelDimmed(state))
        val shared=labels[key]
        if (shared!=null) {
            shared.references++
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.MAP_LABEL_REUSED)
            return shared.value
        }
        val value=create()
        val size=sizeOf(value)
        require(size>0)
        labels[key]=Label(value,size)
        bytes+=size
        PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.MAP_LABEL_CREATED_BYTES,size)
        return value
    }

    fun release(number:String,state:LapState,value:T) {
        val key=Key(number,mapLabelDimmed(state))
        val entry=checkNotNull(labels[key])
        check(entry.value===value)
        if (--entry.references==0) {
            labels.remove(key)
            bytes-=entry.bytes
            PlanA2ActivationEvidence.record(PlanA2ActivationEvidence.Metric.MAP_LABEL_EVICT_BYTES,entry.bytes)
        }
    }
}
