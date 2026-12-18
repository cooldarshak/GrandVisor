#!/usr/bin/env python3
"""Reconstruct observed runtime work, flag gaps, and keep dispatch counts separate from qualification."""
from collections import Counter
import argparse
import json
import re

from plan_a31_evidence import read
from plan_a31_routes import route_audit


def counts(block, field):
    return Counter({k: v for k, v in (block[field] if isinstance(block.get(field),dict) else {}).items() if type(v) is int and v > 0})


def boundary_audit(scope, block, stats, totals, flags):
    """Test conserved counters, without guessing per-frame exclusivity from totals."""
    end = "sampleMonoNs" if scope=="arm" else "endMonoNs"
    if not block.get("scope"):
        return dict(coverage="LEGACY_NO_SCOPE")
    started, finished = block.get("startMonoNs"),block.get(end)
    timed = type(started) is int and type(finished) is int and finished>started
    if not timed:
        flags.append(scope+"_INVALID_BOUNDARY_CLOCK")
    rates=[]
    threads={}
    operations=set()
    for event in block.get("boundaryThreads",[]):
        ident, linux, op = event.get("threadId"),event.get("linuxTid"),event.get("operation")
        if type(ident) is not int or ident<=0 or type(linux) is not int or linux<=0 or not isinstance(op,str):
            flags.append(scope+"_UNIDENTIFIED_THREAD")
            continue
        if threads.setdefault(ident,linux)!=linux or (ident,op) in operations:
            flags.append(scope+"_DUPLICATE_OR_REASSIGNED_THREAD")
            continue
        operations.add((ident,op))
        if timed and type(event.get("calls")) is int and event["calls"]>0:
            rates.append(dict(javaId=ident,linuxTid=linux,operation=op,
                              callsPerSecond=event["calls"]*1e9/(finished-started),
                              wallNs=event.get("wallNs")))
    raw=block.get("boundaryMetrics" if scope=="arm" else "metrics") or {}
    if not isinstance(raw,dict): raw={}
    full = totals.get("HUD_GL_FULL_JNI", {})
    pose = totals.get("HUD_GL_POSE_JNI", {})
    upload = totals.get("HUD_GL_UPLOAD_JNI", {})
    if "HUD_DRAW_JNI_CALLS" in raw and stats["HUD_DRAW_JNI_CALLS"] != full.get("calls",0) + pose.get("calls",0):
        flags.append(scope+"_HUD_DRAW_ATTEMPTS_UNRECONCILED")
    if "HUD_DESCRIPTOR_PACKS" in raw and stats["HUD_DESCRIPTOR_PACKS"] != full.get("calls",0):
        flags.append(scope+"_DESCRIPTOR_PACK_WITHOUT_FULL_DRAW")
    if "HUD_TEXTURE_CONVERSIONS" in raw:
        # A conversion follows a rejected direct call, then makes one more JNI call.
        direct = stats["HUD_DIRECT_TEXTURE_ACCEPTED"]
        converted = stats["HUD_TEXTURE_CONVERSIONS"]
        if (direct + 2*converted != upload.get("calls",0)
                or not direct <= upload.get("accepted",0) <= direct + converted
                or (converted > 0) != (stats["HUD_UPLOAD_PIXEL_COPY_BYTES"] > 0)
                or stats["HUD_UPLOAD_PIXEL_COPY_BYTES"] != upload.get("declaredInputBytes",0)):
            flags.append(scope+"_HUD_UPLOAD_PATH_UNRECONCILED")
    for key,op in (("HUD_PRESENCE_JNI_CALLS","HUD_GL_PRESENCE_JNI"),
                   ("HUD_UPLOAD_JNI_CALLS","HUD_GL_UPLOAD_JNI")):
        if key in raw and stats[key]!=totals.get(op,{}).get("calls",0):
            flags.append(scope+"_"+op+"_ATTEMPTS_UNRECONCILED")
    placements=stats["HUD_KOTLIN_PLACEMENT_RECORDS"]
    if "TOWER_RANK_PACK" in raw:
        retained=totals.get("TOWER_ORDER_JNI",{})
        batch=totals.get("TOWER_BATCH_ORDER_JNI",{})
        attempts=retained.get("calls",0)+batch.get("calls",0)
        rejected=retained.get("calls",0)-retained.get("accepted",0)
        reused=stats["TOWER_RANK_PACKET_REUSE"]
        if attempts!=stats["TOWER_RANK_PACK"]+reused:
            flags.append(scope+"_TOWER_RANK_PACK_MISMATCH")
        if reused>min(rejected,batch.get("calls",0)):
            flags.append(scope+"_UNEXPLAINED_RANK_RETRY")
    for key,op in (("MAP_POSE_FUSED_FRAME","MAP_FUSED_JNI"),("MAP_POSE_PACKET_FRAME","MAP_LEGACY_JNI")):
        if key in raw and stats[key]>totals.get(op,{}).get("accepted",0):
            flags.append(scope+"_"+key+"_WITHOUT_ACCEPTANCE")
    input_bytes = full.get("declaredInputBytes",0)
    pose_bytes = pose.get("declaredInputBytes",0)
    # A leased pose declares two floats per sprite. The descriptor path
    # supplies 52 bytes. Both contribute to packet bytes, only one packs Kotlin records.
    if "HUD_KOTLIN_PLACEMENT_RECORDS" in raw and not (
            placements*52 == input_bytes and pose_bytes % 8 == 0 and
            stats["HUD_PLACEMENT_PACKET_BYTES"] == input_bytes + pose_bytes):
        flags.append(scope+"_INCONSISTENT_KOTLIN_PLACEMENTS")
    if "HUD_LEASED_POSITION_FRAMES" in raw and stats["HUD_LEASED_POSITION_FRAMES"]!=(
            totals.get("HUD_GL_POSE_JNI",{}).get("accepted",0)):
        flags.append(scope+"_INCONSISTENT_POSE_ACCEPTANCE")
    if stats["HUD_UPLOAD_PIXEL_COPY_BYTES"]>totals.get("HUD_GL_UPLOAD_JNI",{}).get("declaredInputBytes",0):
        flags.append(scope+"_UNACCOUNTED_UPLOAD_COPY")
    # In-flight JNI calls can span window endpoints. A mismatch requires
    # investigation, never automatic attribution to a duplicate invocation.
    return dict(coverage="ENDPOINT_COUNTS",threadCalls=rates,
                fullPacketRecords=placements if "HUD_KOTLIN_PLACEMENT_RECORDS" in raw else None,
                fullPacketBytes=input_bytes, leasedPositionBytes=pose_bytes,
                leasedFrames=raw.get("HUD_LEASED_POSITION_FRAMES"),
                descriptorPacks=raw.get("HUD_DESCRIPTOR_PACKS"),
                directTextures=raw.get("HUD_DIRECT_TEXTURE_ACCEPTED"),
                pixelConversions=raw.get("HUD_TEXTURE_CONVERSIONS"),
                referenceAdmissions=raw.get("ORIGIN_RECOVERY_REFERENCE_DECISION"),
                tower=tower_costs(raw),
                kotlinPixelCopyBytes=raw.get("HUD_UPLOAD_PIXEL_COPY_BYTES"))


