from rename_compatibility import require_current_namespace
#!/usr/bin/env python3
"""Fail-closed, same-APK continuation of completed focused research runs.

Only CI/tooling changes are allowed. The original measured SHA is NEVER
rewritten. Only complete matching shards are reused; a failed matched shard
is rerun in full. All prior raw artifacts stay available under their original
run IDs. This is research evidence, never release or physical acceptance.
"""
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from concurrent.futures import ThreadPoolExecutor

import ci_workers as workers
import emulator_shards as g0
import rust_feed_benchmark as rust

WORKFLOW=".github/workflows/android-debug-apk.yml"
BRANCH="feature/architecture-g-rust-stitching"
SAFE_CHANGES={
    WORKFLOW,"scripts/ci_workers.py","scripts/ci_adaptive.py",
    "scripts/ci_ffmpeg.sh","scripts/ci_rust_timing_seed.json",
    "scripts/emulator_shards.py","scripts/hud_deep_proof.py",
    "scripts/run_hud_deep_proof.sh","scripts/rust_feed_benchmark.py",
    "scripts/ci_resume.py","scripts/test_ci_resume.py",
    "scripts/test_ci_workers.py","scripts/test_emulator_shards.py",
    "scripts/test_hud_deep_proof.py","scripts/test_rust_feed_benchmark.py",
    "scripts/test_ci_adaptive.py",
    "scripts/test_architecture_g0_packaging_contract.py","scripts/test_pitwall_production_wiring.py",
}
HOST_JOBS={
    "Test and build debug APK":"grandvisor-unit-test-reports",
    "Native kernel, host regression and browser validation":"pitwall-native-kernel-checks",
    "M66 exact Media3 allocator proof (no APK)":"m66-media3-host-proof",
    "M75 isolated native stitching proof (no APK)":"m75-native-host-proof",
}
require=rust.require


def dump(path,value):
    Path(path).write_text(json.dumps(value,indent=2,sort_keys=True)+"\n")


def read(path):
    return json.loads(Path(path).read_text())


def git(*args):
    return subprocess.check_output(["git",*args],text=True).strip()


def check_source(source,tooling):
    require_current_namespace(source)
    require(bool(re.fullmatch("[0-9a-f]{40}",source)) and
            bool(re.fullmatch("[0-9a-f]{40}",tooling)),"invalid source/tooling SHA")
    require(git("rev-parse","HEAD")==tooling,"unexpected CI checkout")
    subprocess.run(["git","merge-base","--is-ancestor",source,tooling],check=True)
    changed=git("diff","--name-only","--no-renames",source,tooling).splitlines()
    require(all(p in SAFE_CHANGES or p.startswith("docs/") for p in changed),
            "production or benchmark fixture changes invalidate reuse: "+str([p for p in changed if p not in SAFE_CHANGES and not p.startswith("docs/")]))
    return changed


def api(endpoint,paged=False):
    cmd=["gh","api",endpoint]
    if paged:cmd+=["--paginate","--slurp"]
    return json.loads(subprocess.check_output(cmd,timeout=120))


def list_all(repo,run,kind):
    pages=api(f"repos/{repo}/actions/runs/{run}/{kind}?per_page=100",True)
    require(isinstance(pages,list) and pages,"missing API pagination")
    items=[x for page in pages for x in page[kind]]
    require(len(items)==pages[0]["total_count"] and len({x["id"] for x in items})==len(items),"incomplete/duplicate API inventory")
    return items


def artifact_catalog(artifacts):
    names={}
    for a in artifacts:
        require(a["name"] not in names and re.fullmatch(r"[A-Za-z0-9_.-]+",a["name"]),"duplicate/invalid artifact name")
        names[a["name"]]=a
    return names


