package app.grandvisor

import app.grandvisor.tiled.NativeHotPath
import org.json.JSONArray
import org.json.JSONObject

/** Native counters cover only explicitly instrumented boundary operations,
 * and exact successful JNI array-region transfers, not OS/GPU copies. */
internal object NativeA3BoundaryReceipt {
    private val operations=listOf("MAP_FUSED","BOUND_FLOOR","TOWER_ORDER","CAST_PREDICTION",
        "HUD_FULL","HUD_POSE","HUD_UPLOAD","HUD_PRESENCE")
    class Window internal constructor(internal val token:Long,internal val startNs:Long)
    fun begin():Window?{
        val start=System.nanoTime()
        val token=NativeHotPath.beginA3BoundaryProbe()
        return token.takeIf{it>0}?.let{Window(it,start)}
    }
    fun finish(window:Window):JSONObject {
        val raw=NativeHotPath.finishA3BoundaryProbe(window.token)
        return fields(window.token,window.startNs,System.nanoTime(),raw)
    }
    internal fun fields(token:Long,start:Long,end:Long,raw:LongArray?):JSONObject {
        val out=JSONObject().put("scope","NATIVE_COMPLETED_CALLS_ENDPOINT_BRACKET_INSTRUMENTED_OPS_ONLY")
            .put("startMonoNs",start).put("endMonoNs",end)
            .put("allocationScope","OBSERVED_NATIVE_TEMP_VECTOR_BOX_CAPACITY_NOT_TOTAL_ALLOCATOR")
            .put("lockScope","INSTRUMENTED_MUTEX_TRY_LOCK_WOULD_BLOCK_AND_ACQUISITION_ELAPSED")
            .put("copyScope","SUCCESSFUL_JNI_ARRAY_REGION_TRANSFERS_AND_ACCEPTED_DIRECT_EXTENTS_NOT_GPU_COPY")
        if(token<=0||end<=start||raw==null||raw.size!=82||raw[0]!=token||raw.any{it<0L})
            return out.put("status","UNAVAILABLE")
        val rows=JSONArray()
        for((i,op) in operations.withIndex()){
            val at=2+i*10
            val calls=raw[at];val accepted=raw[at+1]
            if(accepted>calls||raw[at+9]>raw[at+6]||calls==0L&&(1..9).any{raw[at+it]!=0L})
                return out.put("status","UNAVAILABLE")
            rows.put(JSONObject().put("operation",op).put("calls",calls).put("accepted",accepted)
                .put("jniCopiedInputBytes",raw[at+2]).put("jniCopiedOutputBytes",raw[at+3])
                .put("directInputExtentBytes",raw[at+4]).put("directOutputExtentBytes",raw[at+5])
                .put("instrumentedLockAcquisitions",raw[at+6]).put("observedContendedAcquisitions",raw[at+9]).put("lockAcquisitionElapsedNs",raw[at+7])
                .put("observedNativeAllocationCapacityBytes",raw[at+8])
                .put("callsPerSecond",calls*1_000_000_000.0/(end-start))
                .put("jniCopiedBytesPerSecond",(raw[at+2].toDouble()+raw[at+3])*1_000_000_000.0/(end-start)))
        }
        return out.put("status",if(raw[1]==0L)"COMPLETE_INSTRUMENTED_SUBWINDOW" else "PARTIAL_DROPPED_CALLS")
            .put("droppedCallReceipts",raw[1]).put("operations",rows)
    }
}
