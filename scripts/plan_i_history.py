"""Immutable historical evidence ledger, independent of new APK qualification.

1015–1018 canonical reports and 1019 green matched raw groups remain historical
longer/dual-rate evidence. A successful reparse does not manufacture new HUD
trace fields or allow cross-APK pairing. Every unavailable archive is explicit.
"""
from pathlib import Path
import collections
import json
import re
import subprocess
import shutil
import plan_i
import ci_resume as ci
import rust_feed_benchmark as rust

STAGE_RUN=47020821406
STAGE_TOOLING="18e4e34ab9c648b5bdc32da8762429553884684c"
STAGE_SELECTION=15679081004
PILOT_RUN=47034059187
PILOT_SOURCE="bde0548f2e4c7fcf2b25de7301df731d4d10cf63"
PILOT_SELECTION=15686207377
PILOT_BUNDLE="cda7a9fb302f03f9518ee1983a683f38db9303775d99df95a21280c5c5727230"
PILOT_APKS={"debug":"9455cd2b3611193ff130292e2d633b4c286d2da41e7062b22ca99cc62c231a41",
    "tests":"faed62d8b33b773d2d519fc4ea92116dc0b7d91da585633549d10c20777948e4",
    "benchmark":"6d7b668e11b38d67f19c7ab0c962edb0f1a6fe985e0fdf02c73f730ab01a0489"}
require=rust.require

def historical_row(row,origin):
    j=row["job"];case=row["case"]
    return dict(source=plan_i.SOURCE,apks=plan_i.APKS,bundle=plan_i.BUNDLE,
        job=j,case=case,status=row["status"],activation=row.get("activation"),
        activation_issues=row.get("activation_issues",[]),fixtureSha256=row.get("fixtureSha256"),
        route=row.get("route"),hardwareProof=row.get("hardwareProof"),
        metrics=row.get("metrics",{}),publication_qualification=rust.publication_label(row),
        observation_id=f'{origin["artifact"]["id"]}:{j["id"]}:{case["id"]}',
        origin=origin,measurement_protocol="HISTORICAL_DUAL_RATE",
        qualification="HISTORICAL_DISTINCT_APK_NOT_NEW_METRICS",physical="NOT_ESTABLISHED")

def validate_stage_group(folder,job):
    d=ci.read(folder/"shard.json")
    require(d["job"]==job and d["source"]==plan_i.SOURCE and d["bundle"]==plan_i.BUNDLE
        and d["apks"]==plan_i.APKS and d["emulator"] is True,"stage measured identity drift")
    require(d["guest"]==rust.validate_guest(folder,job["profile_id"]),"stage guest drift")
    cases=rust.cases(job)
    require(d["expected"]==cases and len(d["records"])==len(cases),"incomplete historical matched group")
    rows=[]
    for case,record in zip(cases,d["records"]):
        require(record["case"]==case and record["status"]=="PASS","historical failed case")
        require(record["raw"]=={ext:rust.digest(folder/(case["id"]+"."+ext)) for ext in ("txt","log")},"historical raw digest mismatch")
        data=rust.parse_case(folder,job,case)
        require(all(record[k]==v for k,v in data.items()),"historical sealed measurement mismatch")
        rows.append(dict(job=job,case=case,**data))
    return rows

def artifact_record(a):return {k:a[k] for k in ("id","name","digest","size_in_bytes")}

def recover_pilot(repo,out):
    import plan_i_campaign as campaign
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    rows=[];rejected=[]
    run=ci.api(f"repos/{repo}/actions/runs/{PILOT_RUN}")
    require(run["head_sha"]==PILOT_SOURCE and run["conclusion"]=="success","wrong pilot run")
    artifacts=ci.artifact_catalog(ci.list_all(repo,PILOT_RUN,"artifacts"))
    jobs=ci.list_all(repo,PILOT_RUN,"jobs")
    sel=artifacts["plan-i-v2-selection"]
    require(sel["id"]==PILOT_SELECTION,"pilot selection identity")
    ci.download(repo,sel,out/"selection")
    plan=campaign.read_plan(out/"selection"/"selection.json",PILOT_SOURCE)
    require(plan["mode"]=="campaign-pilot" and plan["apks"]==PILOT_APKS and plan["bundle"]==PILOT_BUNDLE,"pilot measured identity")
    for stage in campaign.STAGES:
        subset=[j for j in plan["jobs"] if campaign.stage(j)==stage]
        for worker in campaign.chunks(subset)["include"]:
            name="plan-i-v2-worker-"+stage+"-"+worker["id"]
            good=[j for j in jobs if j["name"]=="Plan I "+stage+" "+worker["id"] and j["conclusion"]=="success" and j["status"]=="completed"]
            try:
                require(len(good)==1 and name in artifacts,"pilot worker not green")
                a=artifacts[name];origin=dict(run=PILOT_RUN,attempt=run["run_attempt"],source=PILOT_SOURCE,job=good[0]["id"],
                    artifact=artifact_record(a),selection=artifact_record(sel))
                parent=out/worker["id"];ci.download(repo,a,parent/name)
                parsed,errors,_=campaign.collect_results(parent,plan,[j for j in subset if j["id"] in worker["jobs"]],{name:origin})
                require(not errors and all(r["status"]=="PASS" for r in parsed),"pilot raw validation failed")
                rows.extend(dict(r,source=PILOT_SOURCE,apks=PILOT_APKS,bundle=PILOT_BUNDLE,origin=origin,
                    evidence_disposition="PILOT_HISTORICAL_DISTINCT_APK_OR_PROTOCOL") for r in parsed)
            except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
                rejected.append(dict(worker=name,reason=str(exc)))
    return dict(cases=len(rows),unique_observations=len({r["observation_key"] for r in rows}),
        rows=rows,rejected=rejected,complete=len(rows)==108 and not rejected,
        qualification="HISTORICAL_PILOT_NOT_CURRENT_APK_PROOF")