def download(repo,artifact,dest):
    """Verify the actual immutable GitHub archive digest before extraction."""
    name=artifact["name"]
    require(not artifact["expired"] and re.fullmatch(r"sha256:[0-9a-f]{64}",artifact.get("digest") or ""),"expired/unsealed artifact "+name)
    require(0<artifact["size_in_bytes"]<=1024**3,"invalid artifact size "+name)
    dest=Path(dest);dest.mkdir(parents=True,exist_ok=False)
    with tempfile.TemporaryDirectory(prefix="resume-download-") as tmp:
        archive=Path(tmp)/"archive.zip"
        with archive.open("wb") as output:
            subprocess.run(["gh","api",f"repos/{repo}/actions/artifacts/{artifact['id']}/zip"],stdout=output,check=True,timeout=240)
        require("sha256:"+rust.digest(archive)==artifact["digest"],"artifact archive digest mismatch "+name)
        with zipfile.ZipFile(archive) as z:
            entries=z.infolist();seen=set()
            require(len(entries)<=20000 and sum(i.file_size for i in entries)<=2*1024**3,"oversize artifact "+name)
            for item in entries:
                p=PurePosixPath(item.filename)
                require(not p.is_absolute() and ".." not in p.parts and p.parts and
                        "\\" not in item.filename and not re.match(r"^[A-Za-z]:",item.filename)
                        and p not in seen and (item.external_attr>>16)&0o170000!=0o120000,"unsafe/duplicate archive member")
                seen.add(p)
                target=dest.joinpath(*p.parts)
                if item.is_dir():target.mkdir(parents=True,exist_ok=True);continue
                target.parent.mkdir(parents=True,exist_ok=True)
                with z.open(item) as src,target.open("xb") as out:shutil.copyfileobj(src,out)
    return {k:artifact[k] for k in ("id","name","digest","size_in_bytes")}


def actual_apks():
    return {name:rust.digest(path) for name,path in (("debug",rust.APK),("tests",rust.TEST_APK),("benchmark",rust.BENCH_APK))}


def benchmark_contract():
    # Compare the entire focused inventory plus the unselected full template
    # (the adaptive selectors derive repeat/endurance jobs from that template).
    # Durations and ordered variants are part of the measurement contract.
    tiers=("focused","exhaustive")
    return dict(profiles=rust.PROFILES,runner=rust.RUNNER,test_class=rust.CLASS,
                spec=rust.SPEC,tiers={tier:[
                    dict(job=job,cases=[dict(case=case,phase_ms=rust.phase_ms(job,case))
                                        for case in rust.cases(job)])
                    for job in rust.matrix(tier)["include"]] for tier in tiers})


def verify_legacy_contract(old):
    snippet=(
        "import json, rust_feed_benchmark as r; "
        "print(json.dumps(dict(profiles=r.PROFILES,runner=r.RUNNER,test_class=r.CLASS,"
        "spec=r.SPEC,tiers={t:[dict(job=j,cases=[dict(case=c,phase_ms=r.phase_ms(j,c)) "
        "for c in r.cases(j)]) for j in r.matrix(t)['include']] "
        "for t in ('focused','exhaustive')}),sort_keys=True))"
    )
    original=json.loads(subprocess.check_output([sys.executable,"-c",snippet],
                         cwd=Path(old)/"scripts",text=True,timeout=30))
    current=json.loads(json.dumps(benchmark_contract()))
    require(original==current,"original workload, fixture, case order, duration or runner contract changed")
    return hashlib.sha256(json.dumps(current,sort_keys=True,separators=(",",":")).encode()).hexdigest()


def expected_jobs():
    return {j["id"]:j for j in rust.matrix("focused")["include"]}


def verified_shard(folder,job,source,bundle,apks):
    d=read(folder/"shard.json")
    require(d["schema"]==1 and folder.name=="rust-feed-"+job["id"],"wrong shard identity")
    require(d["emulator"] is True,"non-emulator evidence")
    guest=g0.validate_guest(folder,job["profile_id"])
    rows=rust.validate_checkpoint(d,folder,job,source,bundle,apks,guest,True)
    require(len(rows)==len(rust.cases(job)) and all(r["status"]=="PASS" for r in rows),"incomplete/failed matched shard")
    return rust.digest(folder/"shard.json")