def tower_costs(raw):
    """Window deltas may be negative if a lease was held at the start.
    Text drawing is nested in raster painting on the sprite route."""
    keys = ("TOWER_TEXT_DRAW_CALLS", "TOWER_TEXT_MEASURE_NS", "TOWER_TEXT_DRAW_NS",
            "TOWER_RASTER_PAINT_NS", "TOWER_RASTER_CREATED_BYTES", "TOWER_RASTER_RECYCLED_BYTES",
            "TOWER_RASTER_PIN_BYTES", "TOWER_RASTER_UNPIN_BYTES",
            "TOWER_BASELINE_MEASURE", "TOWER_BASELINE_HIT")
    if not all(type(raw.get(k)) is int and raw[k] >= 0 for k in keys):
        return dict(status="UNAVAILABLE")
    return dict(status="WINDOW_ACTIVITY_ONLY", timeScope="NESTED_WALL_TIMES_DO_NOT_SUM",
                drawTextCalls=raw["TOWER_TEXT_DRAW_CALLS"], measureMs=raw["TOWER_TEXT_MEASURE_NS"]/1e6,
                drawTextMs=raw["TOWER_TEXT_DRAW_NS"]/1e6, rasterPaintMs=raw["TOWER_RASTER_PAINT_NS"]/1e6,
                baselineQueries=raw["TOWER_BASELINE_MEASURE"], baselineReuses=raw["TOWER_BASELINE_HIT"],
                visualKeysBuilt=raw.get("TOWER_VISUAL_KEYS_BUILT"),
                visualKeysReused=raw.get("TOWER_VISUAL_KEYS_REUSED"),
                speedIntervalsReused=raw.get("TOWER_SPEED_INTERVAL_REUSE"),
                residentByteChange=raw["TOWER_RASTER_CREATED_BYTES"] - raw["TOWER_RASTER_RECYCLED_BYTES"],
                pinnedByteChange=raw["TOWER_RASTER_PIN_BYTES"] - raw["TOWER_RASTER_UNPIN_BYTES"])


