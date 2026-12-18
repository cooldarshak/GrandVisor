"""Recover Build 1028 measurements after the host speed-token parser bug.

No Android build, install, emulator, or newly measured playback. Original
artifact digest and CI execution provenance bind the raw logs. A missing
pre-parser runtime guest seal remains explicitly unverified, never fabricated.
"""
import collections
import hashlib
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import ci_resume as ci
import plan_i_focus as focus
import plan_i_tranche as tranche
import plan_i_continuous as continuous
import plan_i_functional as functional
import plan_i_requirements as requirements
import plan_i_evidence as evidence
import rust_feed_benchmark as rust

require=rust.require
RUN=47094553635
SOURCE="e9067408c9ead367da1d2b1702cac7cfa77fa445"
SELECTION=dict(id=15714565788,name="plan-i-v2-selection",size_in_bytes=12814,
    digest="sha256:a2ed00b567b23d89b53f3d6102826b19ae2fb3fca4f8d20bf48c8a53aed44db5")
BUNDLE="57a6860a2c06e26a5322e4b559783b7b5726b0bad12d2a7f48cc624bd1cb59e1"
APKS={"benchmark":"746380d6206d26e6d57111f30795019049296baea9d3284866fe16fa9e1431f7",
      "debug":"c885c536fa9c070aef743407450561846b60b9aafca3ad6dad9fb0c5dd34c4bd",
      "tests":"bbd9ce8ce723196c4438f0b31e5a059936e1486a5ffdb3dccff1d27c9e7846ee"}
APK_ARCHIVE=dict(id=15714245641,name="g0-encrypted-stage-47094553635-1",size_in_bytes=338258945,
    digest="sha256:3d50133508403c3ae2ddf123f8003685771605c3f5f40379e9819dd08e30e4a9")
IDENTITY=dict(source=SOURCE,bundle=BUNDLE,apks=APKS)
MEASUREMENT_STEP="Run fresh matched cases without adaptive candidate elimination"
REPAIR_WORKER="phone31-decision-03"
REPAIR_SESSION="continuous-835b37f9840573d3cc76"
REPAIR_ARTIFACT="plan-i-focus-repaired-worker"
REPAIR_JOB="Repair one incomplete 120-second matched phone session"
AUDIT_PATH=Path(__file__).with_name("plan_i_1028_job_log_audit.json")
AUDIT_SHA256="7f76f7784708515dcbd1acab524850397515d3c36e2f24c4a97fd968f6156897"
ALLOWED={"scripts/rust_feed_benchmark.py","scripts/plan_i_focus_recover.py",
         "scripts/test_plan_i_focus_recover.py","scripts/plan_i_focus.py",
         "scripts/plan_i_reuse.py","scripts/plan_i_continuous.py",
         "scripts/test_architecture_g0_packaging_contract.py","scripts/plan_i_1028_job_log_audit.json",ci.WORKFLOW}

def artifact(a):
    return {k:a[k] for k in ("id","name","digest","size_in_bytes")}

def job_by_name(jobs,name):
    matches=[j for j in jobs if j["name"]==name]
    require(len(matches)==1,"missing or ambiguous original job "+name)
    j=matches[0]
    require(j["head_sha"]==SOURCE and j["run_id"]==RUN and j["run_attempt"]==1 and j["status"]=="completed",
        "original job identity mismatch")
    return j

def step(job,name,allowed=("success",)):
    matches=[s for s in job["steps"] if s["name"]==name]
    require(len(matches)==1 and matches[0]["status"]=="completed" and matches[0]["conclusion"] in allowed,
        "unqualified original step "+name)
    return matches[0]

def load_audit():
    require(rust.digest(AUDIT_PATH)==AUDIT_SHA256,"original log audit digest changed")
    audit=ci.read(AUDIT_PATH)
    require(audit["schema"]==1 and audit["run"]==RUN and audit["source"]==SOURCE and
        audit["selection"]==SELECTION and len(audit["workers"])==30 and
        audit["qualification"]=="CONNECTOR_RETRIEVED_ORIGINAL_JOB_LOG_EXCERPTS_NOT_RUNTIME_GUEST_SEAL",
        "original log audit identity mismatch")
    return audit["workers"]