def transport_failure(folder,job):
    """Accept only recorded transport loss, never an actual app assertion.
    Legacy B1015 lacked a structured marker, so require explicit missing
    device/console evidence for every failed case. Retain original raw ZIP.
    """
    manifest=folder/"shard.json"
    if not manifest.is_file():
        error=folder/"worker-error.txt"
        require(error.is_file(),"missing worker failure evidence")
        raw=error.read_text(errors="replace")
        require(re.search(r"adb.*wait-for-device.*timed out|emulator.*(absent|transport lost|console refused)|device.*not found|device offline",raw,re.I),
                "unclassified original worker failure: "+job["id"])
        return "ADB_BOOTSTRAP_OR_TRANSPORT_UNAVAILABLE"
    d=read(manifest)
    require(d["job"]==job,"wrong original failed job")
    records=d["records"];bad=[record for record in records if record["status"]!="PASS"]
    require(bad,"original failure has no failed case evidence")
    for record in bad:
        stem=record["case"]["id"]
        raw=(folder/(stem+".txt")).read_text(errors="replace")
        require(not re.search(r"FAILURES!!!|AssertionFailedError|AssertionError|INSTRUMENTATION_STATUS_CODE:\s*-2|OK \(1 test\)|Process crashed",raw),
                "genuine original application failure: "+job["id"])
        diagnostics="\n".join(p.read_text(errors="replace") for p in folder.glob(stem+".*.txt"))
        lost=record.get("infrastructure")=="EMULATOR_TRANSPORT_LOST" or re.search(
            r"device.*not found|device offline|no devices/emulators found|emulator console refused|connection refused",diagnostics,re.I)
        require(lost,"unclassified original case failure: "+job["id"])
    return "EMULATOR_TRANSPORT_LOST"


def plan_screen(raw,clean,source,bundle,apks,job_status,artifact_meta):
    """Use the original worker ledgers, not the newly balanced worker IDs."""
    raw=Path(raw);clean=Path(clean);clean.mkdir(parents=True,exist_ok=False)
    wanted=expected_jobs();seen=set();reused={};rerun=[];failed_workers=[];reasons={}
    for folder in sorted(raw.glob("rust-worker-*")):
        worker=folder.name.removeprefix("rust-worker-")
        require(worker in job_status and folder.name in artifact_meta,"unknown Rust worker")
        progress=read(folder/"worker-progress.json")
        ids=progress["planned"]; failed=set(progress["failed"])
        require(progress["source"]==source and progress["worker"]==worker and ids and
                len(ids)==len(set(ids)) and not seen.intersection(ids) and set(ids)<=set(wanted) and
                all(worker.startswith(wanted[i]["profile_id"]+"-") for i in ids),"invalid original worker inventory")
        attempted=progress["attempted"]
        require(isinstance(attempted,int) and 0<=attempted<=len(ids) and
                failed<=set(ids[:attempted]) and set(progress["shard_seconds"])==set(ids[:attempted]),"invalid original worker progress")
        status=job_status[worker]
        if status=="success":require(attempted==len(ids) and not failed,"green worker contains failures")
        else:
            require(status in ("failure","timed_out","cancelled"),"unsupported worker outcome")
            failed_workers.append(worker)
        directories={p.name.removeprefix("rust-feed-") for p in folder.iterdir() if p.is_dir()}
        require(directories<=set(ids),"unexpected original shard directory")
        for jid in ids:
            seen.add(jid);shard=folder/("rust-feed-"+jid)
            if jid in failed or jid not in ids[:attempted]:
                require(status!="success","green worker has missing/failed shard")
                if jid in failed:
                    reasons[jid]=transport_failure(shard,wanted[jid])
                else:
                    require(status in ("timed_out","cancelled") or any(reason in ("EMULATOR_TRANSPORT_LOST","ADB_BOOTSTRAP_OR_TRANSPORT_UNAVAILABLE") for reason in reasons.values()),"unexplained unattempted workload")
                    reasons[jid]="UNATTEMPTED_AFTER_WORKER_LOSS"
                rerun.append(jid)
                continue
            # A completed successful shard that fails integrity is NOT silently
            # converted into an infrastructure retry; reject the continuation.
            checksum=verified_shard(shard,wanted[jid],source,bundle,apks)
            shutil.copytree(shard,clean/shard.name)
            reused[jid]=dict(worker=worker,artifact=artifact_meta[folder.name],manifest_sha256=checksum)
    require(seen==set(wanted),"original Rust worker inventory incomplete")
    require(set(reused).isdisjoint(rerun) and set(reused)|set(rerun)==set(wanted),"incomplete resume inventory")
    # For the original W09 case this preserves the failed shard and the seven
    # following workloads. Keep the failed worker sequence together.
    parts=[]
    for profile in rust.PROOF_PROFILES:
        ids=[jid for jid in rerun if wanted[jid]["profile_id"]==profile]
        if ids:
            first=wanted[ids[0]]
            parts.append(dict(id=profile+"-resume-w01",profile_id=profile,logical_ids=ids,
                              **{k:first[k] for k in ("api","target","arch","device","ram")}))
    return dict(reused=reused,rerun=rerun,rerun_reasons=reasons,failed_workers=failed_workers,matrix={"include":parts})