def control_work(scope, block, totals, flags):
    """Reconcile decisions, keeping observational shadows and fallback separate."""
    raw = block.get("counts") or {}
    metrics = block.get("boundaryMetrics" if scope=="arm" else "metrics") or {}
    if not isinstance(raw,dict): raw={}
    if not isinstance(metrics,dict): metrics={}
    accepted = raw.get("CONTROL_CANDIDATE_MATCH")
    shadow = raw.get("CONTROL_SHADOW_MATCH")
    kotlin = metrics.get("CONTROL_REFERENCE_DECISION")
    fallback = raw.get("SELECTION_FALLBACK")
    boundary = totals.get("CONTROL_JNI",{})
    calls,valid = boundary.get("calls",0),boundary.get("accepted",0)
    # A delayed effect or restore permission can be issued and consumed
    # in different windows. Never require balanced totals in one window or
    # count permissions as additional control decisions.
    permissions = {}
    for key in ("EFFECT_RESERVE_JNI","EFFECT_CLAIM_JNI","RESTORE_CLAIM_JNI"):
        if key not in totals:
            continue
        work = totals[key]
        permissions[key] = dict(calls=work["calls"], validReplies=work["accepted"])
        if (work["declaredInputBytes"] != 44*work["calls"] or
                work["acceptedOutputBytes"] != 4*work["accepted"]):
            flags.append(scope+"_"+key+"_UNRECONCILED")
    state = "NO_CONTROLS"
    if not all(type(v) is int and v>=0 for v in (accepted,shadow,kotlin,fallback)):
        state = "MISSING_COUNTERS"
    elif (not block.get("scope") or block.get("boundaryBusyThreads")!=0 or
          block.get("boundaryDroppedThreadCalls")!=0):
        state = "INCOMPLETE_BOUNDARY"
    elif accepted+shadow>valid or shadow>kotlin or valid>calls:
        state = "UNRECONCILED"
    elif accepted:
        if kotlin or shadow or fallback or calls!=accepted:
            state = "MIXED_REQUIRES_OPERATION_TRACE"
        elif boundary.get("declaredInputBytes")!=44*calls or boundary.get("acceptedOutputBytes")!=4*valid:
            # A shadow request has a shorter 20-byte input and cannot stand
            # in for the sequence-bound 44-byte session control command.
            state = "UNRECONCILED"
        else:
            state = "NATIVE_COUNTS_ONLY"
    elif shadow:
        state = "SHADOW"
    elif calls or kotlin:
        state = "FALLBACK_OR_REFERENCE"
    if state in ("UNRECONCILED","MIXED_REQUIRES_OPERATION_TRACE") or (
            state in ("MISSING_COUNTERS","INCOMPLETE_BOUNDARY") and (calls or accepted)):
        flags.append(scope+"_CONTROL_"+state)
    # A callback return proves dispatch only. It cannot prove decoder output.
    outcomes = {}
    effect_state = "UNVERIFIED"
    if "CONTROL_DISCARDED" in metrics:
        discarded = metrics["CONTROL_DISCARDED"]
        for op in ("QUALITY","AUDIO","SPEED","DECODER","CAST","LAYOUT"):
            outcomes[op] = {kind: metrics.get(f"CONTROL_{op}_{kind}") for kind in
                            ("REQUESTED","COMPLETED","FAILED","SKIPPED")}
        if not all(type(v) is int and v >= 0 for v in
                   [accepted,kotlin,discarded]+[n for row in outcomes.values() for n in row.values()]):
            effect_state = "MISSING_COUNTERS"
        elif (any(r["REQUESTED"] != r["COMPLETED"]+r["FAILED"] for r in outcomes.values()) or
              sum(r["REQUESTED"]+r["SKIPPED"] for r in outcomes.values()) != accepted+kotlin+discarded):
            effect_state = "UNRECONCILED"
        elif any(r["FAILED"] for r in outcomes.values()):
            effect_state = "CALLBACK_FAILED"
        elif any(r["COMPLETED"] for r in outcomes.values()):
            effect_state = "CALLBACKS_RETURNED"
        else:
            effect_state = "NO_EFFECT"
        if effect_state in ("MISSING_COUNTERS","UNRECONCILED","CALLBACK_FAILED"):
            flags.append(scope+"_CONTROL_EFFECT_"+effect_state)
    return dict(state=state,nativeDecisions=accepted,shadowMatches=shadow,referenceDecisions=kotlin,
                calls=calls,acceptedReceipts=valid,permissions=permissions,platformEffects=effect_state,
                callbacks=outcomes,discarded=metrics.get("CONTROL_DISCARDED"))


