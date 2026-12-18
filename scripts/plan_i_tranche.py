"""Plan I bounded resumable proof tranche.

All complete matched groups/sessions remain atomic. A green tranche means only
its planned jobs passed. The residual ledger is never dropped or called green.
The budget is an estimate with an explicit reserve, not a GitHub queue SLA.
"""
import collections
from datetime import datetime,timezone
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import plan_i_campaign as campaign
import plan_i_continuous as continuous
import plan_i_evidence as evidence
import plan_i_requirements as requirements
import plan_i_history as history
import plan_i_functional as functional
import plan_i_focus as focus
import rust_feed_benchmark as rust
import ci_resume as ci

require=rust.require
MODE="campaign-tranche"
MAX_SECONDS=3600
# Build 1022: APK job 1007s, critical jobs <=270s, measured worker
# non-benchmark setup ~24–55s. Admission, restore, queue and report are
# variable. Preserve substantial reserve rather than promising a hard SLA.
RESERVE_SECONDS=2100
WORKER_SETUP_SECONDS=180
MAX_WORKER_SECONDS=MAX_SECONDS-RESERVE_SECONDS
MAX_WORKERS=16

def units(jobs):
    lookup={j["id"]:j for j in jobs}
    out=[]
    for stage in campaign.STAGES:
        for u in continuous.units([j for j in jobs if campaign.stage(j)==stage]):
            out.append(dict(u,stage=stage,key=evidence.unit_key(u,lookup),
                profile=lookup[u["jobs"][0]]["profile_id"]))
    require(len({u["key"] for u in out})==len(out),"duplicate complete unit identity")
    require(collections.Counter(j["id"] for j in jobs)==collections.Counter(j for u in out for j in u["jobs"]),"unit inventory mismatch")
    return out