def check_prior_jobs(jobs):
    by_name={j["name"]:j for j in jobs}
    require(len(by_name)==len(jobs),"ambiguous original job names")
    for name in HOST_JOBS:
        require(by_name[name]["conclusion"]=="success","original host gate failed "+name)
    g0_jobs=[j for j in jobs if j["name"].startswith(("G.0 worker ","Critical correctness ","Route ownership soak "))]
    require(g0_jobs and all(j["conclusion"]=="success" for j in g0_jobs),"original G0 failed/incomplete")
    require(by_name["hud_select"]["conclusion"]=="success","original HUD selection failed")
    hud=[j for j in jobs if j["name"].startswith(("hud_deep (","HUD thermal "))]
    require(hud and all(j["conclusion"]=="success" for j in hud),"original HUD job failed/incomplete")
    status={j["name"].removeprefix("Rust feeds "):j["conclusion"] for j in jobs if j["name"].startswith("Rust feeds ")}
    require(status,"missing original screening jobs")
    # This resume mode targets a completed run stopped at screening. Do not
    # claim support for arbitrary partial adaptive/endurance campaigns.
    downstream=("Select matched active Rust candidates","Verify selected full-duration Rust comparisons",
                "Select sustained Rust comparisons","Verify sustained Rust comparisons")
    require(all(by_name.get(name,{}).get("conclusion")=="skipped" for name in downstream),"unsupported original adaptive stage; requires a separate continuation plan")
    require(by_name["rust_feed_report"]["conclusion"]=="failure","expected failed original screening report")
    require(all(j["conclusion"] in ("success","skipped") or j["name"].startswith("Rust feeds ") or
                j["name"] in ("rust_feed_report","G.0 final APK publication gate") for j in jobs),
            "unrelated original failure invalidates continuation")
    return status


def incorporate_checkpoint(raw,clean,plan,prior,source,bundle,apks,artifact_meta,run_id):
    """Reuse only whole validated shards from a previous continuation.
    A previously rejected buffer-backed measurement must now pass the
    strict new parser, including every original raw hash. It stays in
    provenance as a rejection; the entire matched group is run again.
    """
    require(prior["rerun"]==plan["rerun"] and prior["matrix"]==plan["matrix"] and
            prior["reused"]==plan["reused"],"checkpoint original plan mismatch")
    raw=Path(raw);clean=Path(clean);wanted=expected_jobs()
    still=[];seen=set();recovered={};rejected={};parts=[]
    for row in plan["matrix"]["include"]:
        worker=row["id"];name="resume-rust-worker-"+worker
        folder=raw/name;progress=read(folder/"worker-progress.json")
        ids=row["logical_ids"]
        require(progress["source"]==source and progress["worker"]==worker and
                progress["planned"]==ids and progress["attempted"]==len(ids) and
                set(progress["shard_seconds"])==set(ids) and
                set(progress["failed"])<=set(ids),"checkpoint worker inventory mismatch")
        require({p.name for p in folder.iterdir() if p.is_dir()}=={"rust-feed-"+j for j in ids},
                "checkpoint missing or extra raw shard")
        remaining=[]
        for jid in ids:
            require(jid not in seen,"duplicate checkpoint shard");seen.add(jid)
            shard=folder/("rust-feed-"+jid);job=wanted[jid]
            if jid not in progress["failed"]:
                checksum=verified_shard(shard,job,source,bundle,apks)
                shutil.copytree(shard,clean/shard.name)
                recovered[jid]=dict(worker=worker,artifact=artifact_meta[name],manifest_sha256=checksum,checkpoint_run_id=run_id)
                continue
            manifest=read(shard/"shard.json")
            guest=g0.validate_guest(shard,job["profile_id"])
            inventory=rust.cases(job)
            require(manifest["schema"]==1 and manifest["source"]==source and
                    manifest["bundle"]==bundle and manifest["apks"]==apks and
                    manifest["guest"]==guest and manifest["emulator"] is True and
                    manifest["job"]==job and manifest["expected"]==inventory and
                    len(manifest["records"])==len(inventory),"checkpoint failed shard identity mismatch")
            reasons=[]
            for record,case in zip(manifest["records"],inventory):
                require(record["case"]==case and record["raw"]=={
                    ext:rust.digest(shard/f"{case['id']}.{ext}") for ext in ("txt","log")},
                    "checkpoint failed shard raw digest mismatch")
                parsed=rust.parse_case(shard,job,case)
                if record["status"]=="PASS":
                    require(all(record.get(k)==v for k,v in parsed.items()),"checkpoint passing case changed")
                else:
                    require(record["status"]=="FAIL" and record.get("error")=="no live archive publication during 1x"
                            and parsed.get("publication_qualification")==rust.BUFFERED_1X,
                            "genuine or unclassified checkpoint failure")
                    reasons.append(dict(case=case["id"],original_error=record["error"],
                                        revalidated_playback=parsed["buffered_1x_evidence"]))
            require(reasons,"checkpoint failed shard has no qualified rejection")
            rejected[jid]=dict(worker=worker,artifact=artifact_meta[name],
                               original_manifest_sha256=rust.digest(shard/"shard.json"),rejections=reasons)
            still.append(jid);remaining.append(jid)
        if remaining:parts.append(dict(row,logical_ids=remaining))
    require(seen==set(plan["rerun"]) and still,"unsupported empty or incomplete checkpoint repair plan")
    plan["reused"].update(recovered)
    plan["rerun"]=still
    plan["matrix"]={"include":parts}
    plan["checkpoint"]=dict(run_id=run_id,reused_shards=sorted(recovered),rejected_shards=rejected,
                            original_pending_shards=prior["rerun"],artifacts=artifact_meta)
    require(set(plan["reused"]).isdisjoint(still) and set(plan["reused"])|set(still)==set(wanted),
            "checkpoint combined inventory incomplete")
    return plan