def reducer_work(block, scope):
    """Report mixed windows without inferring two decisions for one request."""
    events = block.get("counts")
    metrics = block.get("boundaryMetrics" if scope=="arm" else "metrics")
    def value(fields, key):
        v = fields.get(key) if isinstance(fields,dict) else None
        return v if type(v) is int and v>=0 else None
    def row(native, reference):
        if native is None or reference is None:
            state="UNMEASURED"
        elif native and reference:
            state="MIXED_WINDOW"
        elif native:
            state="NATIVE_OBSERVED"
        elif reference:
            state="REFERENCE_OBSERVED"
        else:
            state="NO_DECISIONS"
        return dict(native=native,reference=reference,state=state)
    hits = value(events,"INDEX_CANDIDATE_HIT")
    misses = value(events,"INDEX_CANDIDATE_MISS")
    return dict(selection=row(value(metrics,"SELECTION_NATIVE_DECISION"),
                              value(metrics,"SELECTION_REFERENCE_DECISION")),
                admission=row(value(metrics,"LANE_NATIVE_ADMISSION"),value(metrics,"LANE_REFERENCE_ADMISSION")),
                seek=row(value(events,"SEEK_CANDIDATE_MATCH"),value(metrics,"SEEK_REFERENCE_DECISION")),
                metadata=row(None if hits is None or misses is None else hits+misses,
                             value(metrics,"INDEX_REFERENCE_LOOKUP")))


