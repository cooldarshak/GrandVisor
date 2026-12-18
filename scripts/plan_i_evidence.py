"""Plan I canonical evidence and paired 1x analysis.

Identity is separate from logical case references. Historical or warm-window
observations never substitute for independent cold, repeat or stress samples.
Only raw-revalidated, exact-input complete units can remove fresh work.
"""
import collections
import hashlib
import json
import math
import statistics
import rust_feed_benchmark as rust
import plan_i_continuous as continuous

ACTIVE={"ACTIVE_REFERENCE","ACTIVE_COMBINATION"}
WORKLOAD=("profile_id","quality","fps","feeds","scope","api","target","arch","device","ram")
# Positive delta means worse for every regression metric except throughput.
METRICS={
    "submitted_1x_per_s":("relative",-.05,"lower"),
    "peak_pss_mib":("relative",.05,"higher"),
    "flowMaxGapNs1x":("relative",.10,"higher"),
    "sampled_pss_growth_mib":("absolute",10,"higher"),
    "retired_pss_delta_mib":("absolute",10,"higher"),
    "bufferingMs":("absolute",250,"higher"),
    "cpu_core_pct":("relative",None,"higher"),
    "gcMs":("absolute",None,"higher"),
    "droppedEvents":("absolute",None,"higher"),
    "startupMs":("absolute",None,"higher"),
    "seekCodecP95Ms":("absolute",None,"higher"),
}

def seal(value):
    return hashlib.sha256(json.dumps(value,sort_keys=True,separators=(",",":"),allow_nan=False).encode()).hexdigest()

def workload(job):
    return {k:job[k] for k in WORKLOAD}

def case_key(job,case):
    return seal(dict(workload=workload(job),kind=job["kind"],protocol=job.get("protocol"),
        trace_schema=job.get("trace_schema",1),duration_ms=rust.phase_ms(job,case),speeds=list(rust.speeds(job)),
        seeks=rust.stress_seeks(job,case),variant=case["variant"],spec=rust.ALL_VARIANTS[case["variant"]],
        block=case["block"],control=job.get("control_variant"),continuous=continuous.eligible(job)))

def group_key(job):
    return seal(dict(cases=[case_key(job,c) for c in rust.cases(job)]))

def unit_key(unit,lookup):
    # IDs and worker packing are not physical input; ordered windows and
    # independent AB/BA case ordering ARE inputs and cannot be discarded.
    return seal(dict(groups=[group_key(lookup[j]) for j in unit["jobs"]],
        session={k:unit["session"][k] for k in ("source","protocol","windows")} if "session" in unit else None))

def observed_key(row,source,apks,bundle,guest,raw_digest,origin):
    return seal(dict(source=source,apks=apks,bundle=bundle,guest=guest,
        fixture=row.get("fixtureSha256"),route=row["route"],activation=row["activation"],
        display_hz=row["metrics"].get("displayHz","UNAVAILABLE"),
        raw_digest=raw_digest,origin=origin,
        observation=row.get("observation_id",row["case"]["id"])))

def number(value):
    try:v=float(value)
    except (ValueError,TypeError):return None
    return v if math.isfinite(v) else None

def metric_delta(candidate,control,key,mode):
    a=number(candidate.get(key));b=number(control.get(key))
    if a is None or b is None:return None
    if mode=="relative":
        if b<=0 or a<0:return None
        return a/b-1
    return a-b

def active(row):
    return row.get("status")=="PASS" and row.get("activation") in ACTIVE