def restore_checkpoint(repo,checkpoint_id,root,plan,source,bundle,apks,original_run_id,contract_sha,artifacts,tooling):
    meta=api(f"repos/{repo}/actions/runs/{checkpoint_id}")
    require(str(meta["id"])==checkpoint_id and meta["path"]==WORKFLOW and meta["head_branch"]==BRANCH and
            meta["event"]=="workflow_dispatch" and meta["status"]=="completed" and meta["conclusion"]=="failure" and
            meta["repository"]["full_name"].lower()==repo.lower(),"ineligible continuation checkpoint")
    subprocess.run(["git","merge-base","--is-ancestor",meta["head_sha"],tooling],check=True)
    jobs=list_all(repo,checkpoint_id,"jobs")
    statuses={j["name"]:j["conclusion"] for j in jobs}
    require(len(statuses)==len(jobs) and statuses.get("Validate and restore original research evidence")=="success" and
            statuses.get("Merge original and repaired Rust screen evidence")=="skipped" and
            statuses.get("Select matched active Rust candidates")=="skipped",
            "checkpoint not stopped during screening")
    names=["resume-rust-worker-"+r["id"] for r in plan["matrix"]["include"]]
    require(all(statuses.get("Resume failed Rust shards "+row["id"]) in ("success","failure")
                for row in plan["matrix"]["include"]),"checkpoint worker did not finish")
    require(any(statuses.get("Resume failed Rust shards "+row["id"])=="failure" for row in plan["matrix"]["include"]),
            "checkpoint has no failed worker")
    catalog=artifact_catalog(list_all(repo,checkpoint_id,"artifacts"))
    raw=root/"checkpoint";raw.mkdir()
    needed=["resume-original-provenance",*names]
    require(set(needed)<=set(catalog) and {n for n in catalog if n.startswith("resume-rust-worker-")}==set(names),"checkpoint artifact inventory mismatch")
    require(all(catalog[n].get("workflow_run",{}).get("id")==int(checkpoint_id) and
                catalog[n]["workflow_run"]["head_sha"]==meta["head_sha"] for n in needed),"checkpoint archive identity mismatch")
    provenance_artifact=download(repo,catalog["resume-original-provenance"],raw/"provenance")
    prior=read(raw/"provenance"/"provenance.json")
    require(prior["schema"]==1 and prior["qualification"]=="EXACT_APK_RESEARCH_CONTINUATION_ONLY" and
            prior["original_run_id"]==original_run_id and prior["continuation_run_id"]==checkpoint_id and
            prior["original_source"]==source and prior["tooling_source"]==meta["head_sha"] and
            prior["bundle"]==bundle and prior["apks"]==apks and
            prior["workload_contract_sha256"]==contract_sha and prior["original_artifacts"]==artifacts,
            "checkpoint original evidence identity mismatch")
    metadata={name:download(repo,catalog[name],raw/name) for name in names}
    metadata["resume-original-provenance"]=provenance_artifact
    for row in plan["matrix"]["include"]:
        worker=row["id"];name="resume-rust-worker-"+worker
        progress=read(raw/name/"worker-progress.json")
        require(bool(progress["failed"])==(statuses["Resume failed Rust shards "+worker]=="failure"),
                "checkpoint job status disagrees with worker ledger")
    return incorporate_checkpoint(raw,root/"screen",plan,prior,source,bundle,apks,metadata,checkpoint_id)