def arm_work(row):
    active = row.get("nativeActivation") or {}
    window = row.get("nativeActivationWindow") or {}
    campaign = counts(active, "counts")
    during = counts(window, "counts")
    metrics = counts(active, "boundaryMetrics")
    flags = []
    steady = counts(window, "metrics")
    if "metrics" in window:
        if any(steady[k] > metrics[k] for k in steady):
            flags.append("INCONSISTENT_STEADY_METRICS")
        if any(type(x) is not int or x < 0 for x in (window.get("metrics") or {}).values()):
            flags.append("INVALID_STEADY_METRIC")
    transferred = {}
    for scope, values in (("arm", metrics), ("steady", steady)):
        total = sum(values[f"HUD_{key}_UPLOAD_BYTES"] for key in ("ATLAS", "NATIVE", "STANDALONE"))
        tower = sum(values[f"TOWER_{key}_UPLOAD_BYTES"] for key in ("BASE", "SECTOR", "TYRE"))
        if tower > total:
            flags.append(scope + "_TOWER_BYTES_EXCEED_TOTAL")
        transferred[scope] = dict(uploadedBytes=total, towerSubsetBytes=tower,
                                  measured="HUD_NATIVE_UPLOAD_BYTES" in
                                  ((window.get("metrics") if scope=="steady" else active.get("boundaryMetrics")) or {}))
    ops = {}
    boundary = {}
    controls = {}
    # Selection contains the dispatch and preparation work that is often
    # absent by the time a steady sample begins. Keep both intervals separate.
    selection = row.get("selectionNativeWindow")
    intervals = {"arm": active, "steady": window}
    if isinstance(selection, dict) and selection:
        intervals["selection"] = selection
    elif "selectionNativeWindow" in row:
        flags.append("INVALID_SELECTION_WINDOW")
    for scope, block in intervals.items():
        if not block or block.get("boundaryBusyThreads") != 0 or block.get("boundaryDroppedThreadCalls") != 0:
            flags.append(scope + "_INCOMPLETE_THREAD_SNAPSHOT")
        totals = {}
        events = block.get("boundaryThreads", [])
        if not isinstance(events,list) or any(not isinstance(event,dict) for event in events):
            flags.append(scope + "_INVALID_THREAD_ROWS")
            events = [event for event in events if isinstance(event,dict)] if isinstance(events,list) else []
            block = dict(block, boundaryThreads=events)
        for event in events:
            op = event.get("operation")
            counters = ("calls", "accepted", "declaredInputBytes", "acceptedOutputBytes", "wallNs")
            if (not isinstance(op,str) or not op or not all(type(event.get(k)) is int and event[k] >= 0 for k in counters)
                    or event["accepted"] > event["calls"]):
                flags.append(scope + "_INVALID_COUNTER")
                continue
            totals.setdefault(op, Counter()).update({k: event[k] for k in counters})
        ops[scope] = totals
        controls[scope] = control_work(scope,block,totals,flags)
        boundary[scope] = boundary_audit(scope,block,metrics if scope=="arm" else counts(block,"metrics"),totals,flags)
    observation = row.get("selectionTransitionObservation")
    transition = None
    if isinstance(observation,dict):
        elapsed, cpu = observation.get("elapsedMs"), observation.get("processCpuMs")
        phase = observation.get("scope")
        if phase == "PROCESS_CPU_DURING_INCOMPLETE_SELECTION":
            flags.append("INCOMPLETE_SELECTION")
        if (phase in ("PROCESS_CPU_DURING_INCOMPLETE_SELECTION",
                      "PROCESS_CPU_DURING_SELECTION_TO_INTERNAL_READINESS_NOT_SCANOUT")
                and type(elapsed) is int and elapsed >= 0 and type(cpu) is int and cpu >= 0):
            transition = dict(scope=phase, elapsedMs=elapsed, processCpuMs=cpu,
                              processCpuPct=100*cpu/elapsed if elapsed else None)
        else:
            flags.append("INVALID_SELECTION_OBSERVATION")
    elif observation is not None:
        flags.append("INVALID_SELECTION_OBSERVATION")
    selection_events = Counter()
    selection_metrics = Counter()
    if "selection" in intervals:
        edges = [active.get("startMonoNs"), selection.get("startMonoNs"),
                 selection.get("endMonoNs"), active.get("sampleMonoNs")]
        enclosed = all(type(v) is int and v > 0 for v in edges) and edges == sorted(edges) and edges[1] < edges[2]
        if not enclosed:
            flags.append("SELECTION_OUTSIDE_ARM")
        separate = enclosed and type(window.get("startMonoNs")) is int and edges[2] <= window["startMonoNs"]
        if window and not separate:
            flags.append("SELECTION_STEADY_ORDER_UNPROVEN")
        for field in ("counts", "metrics"):
            if not isinstance(selection.get(field), dict) or any(
                    type(v) is not int or v < 0 for v in selection[field].values()):
                flags.append("INVALID_SELECTION_COUNTER")
        selection_events = counts(selection,"counts")
        selection_metrics = counts(selection,"metrics")
        def exceeds(part, other, total):
            return any(v + (other.get(k,0) if separate else 0) > total.get(k,0) for k,v in part.items())
        if exceeds(selection_events,during,campaign) or exceeds(selection_metrics,steady,metrics):
            flags.append("SELECTION_COUNTERS_EXCEED_ARM")
        if any(exceeds(values,ops["steady"].get(op,{}),ops["arm"].get(op,{}))
               for op,values in ops["selection"].items()):
            flags.append("SELECTION_CALLS_EXCEED_ARM")
    for op,values in ops["steady"].items():
        if any(v > ops["arm"].get(op,{}).get(k,0) for k,v in values.items()):
            flags.append("STEADY_CALLS_EXCEED_ARM")
    if active.get("scope") and window.get("scope"):
        edges=[active.get("startMonoNs"),window.get("startMonoNs"),window.get("endMonoNs"),active.get("sampleMonoNs")]
        if not all(type(v) is int for v in edges) or edges!=sorted(edges):
            flags.append("STEADY_OUTSIDE_ARM")
    for b,field in ((active,"counts"),(active,"boundaryMetrics"),(window,"counts")):
        if any(type(v) is not int or v<0 for v in (b.get(field) or {}).values()):
            flags.append("INVALID_ACTIVATION_COUNTER")
    if any(during[k] > campaign[k] for k in during):
        flags.append("INCONSISTENT_EVENT_WINDOWS")
    pair = row.get("pair", "")
    for key in campaign:
        if "FALLBACK" in key or "REJECTED" in key:
            flags.append(key)
    if campaign["MAP_FUSED_DRAW"] and campaign["MAP_LEGACY_PACKET_DRAW"]:
        flags.append("MIXED_MAP_PATHS_REQUIRE_FRAME_ATTRIBUTION")
    if campaign["HUD_RETAINED_POSE_APPLIED"]:
        accepted = ops["arm"].get("HUD_GL_POSE_JNI", {}).get("accepted")
        if accepted != campaign["HUD_RETAINED_POSE_APPLIED"] or accepted != metrics["HUD_LEASED_POSITION_FRAMES"]:
            flags.append("DIRECT_POSE_LEASE_UNPROVEN")
    if campaign["INDEX_CANDIDATE_MISS"] and not campaign["METADATA_NATIVE_PAYLOAD_READ"]:
        flags.append("NO_PAYLOAD_REUSE_OBSERVED")
    if row.get("candidate") is True:
        required = {"A3_RUST_RETAINED_HUD_4": "HUD_RETAINED_POSE_APPLIED",
                    "A3_RUST_RETAINED_TOWER_4": "TOWER_ORDER_APPLIED",
                    "A3_FUSED_MAP_POSE_4": "MAP_FUSED_DRAW", "MAP_POSE_1": "MAP_FUSED_DRAW"}
        if pair in required and not during[required[pair]]:
            flags.append("NO_STEADY_RENDER_EVENT")
    shadow = {k:v for k,v in campaign.items() if "SHADOW" in k or k in ("ARCHIVE_GROUP_MATCH","ARCHIVE_METADATA_MATCH")}
    return dict(cell=row.get("cell"), pair=pair, feeds=row.get("feeds"),
                selectionObservation=transition, selectionEvents=selection_events, selectionMetrics=selection_metrics,
                selectionCoverage="PRESENT" if "selection" in intervals else "UNOBSERVED",
                candidate=row.get("candidate"), result=row.get("result"),
                shadowOnlyEvents=shadow, events=campaign - Counter(shadow), steadyEvents=during,
                declaredBoundaryMetrics=metrics, steadyMetrics=steady, uploads=transferred, operations=ops, findings=sorted(set(flags)),
                reducerWork={scope:reducer_work(block,scope) for scope,block in intervals.items()},
                controlWork=controls,boundaryReconciliation=boundary, frameExclusiveOwnership="UNVERIFIED")


def audit(report):
    rows = [arm_work(cell) for cell in report.get("cells", [])]
    identities = [r["cell"] for r in rows]
    identified = (all(isinstance(k, str) and k for k in identities) and len(set(identities)) == len(rows)
                  and bool(rows) and report.get("artifactIdentityVerified") is True and
                  all(re.fullmatch("[0-9a-f]{%d}" % n, report.get(k) or "") for k,n in
                      (("sourceSha",40), ("apkSha256",64))))
    return dict(run=report.get("run"), sampledRoutes=route_audit(report), identified=identified, source=report.get("sourceSha"),
                apk=report.get("apkSha256"), arms=rows, findings=Counter(k for r in rows for k in r["findings"]),
                scope="PROCESS_COUNTERS_ONLY", duplicateWorkClosure="UNVERIFIED", promotion="NONE")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("campaign")
    print(json.dumps(audit(read(parser.parse_args().campaign)), indent=2))