def audited_logs(audit,job,w,session,archive):
    entry=audit[str(job["id"])]
    require(entry["worker"]==w["id"] and entry["session"]==session["id"] and
        entry["artifact"]==artifact(archive) and entry["source"]==SOURCE and
        entry["attempt"]==job["run_attempt"]==1 and
        hashlib.sha256(entry["excerpt"].encode()).hexdigest()==entry["excerpt_sha256"],
        "original job log/worker/archive identity mismatch")
    return entry["excerpt"]

def verify_launch(job,logs,w,session,folder):
    require(job["conclusion"] in ("success","failure"),"original worker not completed")
    for name in ("Run actions/checkout@v4","Fetch exact campaign test APK bundle",
        "Restore exact APKs (runner verifies sealed hashes)","Run actions/download-artifact@v4",
        "Run actions/upload-artifact@v4"):
        step(job,name)
    step(job,MEASUREMENT_STEP,("success","failure"))
    require((folder/"worker-launch.txt").read_text()==
        f'mode=campaign-tranche\nworker={w["id"]}\nstage=breadth\nsource={SOURCE}\nqualification=LAUNCH_DIAGNOSTIC_ONLY\n',
        "original worker launch record mismatch")
    for name,value in (("api-level",w["api"]),("target",w["target"]),("arch",w["arch"]),
                       ("profile",w["device"]),("ram-size",w["ram"]),("cores",2)):
        require(re.search(r"(?m)^.*?\s"+re.escape(name)+r": "+re.escape(str(value))+r"\s*$",logs),
                "missing configured guest "+name)
    require("Emulator booted." in logs and SOURCE in logs and
        f'START {session["id"]} {session["source"]} {len(session["windows"])}' in logs,
        "original execution identity mismatch")
    if job["conclusion"]=="failure":
        require(f'CONTINUOUS FAILED {session["id"]} wrong focus sample identity' in logs,
            "failure not the audited host parser error")
    require(len([p for p in folder.glob("continuous-*") if p.is_dir()])==1,"unexpected raw session inventory")

def recover_worker(repo,job,w,session,selection,archive,root,logs=None,audit=None):
    require(set(w["jobs"])==set(session["jobs"]),"worker split continuous unit")
    name="plan-i-v2-worker-breadth-"+w["id"]
    require(archive["name"]==name,"wrong worker artifact")
    folder=root/name
    if logs is None:
        ci.download(repo,archive,folder)
    else:
        require(folder.is_dir(),"test/revalidation archive missing")
    if logs is None:logs=audited_logs(audit,job,w,session,archive)
    verify_launch(job,logs,w,session,folder)
    lookup={j["id"]:j for j in selection["jobs"]}
    directory=folder/session["id"]
    measured=continuous.parse_session(directory,session,lookup)
    require(len(measured)==len(session["windows"]) and all(r["status"]=="PASS" for r in measured.values()),
        "incomplete two-minute measurement")
    hashes=continuous.file_hashes(directory)
    seal=directory/"session.json"
    guest=None
    if seal.is_file():
        manifest=ci.read(seal)
        require(all(manifest[k]==v for k,v in IDENTITY.items()) and manifest["session"]==session
            and manifest["raw"]==hashes,"original runtime seal mismatch")
        guest=manifest["guest"]
    origin=dict(run=RUN,attempt=job["run_attempt"],job=job["id"],source=SOURCE,
        artifact=artifact(archive),selection=SELECTION,original_job_conclusion=job["conclusion"],
        job_log_audit_sha256=AUDIT_SHA256,job_log_excerpt_sha256=hashlib.sha256(logs.encode()).hexdigest(),
        runtime_guest_identity=guest,configured_guest={k:w[k] for k in ("profile_id","api","target","arch","device","ram")},
        qualification="ORIGINAL_RUNTIME_SEAL" if guest is not None else
        "ORIGINAL_CI_MATRIX_AND_RAW_LOGS_VERIFIED_RUNTIME_GUEST_SEAL_NOT_WRITTEN")
    rows=[]
    for jid in session["jobs"]:
        j=lookup[jid]
        for c in rust.cases(j):
            r=dict(measured[continuous.state(j,c)],job=j,case=c,origin=origin,raw_digest=hashes,
                measurement_identity=IDENTITY,evidence_disposition="RECOVERED_ORIGINAL_120S_WINDOW")
            r["observation_key"]=evidence.seal(dict(origin=origin,raw=hashes,observation=r["observation_id"]))
            rows.append(r)
    return rows,origin