def prepare(repo,run_id,tooling,root):
    secret=os.environ.pop("STAGING_KEY_MATERIAL","")
    require(len(secret)>=64,"original staging key unavailable")
    root=Path(root).resolve();root.mkdir(parents=True,exist_ok=False)
    # One dispatch input, optionally "original_run:failed_continuation_run".
    require(re.fullmatch(r"[0-9]+(?::[0-9]+)?",run_id),"invalid continuation run specification")
    run_id,_,checkpoint_id=run_id.partition(":")
    require(run_id!=os.environ.get("GITHUB_RUN_ID") and
            (not checkpoint_id or checkpoint_id not in (run_id,os.environ.get("GITHUB_RUN_ID"))),
            "invalid original/checkpoint run id")
    meta=api(f"repos/{repo}/actions/runs/{run_id}")
    require(str(meta["id"])==run_id and meta["path"]==WORKFLOW and meta["head_branch"]==BRANCH and
            meta["event"]=="workflow_dispatch" and meta["status"]=="completed" and meta["conclusion"]=="failure" and
            meta["repository"]["full_name"].lower()==repo.lower(),"ineligible original workflow run")
    source=meta["head_sha"];changed=check_source(source,tooling)
    jobs=list_all(repo,run_id,"jobs");status=check_prior_jobs(jobs)
    catalog=artifact_catalog(list_all(repo,run_id,"artifacts"))
    stages=[name for name in catalog if re.fullmatch(r"g0-encrypted-stage-"+run_id+r"-[0-9]+",name)]
    require(len(stages)==1,"missing/ambiguous original encrypted stage")
    stage=stages[0]
    g0_names=sorted(n for n in catalog if n.startswith("g0-worker-"))
    expected_g0={"g0-worker-"+j["name"].split(" ")[-1] for j in jobs
                 if j["name"].startswith(("G.0 worker ","Critical correctness ","Route ownership soak "))}
    require(set(g0_names)==expected_g0,"original G0 worker artifact mismatch")
    rust_names=sorted(n for n in catalog if n.startswith("rust-worker-"))
    hud_names=sorted(n for n in catalog if n.startswith("hud-deep-") and n!="hud-deep-selection")
    require({n.removeprefix("rust-worker-") for n in rust_names}==set(status),"missing original worker artifact")
    require(g0_names and hud_names,"missing original G0/HUD artifacts")
    # The original final gate uploaded normalized G0 raw evidence before
    # failing at Rust screening. Use its single checksum-verified archive
    # where available instead of downloading 27 duplicate worker ZIPs.
    combined_g0="pitwall-rendernode-instrumentation-report"
    use_combined=combined_g0 in catalog and not catalog[combined_g0]["expired"]
    names=[stage,*HOST_JOBS.values(),"pitwall-apk-footprint-audit","hud-deep-selection",
           "rust-feed-complete-comparison",*([combined_g0] if use_combined else g0_names),*rust_names,*hud_names]
    require(len(names)==len(set(names)) and set(names)<=set(catalog),"incomplete original artifacts")
    require(all(catalog[n].get("workflow_run",{}).get("id")==int(run_id) and
                catalog[n]["workflow_run"]["head_sha"]==source for n in names),"artifact source/run mismatch")
    def target(n):
        if n==combined_g0:return root/"g0"
        if n.startswith("g0-worker-"):return root/"g0"/n
        if n.startswith("rust-worker-"):return root/"rust-raw"/n
        if n in hud_names:return root/"hud"/n
        if n==stage:return root/"stage"
        if n=="hud-deep-selection":return root/"selection"
        return root/"original-reports"/n
    def get(n):return n,download(repo,catalog[n],target(n))
    with ThreadPoolExecutor(max_workers=8) as pool:artifacts=dict(pool.map(get,names))
    bundle=root/"stage"/"g0-stage.gpg";bundle_sha=rust.digest(bundle)
    subprocess.run([sys.executable,"scripts/architecture_g0_stage.py","unpack",stage,str(bundle)],check=True,
                   env=dict(os.environ,STAGING_KEY_MATERIAL=secret))
    apks=actual_apks()
    # Aggregated evidence contains both normalized shards and empty worker
    # directories; only flatten original per-worker archives if needed.
    if not use_combined:workers.flatten(root/"g0")
    g0.verify(root/"g0","parallel",True,source)
    for p in (root/"g0").glob("*/pitwall-shard-manifest.json"):
        d=read(p);require(d["bundle"]==bundle_sha and d["apks"]==apks,"original G0 bundle/APK mismatch")
    selection=root/"selection"/"selection.json"
    require(read(selection)["bundle"]==bundle_sha and read(selection)["source"]==source,"original HUD selection bundle/source mismatch")
    # Legacy HUD manifests are verified with the exact original checked-in
    # parser. Current HUD block-splitting schema must not rewrite old results.
    with tempfile.TemporaryDirectory(prefix="resume-original-") as tmp:
        old=Path(tmp)/"tree"
        subprocess.run(["git","worktree","add","--detach",str(old),source],check=True)
        try:
            contract_sha=verify_legacy_contract(old)
            subprocess.run([sys.executable,str(old/"scripts/hud_deep_proof.py"),"finish",str(root/"hud"),str(selection),str(root/"g0"),"parallel",source,str(root/"hud-deep-comparison.json")],check=True)
        finally:subprocess.run(["git","worktree","remove","--force",str(old)],check=True)
    subprocess.run([sys.executable,"scripts/analyze_hud_candidates.py",str(root/"g0"),"parallel","1",source,str(root/"pitwall-hud-comparison.json")],check=True)
    plan=plan_screen(root/"rust-raw",root/"screen",source,bundle_sha,apks,status,artifacts)
    require(plan["rerun"],"no missing/failed Rust shards to repair")
    if checkpoint_id:
        plan=restore_checkpoint(repo,checkpoint_id,root,plan,source,bundle_sha,apks,run_id,contract_sha,artifacts,tooling)
    prior=read(root/"original-reports"/"rust-feed-complete-comparison"/"summary.json")
    require(prior["source"]==source and prior["bundle"]==bundle_sha and prior["apks"]==apks and
            prior["research_tier"]=="focused" and prior["planned_cases"]==sum(len(rust.cases(j)) for j in expected_jobs().values()),"original Rust report identity mismatch")
    provenance=dict(schema=1,qualification="EXACT_APK_RESEARCH_CONTINUATION_ONLY",
         original_run_id=run_id,original_run_number=meta["run_number"],original_run_attempt=meta["run_attempt"],
         original_source=source,tooling_source=tooling,continuation_run_id=os.environ["GITHUB_RUN_ID"],
         changed_paths=changed,stage_name=stage,bundle=bundle_sha,apks=apks,
         workload_contract_sha256=contract_sha,
         original_g0_worker_artifacts={n:{k:catalog[n][k] for k in ("id","name","digest","size_in_bytes")} for n in g0_names},
         original_jobs=[dict(id=j["id"],name=j["name"],conclusion=j["conclusion"]) for j in jobs],
         original_artifacts=artifacts,original_screen_counts=prior["counts"],
         g0_manifest_sha256={p.parent.name:rust.digest(p) for p in (root/"g0").glob("*/pitwall-shard-manifest.json")},
         hud_summary_sha256=rust.digest(root/"hud-deep-comparison.json"),
         hud_screen_sha256=rust.digest(root/"pitwall-hud-comparison.json"),
         **plan)
    dump(root/"provenance.json",provenance)
    with Path(os.environ["GITHUB_OUTPUT"]).open("a") as f:
        f.write(f"source={source}\nstage_name={stage}\nmatrix="+json.dumps(plan["matrix"],separators=(",",":"))+"\n")
    print(f"Revalidated {len(plan['reused'])} complete original Rust shards; rerun {len(plan['rerun'])}; original APK bytes preserved")