def recover(repo,out):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    rows=[];rejected=[];historical_decision=None;stage_disposition=[]
    base=out/"canonical"
    try:
        run=ci.api(f"repos/{repo}/actions/runs/{plan_i.BASE_RUN}")
        require(run["conclusion"]=="success" and run["head_sha"]==plan_i.BASE_TOOLING,"canonical run mismatch")
        provenance={}
        for name,record in plan_i.ARTIFACTS.items():
            a=plan_i.pinned_artifact(repo,record)
            provenance[name]=dict(run=plan_i.BASE_RUN,tooling=plan_i.BASE_TOOLING,artifact=ci.download(repo,a,base/name))
        screen,adaptive,endurance,decision=plan_i.load(base)
        plan_i.verify_baseline(screen,adaptive,endurance,decision)
        historical_decision=decision
        for name,summary in (("screen",screen),("adaptive",adaptive),("endurance",endurance)):
            rows.extend(historical_row(r,provenance[name]) for r in summary["results"])
    except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
        rejected.append(dict(run=plan_i.BASE_RUN,reason=str(exc)))
    try:
        run=ci.api(f"repos/{repo}/actions/runs/{STAGE_RUN}")
        require(run["head_sha"]==STAGE_TOOLING and run["status"]=="completed","wrong Stage A run")
        artifacts=ci.artifact_catalog(ci.list_all(repo,STAGE_RUN,"artifacts"))
        jobs=ci.list_all(repo,STAGE_RUN,"jobs")
        selection_art=artifacts["plan-i-selection"]
        require(selection_art["id"]==STAGE_SELECTION,"stage selection artifact mismatch")
        ci.download(repo,selection_art,out/"stage-selection")
        selection=ci.read(out/"stage-selection"/"selection.json")
        plan_i.verify_selection(selection,STAGE_TOOLING)
        for job in selection["jobs"]:
            jid=job["id"];name="plan-i-worker-"+jid
            good=[j for j in jobs if j["name"]=="Plan I delta "+jid and j["status"]=="completed" and j["conclusion"]=="success"]
            record=dict(job=jid,expected=len(rust.cases(job)),status="OUTSTANDING")
            if len(good)==1 and name in artifacts and not artifacts[name]["expired"]:
                a=artifacts[name]
                try:
                    # Store each original green worker separately; no aggregate
                    # report alone can grant PASS to a cancelled worker.
                    dest=out/"stage-workers"/jid
                    ci.download(repo,a,dest)
                    folder=dest/("rust-feed-"+jid)
                    if not folder.is_dir() and (dest/"shard.json").is_file():folder=dest
                    parsed=validate_stage_group(folder,job)
                    origin=dict(run=STAGE_RUN,attempt=run["run_attempt"],tooling=STAGE_TOOLING,
                        job=good[0]["id"],artifact=artifact_record(a),selection=artifact_record(selection_art))
                    rows.extend(historical_row(r,origin) for r in parsed)
                    record.update(status="GREEN_RAW_REVALIDATED",origin=origin,observed=len(parsed))
                except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
                    record.update(status="RAW_REVALIDATION_REJECTED",reason=str(exc))
            else:record["reason"]="NOT_A_COMPLETE_GREEN_WORKER_OR_ARTIFACT_UNAVAILABLE"
            stage_disposition.append(record)
    except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
        rejected.append(dict(run=STAGE_RUN,reason=str(exc)))
    require(len({r["observation_id"] for r in rows})==len(rows),"duplicate historical observations")
    try:pilot=recover_pilot(repo,out/"pilot")
    except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
        pilot=dict(cases=0,rows=[],rejected=[str(exc)],complete=False)
    canonical=sum(r["origin"]["run"]==plan_i.BASE_RUN for r in rows)
    stage=sum(r["origin"]["run"]==STAGE_RUN for r in rows)
    result=dict(schema=1,canonical_cases=canonical,stage_cases=stage,
        historical_metrics_only=True,rows=rows,stage_disposition=stage_disposition,pilot=pilot,
        rejected=rejected,decision=historical_decision,
        complete=canonical==954 and len(stage_disposition)==53 and all(r["status"]=="GREEN_RAW_REVALIDATED" for r in stage_disposition),
        green_raw_revalidated_groups=sum(r["status"]=="GREEN_RAW_REVALIDATED" for r in stage_disposition),
        outstanding_stage_cases=sum(r["expected"]-r.get("observed",0) for r in stage_disposition),
        architecture_decision="NOT_READY")
    ci.dump(out/"historical-index.json",result)
    return result

if __name__=="__main__":
    import sys
    recover(*sys.argv[1:])