def verify_repair_checkout(repo):
    require(repo=="cooldarshak/GrandVisor" and os.environ["GITHUB_REF"]=="refs/heads/"+ci.BRANCH,
        "wrong recovery scope")
    tooling=os.environ["GITHUB_SHA"]
    require(ci.git("rev-parse","HEAD")==tooling,"wrong recovery checkout")
    subprocess.run(["git","merge-base","--is-ancestor",SOURCE,tooling],check=True)
    paths=ci.git("diff","--name-only","--no-renames",SOURCE,tooling).splitlines()
    require(all(p in ALLOWED or p.startswith("docs/") for p in paths),"recovery includes non-host changes")
    return tooling

def prepare_repair(repo,out):
    verify_repair_checkout(repo)
    root=Path(out);root.mkdir(parents=True,exist_ok=False)
    archives=ci.artifact_catalog(ci.list_all(repo,RUN,"artifacts"))
    a=archives[SELECTION["name"]]
    require(artifact(a)==SELECTION,"original selection archive changed")
    ci.download(repo,a,root/"selection")
    p=ci.read(root/"selection"/"selection.json");tranche.verify_selection(p,**IDENTITY)
    w=next(w for w in p["schedule"]["matrices"]["breadth"]["include"] if w["id"]==REPAIR_WORKER)
    require(w["profile_id"]=="phone31" and w["api"]==31 and w["arch"]=="x86_64" and
        w["target"]=="google_apis" and w["device"]=="pixel_2" and w["ram"]=="3072M","repair guest changed")
    session=next(s for s in p["continuous_sessions"] if s["id"]==REPAIR_SESSION)
    require(set(w["jobs"])==set(session["jobs"]) and len(session["windows"])==11,"repair session changed")
    a=archives[APK_ARCHIVE["name"]]
    require(all(a[k]==v for k,v in APK_ARCHIVE.items()),"original signed bundle artifact changed")
    ci.download(repo,a,root/"apk")
    require(rust.digest(root/"apk"/"g0-stage.gpg")==BUNDLE,"original bundle digest mismatch")