def merge(root,repair,provenance,out):
    root=Path(root);repair=Path(repair);p=read(provenance);out=Path(out)
    require(p["schema"]==1 and p["qualification"]=="EXACT_APK_RESEARCH_CONTINUATION_ONLY","wrong continuation qualification")
    require(p["tooling_source"]==os.environ["GITHUB_SHA"] and p["continuation_run_id"]==os.environ["GITHUB_RUN_ID"],"wrong continuation run identity")
    source,bundle,apks=p["original_source"],p["bundle"],p["apks"]
    wanted=expected_jobs()
    reused=set(p["reused"]);rerun=set(p["rerun"])
    require(reused.isdisjoint(rerun) and reused|rerun==set(wanted) and len(rerun)==len(p["rerun"]),"invalid sealed resume plan")
    workers.flatten(repair)
    require({x.name for x in root.glob("rust-feed-*")}=={"rust-feed-"+jid for jid in reused},"unexpected reused shard inventory")
    require({x.name for x in repair.glob("rust-feed-*")}=={"rust-feed-"+jid for jid in rerun},"unexpected repaired shard inventory")
    for jid in reused:
        checksum=verified_shard(root/("rust-feed-"+jid),wanted[jid],source,bundle,apks)
        require(checksum==p["reused"][jid]["manifest_sha256"],"reused shard changed")
    repairs={}
    for jid in rerun:
        folder=repair/("rust-feed-"+jid)
        repairs[jid]=verified_shard(folder,wanted[jid],source,bundle,apks)
        shutil.move(str(folder),root/folder.name)
    require(rust.report(root,source,out,"focused"),"combined Rust screening incomplete")
    summary=read(out/"summary.json")
    require(summary["bundle"]==bundle and summary["apks"]==apks and summary["source"]==source,"combined identity mismatch")
    p["repair_manifest_sha256"]=repairs
    p["combined_screen_sha256"]=rust.digest(out/"summary.json")
    p["combined_counts"]=summary["counts"]
    p["publication_qualification_counts"]=summary["publication_qualification_counts"]
    dump(out/"continuation-provenance.json",p)


