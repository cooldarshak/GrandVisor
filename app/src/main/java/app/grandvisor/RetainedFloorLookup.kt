package app.grandvisor

import app.grandvisor.tiled.NativeHotPath

/** Shared compact-history binding for map and tower consumers. Holds only the
 * exact immutable owner graph; mixed/JVM histories retain the established
 * batch route. Binding is lazy so position-only Cast predictions never incur
 * metadata registration. Each owner retires before a new roster is installed. */
internal class RetainedFloorLookup(private val times:Array<LongArray?>,
    private val counts:IntArray,private val handles:LongArray,private val owners:Any):AutoCloseable {
    private var attempted=false
    private var bound:NativeHotPath.FloorSampler?=null
    private var closed=false
    private var reported=false
    fun sample(now:Long,indices:IntArray,validity:LongArray):Boolean {
        if(closed)return false
        if(!attempted){
            attempted=true
            if(counts.isNotEmpty()&&counts.indices.all{(counts[it]==0&&handles[it]==0L)||(counts[it]>0&&handles[it]>0L)})
                bound=NativeHotPath.bindFloorSampler(handles,counts,owners)
        }
        try {
            val native=bound
            if(native!=null){
                val start=PlanA2ActivationEvidence.boundaryStart()
                val accepted=native.sample(now,indices,validity)
                PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.TIMING_BOUND_FLOOR_JNI,
                    start,accepted,0,indices.size*4L+validity.size*8L)
                if(accepted){
                    if(!reported){reported=true;android.util.Log.i("GrandVisorA3HUD","TIMING_FLOOR owner=RUST_BOUND histories=${counts.size} kotlin_hint_words=0")}
                    return true
                }
                native.close();bound=null
            }
            return NativeHotPath.floorIndicesWithCompactWindow(times,counts,handles,now,indices,validity)
        }finally{java.lang.ref.Reference.reachabilityFence(owners)}
    }
    override fun close(){closed=true;bound?.close();bound=null}
}