def repaired_worker(repo,w,session,p,root,tooling):
    run=int(os.environ["GITHUB_RUN_ID"]);attempt=int(os.environ["GITHUB_RUN_ATTEMPT"])
    require(w["id"]==REPAIR_WORKER and session["id"]==REPAIR_SESSION,"unexpected repair target")
    jobs=ci.list_all(repo,run,"jobs")
    matches=[j for j in jobs if j["name"]==REPAIR_JOB]
    require(len(matches)==1,"missing repair job")
    j=matches[0]
    require(j["head_sha"]==tooling and j["run_id"]==run and j["run_attempt"]==attempt
        and j["status"]=="completed" and j["conclusion"]=="success","repair job not green")
    for name in ("Download verified original selection and encrypted APK",
        "Restore exact original APKs","Run the single matched repair session","Run actions/upload-artifact@v4"):
        step(j,name)
    a=ci.artifact_catalog(ci.list_all(repo,run,"artifacts"))[REPAIR_ARTIFACT]
    folder=root/REPAIR_ARTIFACT;ci.download(repo,a,folder)
    directory=folder/session["id"]
    manifest=ci.read(directory/"session.json");hashes=continuous.file_hashes(directory)
    require(all(manifest[k]==v for k,v in IDENTITY.items()) and manifest["session"]==session and
        manifest["raw"]==hashes,"repaired runtime seal mismatch")
    lookup={j["id"]:j for j in p["jobs"]}
    measured=continuous.parse_session(directory,session,lookup)
    require(len(measured)==11 and all(r["status"]=="PASS" for r in measured.values()),"incomplete repaired session")
    for jid in session["jobs"]:
        shard=folder/("rust-feed-"+jid)
        require(rust.validate_guest(shard,w["profile_id"])==manifest["guest"],"repaired guest mismatch")
        doc=ci.read(shard/"shard.json")
        require(all(doc[k]==v for k,v in IDENTITY.items()) and doc["guest"]==manifest["guest"]
            and doc["job"]==lookup[jid] and doc["continuous"]==session["id"] and
            doc["expected"]==rust.cases(lookup[jid]),"repaired shard identity mismatch")
        require(doc["records"]==[dict(case=c,**measured[continuous.state(lookup[jid],c)])
            for c in rust.cases(lookup[jid])],"repaired shard raw revalidation mismatch")
    origin=dict(run=run,attempt=attempt,job=j["id"],source=SOURCE,tooling=tooling,
        artifact=artifact(a),selection=SELECTION,runtime_guest_identity=manifest["guest"],
        configured_guest={k:w[k] for k in ("profile_id","api","target","arch","device","ram")},
        qualification="FRESH_REPAIRED_MATCHED_SESSION_EXACT_ORIGINAL_APK_RUNTIME_SEAL")
    rows=[]
    for jid in session["jobs"]:
        job=lookup[jid]
        for c in rust.cases(job):
            r=dict(measured[continuous.state(job,c)],job=job,case=c,origin=origin,raw_digest=hashes,
                measurement_identity=IDENTITY,evidence_disposition="FRESH_REPAIRED_120S_WINDOW")
            r["observation_key"]=evidence.seal(dict(origin=origin,raw=hashes,observation=r["observation_id"]))
            rows.append(r)
    return rows,origin