def measurement_seconds(unit,lookup):
    if "session" in unit:
        return len(unit["session"]["windows"])*(120 if unit["session"]["protocol"]==rust.FOCUS_PROTOCOL else 10)
    return sum(rust.phase_ms(lookup[j],c)//1000*len(rust.speeds(lookup[j])) for j in unit["jobs"] for c in rust.cases(lookup[j]))

def prioritize(unit,lookup):
    j=lookup[unit["jobs"][0]]
    # Single-feed TV and phone before breadth; protect all 26 inconclusive
    # cases and the seven missing historical stress comparisons.
    historical={(p,q,f,n,s,v) for p,q,f,n,s,v in campaign.HISTORICAL}
    is_historical=(j["profile_id"],j["quality"],j["fps"],j["feeds"],j["scope"],j.get("selected_variant")) in historical
    if j["feeds"]==1 and j["profile_id"]=="tv31-lowram":tier=0
    elif is_historical:tier=1
    elif j["feeds"]==1 or j["feeds"]==0:tier=2
    else:tier=3
    return (tier,0 if j["kind"]=="screen" else 1 if j["kind"]=="repeat" else 2,unit["key"])

def make_schedule(jobs,verified=None,max_workers=MAX_WORKERS,budget=MAX_SECONDS,reserve=RESERVE_SECONDS,repair=None):
    verified=verified or {}
    full=units(jobs);lookup={j["id"]:j for j in jobs}
    require(set(verified)<=set(u["key"] for u in full),"unknown reused unit")
    require(0<max_workers<=MAX_WORKERS and 0<reserve<=budget<=MAX_SECONDS,"unsafe budget")
    cap=budget-reserve
    workers=[]
    selected=[]
    blocked=[]
    # Pack stable complete units; one emulator per worker and homogeneous
    # guest per bin. Separate stages only as labels; all selected jobs run
    # concurrently without dependency barriers between independent evidence.
    repair=set(repair or ())
    require(repair<=set(u["key"] for u in full),"unknown repair unit")
    pending=sorted((u for u in full if u["key"] not in verified),key=lambda u:(u["key"] not in repair,prioritize(u,lookup)))
    # Reserve one feasible unit per stage/guest before filling bins, so
    # a priority TV backlog cannot starve phone, breadth or stress.
    seeds={}
    for u in pending:
        if u["seconds"]+WORKER_SETUP_SECONDS>cap:continue
        k=(u["stage"],u["profile"])
        old=seeds.get(k)
        if old is None or (old["key"] not in repair and u["stage"]=="breadth" and lookup[u["jobs"][0]]["quality"]=="mixed"
            and lookup[old["jobs"][0]]["quality"]!="mixed"):seeds[k]=u
    first=list(seeds.values())
    seedkeys={u["key"] for u in first}
    for u in first+[u for u in pending if u["key"] not in seedkeys]:
        if u["key"] in verified:continue
        if u["seconds"]+WORKER_SETUP_SECONDS>cap:
            blocked.append(u["key"]);continue
        compatible=[w for w in workers if w["profile_id"]==u["profile"] and w["stage"]==u["stage"] and
                    w["seconds"]+u["seconds"]<=cap]
        if compatible:w=min(compatible,key=lambda w:w["seconds"])
        elif len(workers)<max_workers:
            first=lookup[u["jobs"][0]]
            w={k:first[k] for k in ("profile_id","api","target","arch","device","ram")}
            w.update(id=f'{u["profile"]}-tranche-{len(workers):02}',stage=u["stage"],
                seconds=WORKER_SETUP_SECONDS,jobs=[],unit_keys=[])
            workers.append(w)
        else:continue
        w["seconds"]+=u["seconds"];w["jobs"].extend(u["jobs"]);w["unit_keys"].append(u["key"])
        selected.append(u["key"])
    state={}
    for u in full:
        status=("REUSED_COMPLETE_UNIT" if u["key"] in verified else "SELECTED_FRESH" if u["key"] in selected else
                "BLOCKED_UNIT_EXCEEDS_BUDGET" if u["key"] in blocked else "DEFERRED_BUDGET")
        state[u["key"]]=dict(status=status,jobs=u["jobs"],stage=u["stage"],profile=u["profile"],
            cases=sum(len(rust.cases(lookup[j])) for j in u["jobs"]),
            observations=len(u["session"]["windows"]) if "session" in u else sum(len(rust.cases(lookup[j])) for j in u["jobs"]),
            measurement_seconds=measurement_seconds(u,lookup),estimated_seconds=u["seconds"])
    counts=collections.defaultdict(lambda:dict(units=0,cases=0,observations=0,measurement_seconds=0,estimated_seconds=0))
    for x in state.values():
        n=counts[x["status"]];n["units"]+=1
        for k in ("cases","observations","measurement_seconds","estimated_seconds"):n[k]+=x[k]
    matrices={s:{"include":[w for w in workers if w["stage"]==s]} for s in campaign.STAGES}
    return dict(schema=1,units=state,counts=dict(counts),matrices=matrices,
        assumptions=dict(max_workers=max_workers,setup_seconds=WORKER_SETUP_SECONDS,
            reserve_seconds=reserve,limit_seconds=budget,estimated_critical_seconds=reserve+max([w["seconds"] for w in workers],default=0),
            qualification="ESTIMATE_NOT_QUEUE_OR_RUNNER_SLA"),
        selected=selected,reused=sorted(verified),outstanding=sorted(set(state)-set(selected)-set(verified)),
        complete_evidence=False)

def matching_units(full_units,old_units):
    full={u["key"]:u for u in full_units}
    return [(full[u["key"]],u) for u in old_units if u["key"] in full]

def old_worker_jobs(selection,worker,stage):
    if selection.get("schema") in (5,6):
        matches=[w for w in selection["schedule"]["matrices"][stage]["include"] if w["id"]==worker]
    else:
        matches=[w for w in campaign.chunks([j for j in selection["jobs"] if campaign.stage(j)==stage])["include"] if w["id"]==worker]
    require(len(matches)==1,"unknown old worker")
    return set(matches[0]["jobs"])

def selection_units(selection):
    if selection.get("schema")==6:
        return units(selection["jobs"])
    if selection.get("schema")==5:
        # Use the full canonical session packing, not a recomputed subset.
        full=units(campaign.extended_inventory())
        ids={j["id"] for j in selection["jobs"]}
        chosen=[u for u in full if set(u["jobs"])<=ids]
        require({j for u in chosen for j in u["jobs"]}==ids,"old selection split complete unit")
        return chosen
    return units(selection["jobs"])

def verify_selection(selection,source,bundle,apks):
    require(selection["source"]==source and selection["bundle"]==bundle and selection["apks"]==apks,"prior APK/source identity differs")
    require(selection["variants"]==rust.ALL_VARIANTS and selection["duration_protocol"]==(rust.FOCUS_PROTOCOL if selection.get("schema")==6 else "short-v1"),"prior renderer/protocol drift")
    if selection["schema"]==6:
        require(selection["mode"]==MODE and selection["focus"]==focus.FOCUS and
            selection["jobs"]==focus.inventory(selection["covered"]) and
            selection["schedule"]==focus.schedule(selection["jobs"]),"focused decision inventory changed")
    elif selection["schema"]==4:
        require(selection["jobs"]==campaign.inventory(selection["mode"]),"prior full inventory changed")
    else:
        require(selection["schema"]==5 and selection["mode"]==MODE,"unknown prior plan schema")
        full={j["id"]:j for j in campaign.extended_inventory()}
        require(len(selection["jobs"])==len({j["id"] for j in selection["jobs"]}) and
            all(full.get(j["id"])==j for j in selection["jobs"]),"prior tranche inventory changed")
    expected=[u["session"] for u in selection_units(selection) if "session" in u]
    require(selection["continuous_sessions"]==expected,"prior session inventory drift")
    require(selection["planned_cases"]==sum(len(rust.cases(j)) for j in selection["jobs"]),"prior case count drift")
    return selection

def source_admission_key(job):
    return (job["profile_id"],job["quality"],job["fps"],job["feeds"],job.get("trace_schema",1))

def admission_rows(rows):
    result={}
    for r in rows:
        if r.get("status")==continuous.CAPABILITY_STATUS:
            require(r.get("measurement_protocol")=="SOURCE_ADMISSION_ONLY" and r["job"]["quality"]=="mixed",
                "invalid source admission row")
            k=source_admission_key(r["job"])
            if k in result:
                require(result[k]["capability"]==r["capability"],"inconsistent source admission evidence")
            else:result[k]=r
    require(not any(r.get("status")=="PASS" and source_admission_key(r["job"]) in result for r in rows),
            "source admission contradicts successful playback")
    return result

def source_disposition(row,job,case):
    require(source_admission_key(row["job"])==source_admission_key(job) and
        row["status"]==continuous.CAPABILITY_STATUS,"nonmatching source capability")
    return dict(row,job=job,case=case,evidence_key=evidence.case_key(job,case),
        original_job=row.get("original_job",row["job"]),original_case=row.get("original_case",row["case"]),
        evidence_disposition="REUSED_SOURCE_ADMISSION_NOT_MEASUREMENT")

def complete_unit_rows(unit,rows,lookup):
    expected={(jid,c["id"]) for jid in unit["jobs"] for c in rust.cases(lookup[jid])}
    measured=[r for r in rows if r["job"]["id"] in unit["jobs"]]
    actual={(r["job"]["id"],r["case"]["id"]) for r in measured}
    if len(measured)!=len(expected) or actual!=expected or not all(r["status"] in continuous.COMPLETE_STATUSES for r in measured):
        return []
    return measured

def prior_measurement_identity(record,source,bundle,apks):
    from plan_i_reuse import PRIOR_HARNESS_EPOCHS
    if "measurement_identity" not in record:return dict(source=source,bundle=bundle,apks=apks)
    epoch=PRIOR_HARNESS_EPOCHS.get(record["run"])
    require(epoch is not None and record["source"]==epoch["tooling"] and
        record["measurement_identity"]==epoch["identity"] and
        record["measurement_qualification"]==epoch["qualification"],"unknown prior harness revision")
    return record["measurement_identity"]

def verify_prior_selection(selection,record,source,bundle,apks):
    identity=prior_measurement_identity(record,source,bundle,apks)
    if "measurement_identity" in record:
        require(selection["tooling"]==record["source"],"original tooling mismatch")
    return verify_selection(selection,**identity)

def recover(repo,reuse,source,bundle,apks,full_units,out):
    """Recover raw complete units across worker repacking. Revalidate original
    job/selection/artifact, raw seals and every case. Preserve original ID.
    Pilot comparisons that do not equal a full unit remain supplemental.
    """
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    accepted={};supplemental=[];rejected=[];selections={};repair=set()
    full_lookup={j["id"]:j for j in campaign.extended_inventory()}
    for u in full_units:require(set(u["jobs"])<=set(full_lookup),"unknown full group")
    records=[(name,r) for name,rs in reuse.get("workers",{}).items() if name.startswith("plan-i-v2-worker-") for r in rs]
    # Only fresh green execution is accepted here. Copied/reused workers
    # are not independent runs; their original archives are considered first.
    full_keys={u["key"] for u in full_units}
    for name,record in sorted(records,key=lambda x:("measurement_identity" in x[1],-x[1]["build"],x[0])):
        run=record["run"]
        try:
            if run not in selections:
                catalog=ci.artifact_catalog(ci.list_all(repo,run,"artifacts"))
                a=catalog["plan-i-v2-selection"]
                dest=out/("selection-"+str(run))
                ci.download(repo,a,dest)
                if "measurement_identity" in record:
                    from plan_i_reuse import PRIOR_HARNESS_EPOCHS
                    require(all(a[k]==v for k,v in PRIOR_HARNESS_EPOCHS[run]["selection"].items()),"original selection artifact mismatch")
                selection=verify_prior_selection(ci.read(dest/"selection.json"),record,source,bundle,apks)
                selections[run]=(selection,a)
            selection,sel_artifact=selections[run]
            identity=prior_measurement_identity(record,source,bundle,apks)
            require(all(selection[k]==v for k,v in identity.items()),"mixed prior run identities")
            stage,worker=name.removeprefix("plan-i-v2-worker-").split("-",1)
            jobs=old_worker_jobs(selection,worker,stage)
            old_units=[u for u in selection_units(selection) if set(u["jobs"])<=jobs]
            require({j for u in old_units for j in u["jobs"]}==jobs,"prior worker split session")
            matched=[(a,b) for a,b in matching_units(full_units,old_units) if a["key"] not in accepted]
            if not matched and selection["mode"]!="campaign-pilot":
                old_lookup={j["id"]:j for j in selection["jobs"]}
                potential={source_admission_key(old_lookup[j]) for j in jobs if old_lookup[j]["quality"]=="mixed"}
                if not any(u["key"] not in accepted and source_admission_key(full_lookup[u["jobs"][0]]) in potential for u in full_units):continue
            actual=ci.api(f"repos/{repo}/actions/artifacts/{record['artifact']['id']}")
            require(all(actual[k]==v for k,v in record["artifact"].items()),"prior worker archive changed")
            root=out/("worker-"+str(actual["id"]));folder=root/name
            ci.download(repo,actual,folder)
            require(not (folder/"reuse-origin.json").exists(),"copied worker must use original evidence")
            old_jobs=[j for j in selection["jobs"] if j["id"] in jobs]
            rows,errors,_=campaign.collect_results(root,selection,old_jobs,{name:record})
            require(not errors and len(rows)==sum(len(rust.cases(j)) for j in old_jobs),"prior worker structural validation failed")
            old_lookup={j["id"]:j for j in old_jobs}
            complete_rows=[]
            for prior in old_units:
                measured=complete_unit_rows(prior,rows,old_lookup)
                if measured:complete_rows.extend(measured)
                elif record.get("conclusion")=="failure" and prior["key"] in full_keys:repair.add(prior["key"])
            if record.get("conclusion","success")=="success":
                require(len(complete_rows)==len(rows),"green worker has incomplete raw unit")
            for current,prior in matched:
                if not complete_unit_rows(prior,complete_rows,old_lookup):continue
                accepted[current["key"]]=dict(record=record,selection_artifact={k:sel_artifact[k] for k in ("id","name","digest","size_in_bytes")},
                    old_jobs=prior["jobs"],new_jobs=current["jobs"],folder=str(folder.relative_to(out)),selection=str((out/("selection-"+str(run))/"selection.json").relative_to(out)))
            # Source-only negatives from the old test epoch stay valid for
            # their ORIGINAL units; do not infer unexecuted new-APK cases.
            negative=admission_rows(complete_rows) if "measurement_identity" not in record else {}
            for current in full_units:
                if current["key"] in accepted or "session" not in current:continue
                k=source_admission_key(full_lookup[current["jobs"][0]])
                if k not in negative:continue
                r=negative[k]
                accepted[current["key"]]=dict(record=record,selection_artifact={k:sel_artifact[k] for k in ("id","name","digest","size_in_bytes")},
                    source_admission=True,old_jobs=[r["job"]["id"]],new_jobs=current["jobs"],
                    folder=str(folder.relative_to(out)),selection=str((out/("selection-"+str(run))/"selection.json").relative_to(out)))
            if selection["mode"]=="campaign-pilot":
                supplemental.append(dict(record=record,folder=str(folder.relative_to(out)),selection=str((out/("selection-"+str(run))/"selection.json").relative_to(out)),
                    old_jobs=sorted(jobs),qualification="SAME_APK_PILOT_NOT_REPLACEMENT_FOR_LARGER_MATCHED_SESSION"))
        except (ValueError,KeyError,OSError,TypeError,StopIteration,RuntimeError,__import__("subprocess").SubprocessError) as exc:
            rejected.append(dict(record=record,reason=str(exc)[:500]))
    return dict(accepted=accepted,supplemental=supplemental,rejected=rejected,
        repair=sorted(repair-set(accepted)))

def prepare(source,bundle,out,reuse_manifest,prior_out):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    apks=ci.actual_apks();bundle=rust.digest(bundle)
    reuse=ci.read(reuse_manifest);tooling=os.environ["GITHUB_SHA"]
    require(reuse["tooling"]==tooling,"wrong reuse manifest")
    prior_root=Path(prior_out);prior_root.mkdir(parents=True,exist_ok=True)
    baseline,covered=focus.load_base(os.environ["GITHUB_REPOSITORY"],prior_root/"original-report")
    full=focus.inventory(covered);schedule=focus.schedule(full)
    prior=dict(accepted={},supplemental=[],rejected=[],repair=[],original_report=focus.BASE_ARTIFACT,
        original_summary_sha256=rust.digest(prior_root/"original-report"/"summary.json"))
    plan=dict(schema=6,mode=MODE,focus=focus.FOCUS,covered=covered,tooling=tooling,source=source,
        bundle=bundle,apks=apks,jobs=full,variants=rust.ALL_VARIANTS,
        continuous_sessions=[u["session"] for u in units(full)],duration_protocol=rust.FOCUS_PROTOCOL,
        planned_cases=sum(len(rust.cases(j)) for j in full),schedule=schedule,prior=prior,
        reused_job_provenance=reuse["selected"],qualification="FOUR_FEED_DECISION_NOT_EXHAUSTIVE",
        deferred_regression_gates=["physical-device acceptance","finalist stress if needed"],
        physical="NOT_ESTABLISHED",apk_publication=False)
    ci.dump(out/"selection.json",plan);ci.dump(out/"residual-ledger.json",schedule)
    ci.dump(prior_root/"prior-index.json",prior)
    with open(os.environ["GITHUB_OUTPUT"],"a") as f:
        for stage,matrix in schedule["matrices"].items():
            f.write(stage+"="+json.dumps(matrix,separators=(",",":"))+"\n")
            f.write("has_"+stage+"="+str(bool(matrix["include"])).lower()+"\n")
    print(json.dumps(schedule["counts"],sort_keys=True))

def read_plan(path,source,bundle=None):
    p=ci.read(path)
    verify_selection(p,source,p["bundle"],p["apks"])
    if p.get("schema")==6:
        if bundle is not None:require(p["bundle"]==rust.digest(bundle) and p["apks"]==ci.actual_apks(),"focused APK changed")
        return p
    full=campaign.extended_inventory()
    a=p["schedule"]["assumptions"]
    require(p["schedule"]==make_schedule(full,p["prior"]["accepted"],max_workers=a["max_workers"],
        budget=a["limit_seconds"],reserve=a["reserve_seconds"],repair=p["prior"].get("repair",[])),"tranche scheduling identity changed")
    selected={j for k in p["schedule"]["selected"] for j in p["schedule"]["units"][k]["jobs"]}
    require(p["jobs"]==[j for j in full if j["id"] in selected],"tranche selected inventory changed")
    if bundle is not None:require(p["bundle"]==rust.digest(bundle) and p["apks"]==ci.actual_apks(),"tranche APK changed")
    return p

def run(selection,worker,stage,out,source,bundle):
    p=read_plan(selection,source,bundle)
    w=next(w for w in p["schedule"]["matrices"][stage]["include"] if w["id"]==worker)
    lookup={j["id"]:j for j in p["jobs"]};assigned=set(w["jobs"])
    sessions=[s for s in p["continuous_sessions"] if set(s["jobs"])<=assigned]
    grouped={j for s in sessions for j in s["jobs"]}
    require(grouped=={j for j in assigned if continuous.eligible(lookup[j])},"tranche worker split session")
    continuous.install()
    passed=True
    for session in sessions:
        try:continuous.run_session(session,lookup,out,source,bundle,p["apks"])
        except Exception as exc:
            print("CONTINUOUS FAILED",session["id"],str(exc),flush=True);passed=False
            if rust.emulator_gone():return False
    for jid in w["jobs"]:
        if jid not in grouped:
            passed=rust.run_job(lookup[jid],Path(out)/("rust-feed-"+jid),source,bundle,prepared=True,reset_packages=True) and passed
    return passed

def report(raw,selection,source,out,prior_root,historical_root=None,functional_root=None):
    p=read_plan(selection,source);out=Path(out);out.mkdir(parents=True,exist_ok=True)
    full=p["jobs"] if p.get("schema")==6 else campaign.extended_inventory()
    lookup={j["id"]:j for j in full};full_units={u["key"]:u for u in units(full)}
    prior_root=Path(prior_root)
    require(ci.read(prior_root/"prior-index.json")==p["prior"],"prior index changed")
    current_origins={};provenance_errors=[];bad_workers=set();failed_workers=set()
    assigned={jid:"plan-i-v2-worker-"+stage+"-"+worker["id"]
              for stage,matrix in p["schedule"]["matrices"].items()
              for worker in matrix["include"] for jid in worker["jobs"]}
    require(set(assigned)=={j["id"] for j in p["jobs"]},"worker assignment mismatch")
    for path in Path(raw).glob("*/rust-feed-*/shard.json"):
        try:
            jid=ci.read(path)["job"]["id"]
            require(assigned.get(jid)==path.parent.parent.name,"wrong worker artifact for "+jid)
        except (ValueError,KeyError,OSError,TypeError) as exc:
            bad_workers.add(path.parent.parent.name);provenance_errors.append(str(exc))
    if os.environ.get("GITHUB_RUN_ID") and os.environ.get("GH_TOKEN"):
        run=int(os.environ["GITHUB_RUN_ID"]);repo=os.environ["GITHUB_REPOSITORY"]
        artifacts=ci.artifact_catalog(ci.list_all(repo,run,"artifacts"))
        jobs=ci.list_all(repo,run,"jobs")
        for stage,matrix in p["schedule"]["matrices"].items():
            for worker in matrix["include"]:
                name="plan-i-v2-worker-"+stage+"-"+worker["id"]
                matches=[j for j in jobs if j["name"]=="Plan I "+stage+" "+worker["id"]]
                if len(matches)!=1 or name not in artifacts or matches[0]["status"]!="completed" or matches[0]["conclusion"] not in ("success","failure"):
                    bad_workers.add(name)
                    provenance_errors.append("missing or unqualified worker: "+name)
                else:
                    a=artifacts[name];j=matches[0]
                    if j["conclusion"]=="failure":
                        failed_workers.add(name)
                        provenance_errors.append("failed worker (complete raw units retained): "+name)
                    current_origins[name]=dict(run=run,attempt=int(os.environ["GITHUB_RUN_ATTEMPT"]),
                        job=j["id"],source=source,tooling=p["tooling"],conclusion=j["conclusion"],
                        artifact={k:a[k] for k in ("id","name","digest","size_in_bytes")})
    fresh,errors,_=campaign.collect_results(raw,p,p["jobs"],current_origins)
    # A complete unit is independently sealed, even within a failed job.
    # If any structural parse error exists, conservatively retain no partial
    # worker as qualified; never qualify an incomplete matched session.
    partial_good=set()
    if not errors:
        for u in selection_units(p):
            worker=assigned[u["jobs"][0]]
            if worker in failed_workers and worker not in bad_workers and complete_unit_rows(u,fresh,lookup):
                partial_good.update(u["jobs"])
    errors.extend(provenance_errors)
    for r in fresh:
        worker=assigned.get(r["job"]["id"])
        if worker in bad_workers or (worker in failed_workers and r["job"]["id"] not in partial_good):
            r["raw_status"]=r["status"];r["status"]="UNQUALIFIED_WORKER"
            r["activation"]="NOT_QUALIFIED"
    if not p["jobs"] and p["schedule"]["outstanding"]:
        errors.append("No complete fresh unit fits remaining run budget")
    if not p["jobs"] and list(Path(raw).glob("*/rust-feed-*/shard.json")):
        errors.append("unexpected raw results for empty tranche")
    for r in fresh:
        r["evidence_disposition"]="FRESH_COMPLETE_UNIT_FROM_FAILED_WORKER" if r["job"]["id"] in partial_good else "FRESH_TRANCHE"
        r["measurement_identity"]=dict(source=source,bundle=p["bundle"],apks=p["apks"])
    reused=[];supplemental=[];cache={};old_plans={}
    for k,item in p["prior"]["accepted"].items():
        try:
            record=item["record"]
            selection_key=(item["selection"],evidence.seal(prior_measurement_identity(record,source,p["bundle"],p["apks"])))
            if selection_key not in old_plans:
                old_plans[selection_key]=verify_prior_selection(ci.read(prior_root/item["selection"]),record,source,p["bundle"],p["apks"])
            old=old_plans[selection_key]
            folder=prior_root/item["folder"]
            # Reparse full original worker; reuse only the canonical complete
            # subset. Never mutate or rewrite original seals/raw observation IDs.
            cachekey=str(folder)
            if cachekey not in cache:
                stage,worker=record["artifact"]["name"].removeprefix("plan-i-v2-worker-").split("-",1)
                old_ids=old_worker_jobs(old,worker,stage)
                old_jobs=[j for j in old["jobs"] if j["id"] in old_ids]
                rows,err,_=campaign.collect_results(folder.parent,old,old_jobs,{folder.name:record})
                require(not err and len(rows)==sum(len(rust.cases(j)) for j in old_jobs),"reused worker structure invalid")
                old_lookup={j["id"]:j for j in old_jobs}
                complete=[r for u in selection_units(old) if set(u["jobs"])<=old_ids
                    for r in complete_unit_rows(u,rows,old_lookup)]
                if record.get("conclusion","success")=="success":
                    require(len(complete)==len(rows),"green reused worker incomplete")
                cache[cachekey]=complete
            old_lookup={j["id"]:j for j in old["jobs"]}
            if item.get("source_admission"):
                require(k in full_units and full_units[k]["jobs"]==item["new_jobs"] and "session" in full_units[k],
                        "invalid source admission target")
                origins=admission_rows([r for r in cache[cachekey] if r["job"]["id"] in item["old_jobs"]])
                for nid in item["new_jobs"]:
                    target=lookup[nid]
                    r=origins[source_admission_key(target)]
                    reused.extend(source_disposition(r,target,c) for c in rust.cases(target))
                continue
            require(any(u["key"]==k and u["jobs"]==item["old_jobs"] for u in selection_units(old)),"reused unit identity changed")
            require(k in full_units and full_units[k]["jobs"]==item["new_jobs"],"target unit identity changed")
            for oid,nid in zip(item["old_jobs"],item["new_jobs"]):
                require(evidence.group_key(old_lookup[oid])==evidence.group_key(lookup[nid]),"group mismatch")
                rows=[r for r in cache[cachekey] if r["job"]["id"]==oid]
                require(len(rows)==len(rust.cases(lookup[nid])),"reused group incomplete")
                for r in rows:
                    disposition=("REUSED_ORIGINAL_HARNESS_UNIT" if "measurement_identity" in record else "REUSED_COMPLETE_UNIT")
                    identity=prior_measurement_identity(record,source,p["bundle"],p["apks"])
                    reused.append(dict(r,job=lookup[nid],original_job=r["job"],origin=record,
                        original_observation_origin=r["origin"],measurement_identity=identity,
                        evidence_disposition=disposition))
        except (ValueError,KeyError,OSError,TypeError,StopIteration) as exc:errors.append("reuse "+k+": "+str(exc))
    for item in p["prior"]["supplemental"]:
        try:
            old=verify_selection(ci.read(prior_root/item["selection"]),source,p["bundle"],p["apks"])
            folder=prior_root/item["folder"]
            rows,err,_=campaign.collect_results(folder.parent,old,[j for j in old["jobs"] if j["id"] in item["old_jobs"]],{folder.name:item["record"]})
            require(not err and all(r["status"] in continuous.COMPLETE_STATUSES for r in rows),"supplemental pilot invalid")
            supplemental.extend(dict(r,origin=item["record"],evidence_disposition="PILOT_SUPPLEMENTAL") for r in rows)
        except (ValueError,KeyError,OSError,TypeError) as exc:errors.append("pilot: "+str(exc))
    combined=fresh+reused
    # If a real admission probe rejects the exact source before playback,
    # every other renderer is blocked by that same source gate. Resolve those
    # logical cases immediately rather than launch redundant emulators.
    current_identity=dict(source=source,bundle=p["bundle"],apks=p["apks"])
    negatives=admission_rows([r for r in combined if r.get("measurement_identity",current_identity)==current_identity])
    actual={(r["job"]["id"],r["case"]["id"]) for r in combined}
    capability_dispositions=[]
    for j in full:
        k=source_admission_key(j)
        if j["kind"]!="screen" or k not in negatives:continue
        for c in rust.cases(j):
            if (j["id"],c["id"]) not in actual:
                capability_dispositions.append(source_disposition(negatives[k],j,c))
    combined.extend(capability_dispositions)
    key=lambda r:(r["job"]["id"],r["case"]["id"])
    require(len({key(r) for r in combined})==len(combined),"duplicate combined logical references")
    known={key(r):r for r in combined}
    ledger=[dict(job=j["id"],case=c["id"],key=evidence.case_key(j,c),
        status=known.get((j["id"],c["id"]),{}).get("status","DEFERRED_OR_MISSING"),
        disposition=known.get((j["id"],c["id"]),{}).get("evidence_disposition","OUTSTANDING"),
        observation=known.get((j["id"],c["id"]),{}).get("observation_key")) for j in full for c in rust.cases(j)]
    summary=dict(mode=MODE,source=source,tooling=p["tooling"],apks=p["apks"],bundle=p["bundle"],
        schedule=p["schedule"],counts=dict(collections.Counter(r["status"] for r in ledger)),
        fresh_counts=dict(collections.Counter(r["status"] for r in fresh)),reused_cases=len(reused),
        unique_observations=len({r["observation_key"] for r in combined if r["status"]=="PASS"}),
        supplemental_pilot_cases=len(supplemental),supplemental_pilot_unique_observations=len({r["observation_key"] for r in supplemental}),
        planned_full=len(ledger),planned_fresh=p["planned_cases"],coverage_ledger=ledger,
        results=combined,supplemental_pilot=supplemental,errors=errors,requirements=requirements.ledger(combined),
        deferred_regression_gates=p["deferred_regression_gates"],physical="NOT_ESTABLISHED",architecture_decision="NOT_READY",
        apk_publication=False,full_evidence_complete=False)
    summary.update(evidence.comparison_report(full,combined,campaign.HISTORICAL))
    if functional_root is not None:
        proof=functional.verify(functional_root,source,p["bundle"],p["apks"],("g0critical",))
        if os.environ.get("GITHUB_RUN_ID") and os.environ.get("GH_TOKEN"):
            try:
                original=p["reused_job_provenance"].get("apk")
                unit_run=original["run"] if original else int(os.environ["GITHUB_RUN_ID"])
                classes=functional.recover_units(os.environ["GITHUB_REPOSITORY"],unit_run,source)
                proof["unit_evidence_status"]="EXACT_XML_RECOVERED"
                for name,records in classes.items():proof["classes"].setdefault(name,[]).extend(records)
            except (ValueError,KeyError,OSError,TypeError,SyntaxError,subprocess.SubprocessError) as exc:
                proof["unit_evidence_status"]="NOT_RECOVERED: "+str(exc)[:300]
        summary["functional_evidence"]=proof
        summary["requirements"]=requirements.ledger(combined,functional=proof["classes"])
        if not proof["complete"]:errors.extend("functional "+str(e) for e in proof["errors"])
    else:summary["functional_evidence"]=dict(complete=False,status="NOT_RECOVERED")
    if historical_root is not None and (Path(historical_root)/"historical-index.json").is_file():
        h=ci.read(Path(historical_root)/"historical-index.json")
        require(h["schema"]==1 and h["historical_metrics_only"] is True,"invalid historical ledger")
        summary["historical_evidence"]=h
    else:
        summary["historical_evidence"]=dict(status="NOT_RECOVERED",historical_metrics_only=True)

    import csv
    with (out/"coverage.csv").open("w",newline="") as f:
        writer=csv.DictWriter(f,fieldnames=("job","case","key","status","disposition","observation"))
        writer.writeheader();writer.writerows(ledger)
    with (out/"requirements.csv").open("w",newline="") as f:
        cols=("requirement","source_status","benchmark_status","functional_status","physical_status","remaining","rollback","acceptance")
        writer=csv.DictWriter(f,fieldnames=cols)
        writer.writeheader()
        for name,row in summary["requirements"].items():
            writer.writerow(dict(requirement=name,**{k:row[k] for k in cols[1:]}))
    summary["fixture_limits"]=[dict(quality="fhd1088",feeds=8,status="UNSUPPORTED_FIXTURE",reason="Only four validated FHD assets; eight 1920x1088 coded sources also exceed the current 4096x2176 atlas area. No duplicate or SD substitutes.")]
    summary["full_evidence_complete"]=bool(ledger) and not errors and all(r["status"] in continuous.COMPLETE_STATUSES for r in ledger)
    summary["remaining_cases"]=sum(r["status"] not in continuous.COMPLETE_STATUSES for r in ledger)
    summary["unsupported_capability_cases"]=sum(r["status"]==continuous.CAPABILITY_STATUS for r in ledger)
    summary["derived_source_admission_dispositions"]=len(capability_dispositions)
    summary["unique_admission_proofs"]=len({r["observation_key"] for r in combined if r["status"]==continuous.CAPABILITY_STATUS})
    summary["all_cases_measured"]=bool(ledger) and not errors and all(r["status"]=="PASS" for r in ledger)
    summary["prior_harness_reused_cases"]=sum(r["evidence_disposition"]=="REUSED_ORIGINAL_HARNESS_UNIT" for r in reused)
    summary["same_apk_reused_cases"]=len(reused)-summary["prior_harness_reused_cases"]
    summary["fresh_complete_cases_from_failed_workers"]=sum(r["evidence_disposition"]=="FRESH_COMPLETE_UNIT_FROM_FAILED_WORKER" for r in fresh)
    summary["all_cases_current_apk"]=summary["full_evidence_complete"] and not summary["prior_harness_reused_cases"]
    summary["measurement_identity_qualification"]="ORIGINAL_ATOMIC_COMPARISONS_ONLY_NO_CROSS_APK_PAIRING"
    summary["activation_counts"]=dict(collections.Counter(r.get("activation","NOT_EXECUTED") for r in combined))
    summary["decision_gate"]="PHYSICAL_AND_FUNCTIONAL_ACCEPTANCE_REQUIRED"
    if p.get("schema")==6:
        baseline_path=prior_root/"original-report"/"summary.json"
        require(rust.digest(baseline_path)==p["prior"]["original_summary_sha256"],"original report bytes changed")
        baseline=ci.read(baseline_path)
        require(focus.coverage(baseline)==p["covered"],"original coverage changed")
        summary["historical_evidence"]=baseline["historical_evidence"]
        summary["original_report_identity"]=focus.BASE_ARTIFACT
        decision=focus.analyse(baseline,combined,p["covered"])
        summary["focused_decision"]=decision
        summary["architecture_decision"]="ENGINEERING_SHORTLIST_READY" if not decision["outstanding"] else "PARTIAL_ENGINEERING_SHORTLIST"
        summary["retired_exhaustive_inventory"]=12298
        summary["focus_coverage"]=dict(total=decision["total_configurations"],prior=decision["prior_configurations"],
            new=decision["new_configurations"],outstanding=len(decision["outstanding"]))
        ci.dump(out/"four-feed-decision.json",decision)
        shutil.copyfile(prior_root/"original-report"/"summary.json",out/"original-1026-summary.json")
    ci.dump(out/"summary.json",summary)
    print(json.dumps({k:summary[k] for k in ("planned_full","planned_fresh","fresh_counts","reused_cases","counts","errors")}))
    return not errors and len(fresh)==p["planned_cases"] and all(r["status"] in continuous.COMPLETE_STATUSES for r in fresh)

def main():
    cmd,*args=sys.argv[1:]
    if cmd=="prepare":prepare(*args)
    elif cmd=="run":sys.exit(0 if run(*args) else 1)
    elif cmd=="report":sys.exit(0 if report(*args) else 1)
    elif cmd=="estimate":
        result=make_schedule(campaign.extended_inventory())
        print(json.dumps({k:result[k] for k in ("counts","assumptions")},indent=2))
    else:raise ValueError(cmd)
if __name__=="__main__":main()