def final(provenance,screen,repeat,repeat_plan,endurance,endurance_plan,decision,hud,hud_screen,out):
    import ci_adaptive as adaptive
    p=read(provenance);source=p["original_source"]
    require(p["tooling_source"]==os.environ["GITHUB_SHA"] and p["continuation_run_id"]==os.environ["GITHUB_RUN_ID"],"wrong final continuation")
    require(p["workload_contract_sha256"]==hashlib.sha256(json.dumps(benchmark_contract(),sort_keys=True,separators=(",",":")).encode()).hexdigest(),
            "final workload contract mismatch")
    require(rust.digest(Path(screen))==p["combined_screen_sha256"] and
            rust.digest(Path(hud))==p["hud_summary_sha256"] and rust.digest(Path(hud_screen))==p["hud_screen_sha256"],"combined or HUD report digest mismatch")
    docs=[read(x) for x in (screen,repeat,repeat_plan,endurance,endurance_plan)]
    actual=read(decision)
    require(adaptive.exact_json(actual)==adaptive.exact_json(adaptive.decision_evidence(*docs,source)),"decision differs from complete stage evidence")
    adaptive.verify_decision(actual,docs[3],source)
    require(actual["bundle"]==p["bundle"] and actual["apks"]==p["apks"],"decision APK identity mismatch")
    require(read(hud)["source"]==source and read(hud)["bundle"]==p["bundle"],"HUD source/bundle mismatch")
    result=dict(qualification="COMPLETE_CONTINUED_EMULATOR_RESEARCH_NOT_PHYSICAL_ACCEPTANCE",
                original_source=source,tooling_source=p["tooling_source"],original_run_id=p["original_run_id"],
                continuation_run_id=p["continuation_run_id"],bundle=p["bundle"],apks=p["apks"],
                reused_shards=len(p["reused"]),rerun_shards=len(p["rerun"]),case_counts=actual["cases"],
                hud_jobs=len(read(hud)["results"]),g0_shards=len(p["g0_manifest_sha256"]),
                provenance=p,decision_sha256=rust.digest(Path(decision)),
                publication_qualification_counts=actual["publication_qualification_counts"],
                physical_acceptance="NOT_ESTABLISHED",
                apk_publication=False)
    dump(out,result)
    print("PASS: exact original APK, complete combined evidence, no physical acceptance or publication")


if __name__=="__main__":
    action,*args=sys.argv[1:]
    {"prepare":prepare,"merge":merge,"final":final}[action](*args)
