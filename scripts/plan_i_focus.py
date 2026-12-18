"""Decision screening: four SD cameras, 50fps, one Rust player/decoder.

The original campaign is archived, not an acceptance target. Keep the prior
report intact. New comparisons use controls measured in the same session.
"""
import collections
import json
import os
from pathlib import Path
import statistics
import ci_resume as ci
import rust_feed_benchmark as rust
import plan_i as original
import plan_i_campaign as campaign
import plan_i_continuous as continuous
import plan_i_evidence as evidence
require=rust.require
FOCUS="FOUR_FEED_DECISION_120S_V1"
MAX_WORKERS=36
BASE_RUN=47085200359
BASE_SOURCE="fe5f255e78d750f97262af1499728abdfb9e1d7c"
BASE_ARTIFACT=dict(id=15712125269,name="plan-i-v2-report",size_in_bytes=15108887,
    digest="sha256:feb83fbd2e88b0f00773c04f789aebd53303e048e2908760d30696eea183ebc7")
BASE_SUMMARY_SHA256="ca38e1a95ed9d620ebe521007b097967c652a3d5b1b653b8130dc1558f7f1ecf"
COVERED_DIGEST="6a5dcac56e077daedf4680da58b5fdab4e568eb54f048922bb3b80cc9e798e44"
SCOPES=("OFF","MAP","TOWER","BOTH")

def all_keys():
    return {(p,s,v) for p in rust.PROOF_PROFILES for s in SCOPES
        for v,spec in rust.ALL_VARIANTS.items() if s in spec["scopes"] and spec.get("map","TRACK")=="TRACK"}

def key(row):
    j=row["job"]
    return j["profile_id"],j["scope"],row["case"]["variant"]

def old_rows(report):
    h=report["historical_evidence"]
    return report["results"]+h["rows"]+h["pilot"]["rows"]

def coverage(report):
    require(report["source"]==BASE_SOURCE and report["planned_full"]==12298
        and report["counts"]["PASS"]==1969 and report["counts"]["UNSUPPORTED_CAPABILITY"]==264
        and report["fresh_counts"]=={"PASS":721,"UNSUPPORTED_CAPABILITY":19}
        and not report["errors"] and report["functional_evidence"]["complete"] and report["historical_evidence"]["canonical_cases"]==954
        and report["historical_evidence"]["stage_cases"]==234
        and len(report["historical_evidence"]["pilot"]["rows"])==108,"prior report identity drift")
    keys=sorted({key(r) for r in old_rows(report) if r["status"]=="PASS"
        and r["job"]["feeds"]==4 and r["job"]["quality"]=="sd576" and r["job"]["fps"]==50
        and r["metrics"].get("scope",r["job"]["scope"])==r["job"]["scope"] and key(r) in all_keys()})
    require(evidence.seal(keys)==COVERED_DIGEST,"prior four-feed coverage drift")
    return [list(k) for k in keys]

def load_base(repo,dest):
    catalog=ci.artifact_catalog(ci.list_all(repo,BASE_RUN,"artifacts"))
    a=catalog[BASE_ARTIFACT["name"]]
    require(all(a[k]==v for k,v in BASE_ARTIFACT.items()),"prior decision archive identity changed")
    ci.download(repo,a,dest)
    require(rust.digest(Path(dest)/"summary.json")==BASE_SUMMARY_SHA256,"original report bytes differ")
    d=ci.read(Path(dest)/"summary.json")
    return d,coverage(d)

def inventory(covered):
    require(evidence.seal(covered)==COVERED_DIGEST,"unknown prior coverage")
    seen={tuple(x) for x in covered};missing=all_keys()-seen
    require(len(seen)==90 and len(missing)==268,"four-feed inventory drift")
    jobs=[]
    # Only missing candidates, plus the existing Compose control in each
    # matched group. OFF is measured once per device as a current anchor.
    for profile in rust.PROOF_PROFILES:
        for scope in SCOPES:
            control="off" if scope=="OFF" else "compose"
            names=sorted(v for p,s,v in missing if (p,s)==(profile,scope))
            if scope=="OFF":names=[]
            if not names and scope!="OFF":continue
            for i in range(0,max(1,len(names)),5):
                j=original.make_job(profile,"sd576",50,4,scope,"screen",f"decision-{i//5+1:02}",
                    control_variant=control,plan_i_variants=[control,*[v for v in names[i:i+5] if v!=control]])
                j.update(id="focus-"+j["id"],tier="plan_i_v2",protocol=rust.FOCUS_PROTOCOL,trace_schema=4)
                jobs.append(j)
    actual={(j["profile_id"],j["scope"],c["variant"]) for j in jobs for c in rust.cases(j)}
    require(missing<=actual<=missing|{(p,s,"off" if s=="OFF" else "compose")
        for p in rust.PROOF_PROFILES for s in SCOPES},"unexpected fresh permutation")
    return jobs