def matched(job,rows):
    expected=rust.cases(job)
    actual=collections.defaultdict(list)
    for r in rows:actual[(r["case"]["block"],r["case"]["variant"])].append(r)
    pairs=[];issues=[]
    candidate=job.get("selected_variant")
    if not candidate:raise ValueError("missing candidate")
    for block in sorted({c["block"] for c in expected}):
        a=actual[(block,candidate)];b=actual[(block,job["control_variant"])]
        if len(a)!=1 or len(b)!=1 or not(active(a[0]) and active(b[0])):
            issues.append("INCOMPLETE_ACTIVE_MATCHED_EVIDENCE");continue
        a,b=a[0],b[0]
        if (a.get("measurement_identity")!=b.get("measurement_identity") or
            a.get("fixtureSha256")!=b.get("fixtureSha256") or a.get("route")!=b.get("route") or
            a.get("hardwareProof")!=b.get("hardwareProof") or
            a["metrics"].get("displayHz")!=b["metrics"].get("displayHz") or
            a.get("measurement_protocol")!=b.get("measurement_protocol") or
            a.get("observation_id") is not None or b.get("observation_id") is not None or
            rust.publication_label(a)!=rust.publication_label(b)):
            issues.append("UNMATCHED_MEASUREMENT_CONDITIONS");continue
        for measured in (a,b):
            if hud_metrics(measured)["geometry_violations"]:issues.append("MAP_GEOMETRY_VIOLATION")
        publication=rust.publication_label(a,b)
        if publication==rust.BUFFERED_1X:issues.append("BUFFERED_1X_NOT_LIVE_STITCHING")
        order=[c["variant"] for c in expected if c["block"]==block]
        pairs.append(dict(block=block,order=order,publication=publication,
            deltas={k:metric_delta(a["metrics"],b["metrics"],k,v[0]) for k,v in METRICS.items()}))
    if len({seal(r.get("measurement_identity")) for r in rows if active(r)})>1:
        issues.append("DISTINCT_APK_IDENTITIES_NO_CROSS_EPOCH_POOLING")
        pairs=[]
    summaries={}
    for key,(mode,limit,direction) in METRICS.items():
        vals=[p["deltas"][key] for p in pairs if p["deltas"][key] is not None]
        required=len(expected)//2
        entry=dict(unit="fraction" if mode=="relative" else "native_metric_unit",
            available=len(vals),expected=required,median=None,min=None,max=None,spread=None,
            favorable=0,unfavorable=0,unchanged=0,qualification="UNAVAILABLE")
        if vals:
            med=statistics.median(vals)
            entry.update(median=med,min=min(vals),max=max(vals),spread=max(vals)-min(vals),
                favorable=sum(v>0 if direction=="lower" else v<0 for v in vals),
                unfavorable=sum(v<0 if direction=="lower" else v>0 for v in vals),
                unchanged=sum(v==0 for v in vals),
                qualification="COMPLETE" if len(vals)==required else "PARTIAL")
            if limit is not None and len(vals)==required:
                if med<limit if direction=="lower" else med>limit:
                    issues.append(key.upper()+"_REGRESSION")
                if mode=="relative" and required>1 and max(vals)-min(vals)>.10:
                    issues.append(key.upper()+"_HIGH_VARIABILITY")
        if limit is not None and len(vals)!=required:issues.append(key.upper()+"_UNAVAILABLE")
        summaries[key]=entry
    if len(pairs)!=len(expected)//2:issues.append("INCOMPLETE_ACTIVE_MATCHED_EVIDENCE")
    # Six independent blocks are evidence about reproducibility, not a claim
    # of statistical significance or actual scanout. A single stress pair
    # cannot establish repeat variance.
    return dict(job=job["id"],candidate=candidate,control=job["control_variant"],
        workload=workload(job),kind=job["kind"],expected=len(expected),qualified=2*len(pairs),
        measurement_identities=sorted({seal(r.get("measurement_identity")) for r in rows}),
        original_measurement_identities=[r.get("measurement_identity") for i,r in enumerate(rows)
            if all(r.get("measurement_identity")!=p.get("measurement_identity") for p in rows[:i])],
        pairs=pairs,metrics=summaries,issues=sorted(set(issues)),
        status="INCONCLUSIVE_OR_ESCALATE" if issues else "MATCHED_ACTIVE_EVIDENCE",
        promotion="PHYSICAL_FUNCTIONAL_AND_CROSS_WORKLOAD_ACCEPTANCE_REQUIRED")

def screen_comparisons(job,rows):
    # Within a single raw-revalidated group only. Warm windows share lifetime;
    # no cold/startup or terminal comparisons are attributed to each window.
    if job["kind"]!="screen" or job["scope"]=="OFF":return []
    references=[r for r in rows if r["case"]["variant"]==job["control_variant"]]
    if len(references)!=1 or not active(references[0]):return []
    ref=references[0];out=[]
    for r in rows:
        if not active(r) or r["case"]["variant"]==job["control_variant"]:continue
        if (r.get("measurement_identity"),r.get("fixtureSha256"),r.get("route"),r["metrics"].get("displayHz"),rust.publication_label(r)) != (
            ref.get("measurement_identity"),ref.get("fixtureSha256"),ref.get("route"),ref["metrics"].get("displayHz"),rust.publication_label(ref)):continue
        if continuous.eligible(job) and (r.get("observation_id","").rsplit(":",1)[0]!=ref.get("observation_id","").rsplit(":",1)[0] or not r.get("observation_id")):continue
        deltas={k:metric_delta(r["metrics"],ref["metrics"],k,v[0]) for k,v in METRICS.items()}
        if job["feeds"]==0:
            deltas["hud_peak_pss_kib"]=metric_delta(r["metrics"],ref["metrics"],"peakPssKiB","relative")
            deltas["hud_cpu_ms"]=metric_delta(r["metrics"],ref["metrics"],"cpuMs","relative")
        out.append(dict(job=job["id"],candidate=r["case"]["variant"],control=job["control_variant"],
            workload=workload(job),deltas=deltas,qualification="SCREEN_ONLY_NOT_INDEPENDENT_REPEATS",
            publication=rust.publication_label(r,ref),candidate_hud=hud_metrics(r),control_hud=hud_metrics(ref),
            measurement_identity=r.get("measurement_identity")))
    return out

