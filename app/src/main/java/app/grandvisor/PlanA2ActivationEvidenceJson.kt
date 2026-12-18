package app.grandvisor

import org.json.JSONObject
import org.json.JSONArray

private fun PlanA2ActivationEvidence.BoundaryRow.json(durationNs:Long):JSONObject {
    val seconds=durationNs.takeIf{it>0}?.div(1_000_000_000.0)
    return JSONObject().put("threadId",threadId).put("threadName",threadName)
        .put("linuxTid",linuxTid?:JSONObject.NULL).put("operation",op.name)
        .put("calls",calls).put("accepted",accepted).put("declaredInputBytes",inputBytes)
        .put("acceptedOutputBytes",outputBytes).put("wallNs",wallNs)
        .put("callsPerSecond",seconds?.let{calls/it}?:JSONObject.NULL)
        .put("declaredInputBytesPerSecond",seconds?.let{inputBytes/it}?:JSONObject.NULL)
        .put("acceptedOutputBytesPerSecond",seconds?.let{outputBytes/it}?:JSONObject.NULL)
        .put("meanCallWallNs",if(calls>0)wallNs.toDouble()/calls else JSONObject.NULL)
}
internal fun PlanA2ActivationEvidence.snapshot(session:PlanA2ActivationEvidence.Session):JSONObject {
    val boundary=session.boundarySnapshot()
    val sampled=System.nanoTime()
    return JSONObject().put("scope","PROCESS_EVENTS_NOT_OWNER_OR_SCANOUT_PROOF")
        .put("startMonoNs",session.startMonoNs).put("sampleMonoNs",sampled)
        .put("counts",JSONObject().also { json ->
            PlanA2ActivationEvidence.Event.entries.forEach { json.put(it.name,session.counts.get(it.ordinal)) }
        })
        .put("boundaryMetricsScope","ATTEMPTED_HUD_WRAPPER_CALLS_AND_PAYLOAD_BYTES_NOT_ACTUAL_JNI_OR_TOTAL_MEMORY")
        .put("boundaryMetrics",JSONObject().also { json ->
            PlanA2ActivationEvidence.Metric.entries.forEach { json.put(it.name,session.metrics.get(it.ordinal)) }
        })
        .put("boundaryClockScope","THREAD_BOUNDARY_ATTEMPTS_DECLARED_PAYLOAD_AND_WALL_NS_NOT_TOTAL_COPIES_OR_LOCK_ATTRIBUTION")
        .put("boundaryDroppedThreadCalls",boundary.dropped)
        .put("boundaryBusyThreads",boundary.busyThreads.size)
        .put("boundaryThreads",JSONArray().also{out->boundary.rows.forEach{out.put(it.json(sampled-session.startMonoNs))}})
}

internal fun PlanA2ActivationEvidence.WindowResult.json():JSONObject=JSONObject()
    .put("scope","ATOMIC_COUNTER_ENDPOINTS_WITHIN_PLAYBACK_WINDOW_NOT_SCANOUT")
    .put("startMonoNs",startMonoNs).put("endMonoNs",endMonoNs)
    .put("counts",JSONObject().also{out->
        PlanA2ActivationEvidence.Event.entries.forEach{out.put(it.name,counts[it.ordinal])}
    })
    .put("metrics",JSONObject().also { out ->
        PlanA2ActivationEvidence.Metric.entries.forEach { out.put(it.name,metrics[it.ordinal]) }
    })
    .put("uploadAccounting","RGBA_BYTES_BY_BACKEND_AND_TOWER_REGION_OVERLAP")
    .put("boundaryRatesScope","STABLE_ENDPOINT_DELTAS_OF_COMPLETED_CALLS_NOT_WHOLE_CALL_INTERVALS_OR_LOCK_WAIT_ATTRIBUTION")
    .put("boundaryBusyThreads",busyBoundaryThreads).put("boundaryDroppedThreadCalls",droppedBoundaryCalls)
    .put("boundaryThreads",JSONArray().also{out->boundaryRows.forEach{out.put(it.json(endMonoNs-startMonoNs))}})