def schedule(jobs):
    import plan_i_tranche as t
    units=t.units(jobs);lookup={j["id"]:j for j in jobs}
    # One bounded session per parallel worker when possible, balance longer
    # sessions first. Each worker is homogeneous in Android guest profile.
    workers=[]
    for u in sorted(units,key=lambda x:(-x["seconds"],x["key"])):
        peers=[w for w in workers if w["profile_id"]==u["profile"]]
        if len(workers)<MAX_WORKERS:
            j=lookup[u["jobs"][0]]
            w={k:j[k] for k in ("profile_id","api","target","arch","device","ram")}
            w.update(id=f'{u["profile"]}-decision-{len(workers):02}',stage="breadth",
                seconds=t.WORKER_SETUP_SECONDS,jobs=[],unit_keys=[])
            workers.append(w)
        else:
            require(peers,"no compatible worker")
            w=min(peers,key=lambda x:x["seconds"])
        w["seconds"]+=u["seconds"];w["jobs"].extend(u["jobs"]);w["unit_keys"].append(u["key"])
    state={u["key"]:dict(status="SELECTED_FRESH",jobs=u["jobs"],stage="breadth",profile=u["profile"],
        cases=sum(len(rust.cases(lookup[j])) for j in u["jobs"]),
        observations=len(u["session"]["windows"]),measurement_seconds=t.measurement_seconds(u,lookup),
        estimated_seconds=u["seconds"]) for u in units}
    counts={k:sum(x[k] for x in state.values()) for k in ("cases","observations","measurement_seconds","estimated_seconds")}
    counts["units"]=len(units)
    return dict(schema=1,units=state,counts={"SELECTED_FRESH":counts},
        matrices={s:{"include":workers if s=="breadth" else []} for s in campaign.STAGES},
        assumptions=dict(max_workers=MAX_WORKERS,setup_seconds=t.WORKER_SETUP_SECONDS,
            limit_seconds=3600,reserve_seconds=300,estimated_critical_seconds=300+max(w["seconds"] for w in workers),
            qualification="ESTIMATE_NOT_QUEUE_OR_RUNNER_SLA"),
        selected=list(state),reused=[],outstanding=[],complete_evidence=False)