def hud_metrics(row):
    trace=row.get("hud_trace",{})
    out=[]
    for stage in trace.get("stages",[]):
        x=stage["summary"];seconds=number(x.get("elapsedNs"))
        seconds=seconds/1e9 if seconds and seconds>0 else None
        def rate(k):
            v=number(x.get(k));return v/seconds if v is not None and seconds else None
        out.append(dict(owner=stage["owner"],phase=stage["phase"],
            draw_or_submit_per_s=rate("count"),media_revision_proxy_per_s=rate("freshMedia") if number(x.get("freshMedia")) else None,
            changed_entities_per_s=rate("changed"),max_revision_gap_ns=number(x.get("maxFreshGapNs")) if (number(x.get("freshMedia")) or 0)>1 else None,
            p50_upper_ns=number(x.get("p50UpperNs")),p95_upper_ns=number(x.get("p95UpperNs")),
            p99_upper_ns=number(x.get("p99UpperNs")),samples=number(x.get("stored")),
            truncated=number(x.get("truncated")),qualification=stage["qualification"]))
    for stage in out:
        for k in ("p50_upper_ns","p95_upper_ns","p99_upper_ns"):
            if stage[k] is not None and stage[k]<0:stage[k]=None
    oracles=row.get("hud_oracles",{})
    calibration=[(int(b["enabledNs"])-int(b["disabledNs"]))/int(b["calls"]) for b in oracles.get("calibration",[])]
    quality=trace.get("quality",[])
    return dict(stages=out,quality=quality,geometry_violations=sum(q["failures"] for q in quality
                if q["owner"].startswith("map-label-") or q["owner"]=="map-dot-lag-px"),
                calibration_ns_per_call=statistics.median(calibration) if calibration else None,
                calibration_qualification="MICROBENCHMARK_NOT_FRAME_OVERHEAD",
                source_coordinate_oracle=oracles.get("map_oracle"),
                actual_visible_fps="UNAVAILABLE",motion_error="UNAVAILABLE",
                event_to_visible_latency="UNAVAILABLE",physical_present="UNAVAILABLE")

def comparison_report(jobs,results,historical):
    grouped=collections.defaultdict(list)
    for r in results:grouped[r["job"]["id"]].append(r)
    paired=[matched(j,grouped[j["id"]]) for j in jobs if j["kind"] in ("repeat","endurance")]
    screens=[r for j in jobs for r in screen_comparisons(j,grouped[j["id"]])]
    def key(j,v):return (j["profile_id"],j["quality"],j["fps"],j["feeds"],j["scope"],v)
    qualified=collections.defaultdict(dict)
    for r in paired:qualified[key(r["workload"],r["candidate"])][r["kind"]]=r
    planned_screens=collections.defaultdict(set)
    screen_results=collections.defaultdict(list)
    for j in jobs:
        if j["kind"]!="screen" or j["scope"]=="OFF":continue
        for case in rust.cases(j):
            if case["variant"]!=j["control_variant"]:planned_screens[key(j,case["variant"])].add(j["id"])
    for row in results:
        j=row["job"]
        if j["kind"]=="screen" and row["case"]["variant"]!=j.get("control_variant"):
            screen_results[key(j,row["case"]["variant"])].append(row)
    candidates=[]
    historical_set={tuple(x) for x in historical}
    for k in sorted(historical_set|set(qualified)|set(planned_screens)):
        a=qualified[k];issues=[]
        for kind in ("repeat","endurance"):
            if kind not in a:issues.append(kind.upper()+"_MISSING")
            else:issues.extend(a[kind]["issues"])
        screened=screen_results[k]
        identities={seal(r.get("measurement_identity")) for r in screened if active(r)}
        for item in a.values():identities.update(item.get("measurement_identities",[]))
        if len(identities)>1:issues.append("DISTINCT_APK_IDENTITIES_NO_CROSS_EPOCH_PROMOTION")
        if k in planned_screens and not screened:issues.append("SCREEN_NOT_EXECUTED")
        if screened and not any(active(r) for r in screened):issues.append("NO_ACTIVE_SCREEN_OBSERVATION")
        if any(hud_metrics(r)["geometry_violations"] for r in screened):issues.append("MAP_GEOMETRY_VIOLATION")
        if k not in qualified:issues.append("SCREEN_ONLY_NO_PREDECLARED_REPEAT_STRESS_NONPROMOTION")
        candidates.append(dict(workload=list(k[:-1]),candidate=k[-1],historical_inconclusive=k in historical_set,
            screened_cases=len(screened),active_screen_cases=sum(active(r) for r in screened),
            planned_screen_groups=len(planned_screens[k]),
            screen_activation_issues=sorted({x for r in screened for x in r.get("activation_issues",[])}),
            repeat=a.get("repeat"),endurance=a.get("endurance"),issues=sorted(set(issues)),
            status="INCONCLUSIVE_OR_ESCALATE" if issues else "MATCHED_EMULATOR_EVIDENCE_ONLY"))
    from plan_i_gpu import comparison_ledger
    return dict(matched_qualification=paired,screen_comparisons=screens,candidate_reviews=candidates,
        feature_contrasts=comparison_ledger(jobs,results),
        thresholds="HISTORICAL_EXPLORATORY_GUARDRAILS_NOT_DEVICE_SLA",physical_promotion=False)