def recover(repo,out):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    require(repo=="cooldarshak/GrandVisor" and os.environ["GITHUB_REF"]=="refs/heads/"+ci.BRANCH,
        "wrong recovery scope")
    tooling=os.environ["GITHUB_SHA"];require(ci.git("rev-parse","HEAD")==tooling,"wrong recovery checkout")
    subprocess.run(["git","merge-base","--is-ancestor",SOURCE,tooling],check=True)
    paths=ci.git("diff","--name-only","--no-renames",SOURCE,tooling).splitlines()
    require(all(p in ALLOWED or p.startswith("docs/") for p in paths),"recovery includes non-host changes")
    run=ci.api(f"repos/{repo}/actions/runs/{RUN}")
    require(run["head_sha"]==SOURCE and run["head_branch"]==ci.BRANCH and run["status"]=="completed"
        and run["run_attempt"]==1 and run["event"]=="workflow_dispatch","original run not completed or identity changed")
    jobs=ci.list_all(repo,RUN,"jobs");archives=ci.artifact_catalog(ci.list_all(repo,RUN,"artifacts"))
    for name in ("Plan I campaign admission (no release)","Native kernel, host regression and browser validation",
                 "Test and build debug APK","Plan I fresh APK and sealed complete campaign"):
        require(job_by_name(jobs,name)["conclusion"]=="success","original prerequisite not green "+name)
    a=archives[SELECTION["name"]];require(artifact(a)==SELECTION,"original selection archive changed")
    require(all(archives[APK_ARCHIVE["name"]][k]==v for k,v in APK_ARCHIVE.items()),"original signed bundle artifact changed")
    cache=out/"verified-original";cache.mkdir()
    ci.download(repo,a,cache/"selection")
    p=ci.read(cache/"selection"/"selection.json")
    tranche.verify_selection(p,**IDENTITY)
    require(p["tooling"]==SOURCE and p["schema"]==6 and p["planned_cases"]==324,"wrong original focus inventory")
    baseline,covered=focus.load_base(repo,cache/"baseline")
    require(p["covered"]==covered,"prior coverage mismatch")
    workers=p["schedule"]["matrices"]["breadth"]["include"];sessions=p["continuous_sessions"]
    require(len(workers)==len(sessions)==30,"wrong worker count")
    raw=cache/"workers";raw.mkdir()
    audit=load_audit()
    require(set(audit)=={str(job_by_name(jobs,"Plan I breadth "+w["id"])["id"]) for w in workers},
        "audit worker set mismatch")
    def recover_one(w):
        name="plan-i-v2-worker-breadth-"+w["id"]
        try:
            j=job_by_name(jobs,"Plan I breadth "+w["id"])
            s=next(s for s in sessions if set(s["jobs"])==set(w["jobs"]))
            if w["id"]==REPAIR_WORKER:
                rows,origin=repaired_worker(repo,w,s,p,raw,tooling)
            else:
                rows,origin=recover_worker(repo,j,w,s,p,archives[name],raw,audit=audit)
            return rows,origin,None
        except (ValueError,KeyError,OSError,TypeError,StopIteration,subprocess.SubprocessError) as exc:
            return [],None,dict(worker=w["id"],reason=str(exc)[:600],jobs=w["jobs"])
    rows=[];origins=[];errors=[]
    with ThreadPoolExecutor(max_workers=6) as pool:
        for result,origin,err in pool.map(recover_one,workers):
            rows.extend(result)
            if err:errors.append(err);print("OUTSTANDING",err,flush=True)
            else:origins.append(origin);print("RECOVERED",origin["job"],len(result),flush=True)
    # Independently revalidate the five original green correctness artifacts,
    # plus the unit XML. No test process is launched.
    gates=cache/"functional";gates.mkdir()
    for w in __import__("ci_workers").plan("g0critical","parallel",True)["include"]:
        name="g0-worker-"+w["id"]
        try:
            require(job_by_name(jobs,"Critical correctness "+w["id"])["conclusion"]=="success","original correctness job failed")
            ci.download(repo,archives[name],gates/name)
        except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
            errors.append(dict(worker=w["id"],reason=str(exc)[:300]))
    proof=functional.verify(gates,SOURCE,BUNDLE,APKS,("g0critical",))
    try:
        for name,rs in functional.recover_units(repo,RUN,SOURCE).items():proof["classes"].setdefault(name,[]).extend(rs)
        proof["unit_evidence_status"]="EXACT_XML_RECOVERED"
    except (ValueError,KeyError,OSError,TypeError,subprocess.SubprocessError) as exc:
        proof["unit_evidence_status"]="NOT_RECOVERED";errors.append(dict(reason=str(exc)[:300]))
    errors.extend(proof["errors"])
    require(len({(r["job"]["id"],r["case"]["id"]) for r in rows})==len(rows),"duplicate logical case")
    decision=focus.analyse(baseline,rows,covered)
    decision["original_run"]=RUN;decision["recovered_origins"]=origins
    decision["runtime_metadata_limitation"]="Some original workers rejected parsing before writing the guest-runtime seal. Configured CI guest, original APK/source, immutable artifact, all phase logs and successful instrumentation footer verified; exact runtime RAM/CPU inventory unavailable for these workers."
    ci.dump(out/"four-feed-decision.json",decision)
    summary=dict(mode="HOST_ONLY_ORIGINAL_120S_RECOVERY",source=SOURCE,tooling=tooling,
        apks=APKS,bundle=BUNDLE,original_selection=SELECTION,planned_cases=p["planned_cases"],
        recovered_cases=len(rows),unique_observations=len({r["observation_key"] for r in rows}),
        recovered_workers=len(origins),errors=errors,results=rows,functional_evidence=proof,
        requirements=requirements.ledger(rows,functional=proof["classes"]),focused_decision=decision,
        original_report_identity=focus.BASE_ARTIFACT,physical="NOT_ESTABLISHED",apk_publication=False)
    ci.dump(out/"summary.json",summary)
    print(json.dumps({k:summary[k] for k in ("planned_cases","recovered_cases","unique_observations","recovered_workers","errors")}),flush=True)
    print("FOCUS COVERAGE",len(decision["outstanding"]),"outstanding configurations",flush=True)
    return not errors and len(rows)==324 and summary["unique_observations"]==302 and not decision["outstanding"] and proof["complete"]

if __name__=="__main__":
    if len(sys.argv)>1 and sys.argv[1]=="prepare-repair":
        prepare_repair(*sys.argv[2:])
    else:
        sys.exit(0 if recover(*sys.argv[1:]) else 1)