def analyse(baseline,rows,covered):
    """Keep original evidence and new within-session contrasts distinct."""
    all_old=old_rows(baseline)
    fresh=[r for r in rows if r["status"]=="PASS"]
    observed={key(r) for r in fresh};old=set(map(tuple,covered));missing=all_keys()-old-observed
    def scope_rows(profile,scope):
        return [r for r in fresh if r["job"]["profile_id"]==profile and r["job"]["scope"]==scope]
    def metrics(r):
        m=r["metrics"]
        names=("peak_pss_mib","pss_after_mib","submitted_1x_per_s","cpu_core_pct",
               "flowMaxGapNs1x","bufferingMs","droppedEvents","sampled_pss_growth_mib")
        return {k:m.get(k) for k in names}
    # Match new candidates to their own exact session control, never compare
    # absolute values across APK/fixture/protocol epochs.
    pairs=[]
    grouped=collections.defaultdict(list)
    for r in fresh:grouped[r["job"]["id"]].append(r)
    for group in grouped.values():
        j=group[0]["job"]
        for x in evidence.screen_comparisons(j,group):
            pairs.append(x)
    def diagnostic(v):
        return rust.ALL_VARIANTS[v].get("foreground","FULL") in ("STATIC_ONLY","SAMPLE_ONLY","DOTS_ONLY")
    def performance_ok(x):
        d=x["deltas"]
        # Use the existing exploratory memory, video and pacing guardrails
        # rather than an arbitrary score or a minimum emulator FPS SLA.
        limits=(("peak_pss_mib",.05,False),("submitted_1x_per_s",-.05,True),
            ("flowMaxGapNs1x",.10,False),("sampled_pss_growth_mib",10,False),("bufferingMs",250,False))
        return all(d.get(k) is not None and (d[k]>=lim if low else d[k]<=lim) for k,lim,low in limits)
    shortlist={};geometry_blocked={}
    for p in rust.PROOF_PROFILES:
        for scope in ("MAP","TOWER","BOTH"):
            candidates=[x for x in pairs if x["workload"]["profile_id"]==p and x["workload"]["scope"]==scope
                and not diagnostic(x["candidate"]) and performance_ok(x)]
            candidates.sort(key=lambda x:(x["deltas"]["peak_pss_mib"],-x["deltas"]["submitted_1x_per_s"],
                x["deltas"].get("flowMaxGapNs1x",0)))
            shortlist[p+":"+scope]=[x for x in candidates if not x["candidate_hud"]["geometry_violations"]][:5]
            geometry_blocked[p+":"+scope]=[x for x in candidates if x["candidate_hud"]["geometry_violations"]][:5]
    # Report all original four-feed measurements including unsupported
    # activation; preserve independent workload and APK identity.
    historical=[]
    for r in all_old:
        j=r["job"]
        if r["status"]!="PASS" or j["feeds"]!=4 or j["quality"]!="sd576" or j["fps"]!=50 or key(r) not in all_keys():continue
        historical.append(dict(key=list(key(r)),job=j["id"],case=r["case"]["id"],
            activation=r["activation"],activation_issues=r.get("activation_issues",[]),
            metrics=metrics(r),origin=r.get("origin"),
            measurement_identity=r.get("measurement_identity") or
                {k:r.get(k) for k in ("source","bundle","apks")},protocol=r.get("measurement_protocol"),
            qualification="ORIGINAL_HISTORICAL_NOT_POOLED_WITH_CURRENT_APK"))
    coverage_rows=[]
    for k in sorted(all_keys()):
        a=[r for r in historical if tuple(r["key"])==k]
        b=[r for r in fresh if key(r)==k]
        coverage_rows.append(dict(key=list(k),historical_records=len(a),fresh_records=len(b),
            active=any(r["activation"] in evidence.ACTIVE for r in a+b),
            historical_activation=sorted({r["activation"] for r in a}),
            fresh_activation=sorted({r["activation"] for r in b}),
            status="MEASURED_CURRENT" if b else "MEASURED_HISTORICAL" if a else "OUTSTANDING"))
    return dict(scope=FOCUS,total_configurations=len(all_keys()),prior_configurations=len(old),
        new_configurations=len(observed-old),outstanding=[list(x) for x in sorted(missing)],
        prior_evidence_records=len(all_old),new_raw_pass_records=len(fresh),
        old_report_identity=BASE_ARTIFACT,matched_screen_comparisons=pairs,
        shortlist=shortlist,geometry_blocked_performance_candidates=geometry_blocked,
        coverage_ledger=coverage_rows,historical_four_feed_records=historical,
        original_screen_comparisons=baseline.get("screen_comparisons",[]),
        original_feature_contrasts=baseline.get("feature_contrasts",[]),
        original_candidate_reviews=baseline.get("candidate_reviews",[]),
        old_matched_qualification=baseline["matched_qualification"],
        historical_decision=baseline["historical_evidence"]["decision"],
        raw_results=[dict(key=list(key(r)),activation=r["activation"],activation_issues=r.get("activation_issues",[]),
            metrics=metrics(r),hud_metrics=r.get("hud_metrics",{}),origin=r.get("origin"),measurement_identity=r.get("measurement_identity"))
            for r in fresh],qualification="ENGINEERING_SHORTLIST_NOT_PHYSICAL_ACCEPTANCE",
        architecture="RETAIN_RUST_SINGLE_PLAYER_SINGLE_DECODER",
        note="Static/sampling ablations and inactive features are diagnostics, not promotion candidates. Same-session controls only. Review historical matched comparisons and actual physical-device acceptance before renderer default change.")
