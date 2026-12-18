#!/usr/bin/env python3
"""Plan I staged, exact-original-APK research. Never a promotion or release.

Stage A reuses the accepted 1015/1018 APK for historical-schema coverage
gaps, with fresh matched controls and full measurement durations. New
HUD-visible metrics and new renderer variants require a different APK
and independent controls; they cannot be manufactured from old logs.
"""
import collections
import csv
import hashlib
import json
import os
from pathlib import Path
import sys
import subprocess
import zipfile

import ci_adaptive
import ci_resume
import rust_feed_benchmark as rust

SOURCE = "a60078073ee42600a95c57f1025ed21a8e3f3fca"
BASE_TOOLING = "d08ca00aab533766e6e96008819e459cee1957f4"
BASE_RUN = 46925122143
STAGE_NAME = "g0-encrypted-stage-46889432032-1"
BUNDLE = "ee0534b24165fb2aa525c19a2ce16c5513a6a7c59554670c8eb9cae832a85457"
APKS = {"benchmark": "1a60a2f0b01aa8404721b8d1bd7564d750639de2b4f3252f2c90f8c5dcf6068d",
        "debug": "42c1aa825a57a600e4b26ea41276c9a272d110cd08e9f208535e4aafc560df9b",
        "tests": "fb988383b21aedc9221d00d19915834004a396fa23d2cf3c2ca98ec26b4e20e1"}
ARTIFACTS = {
    "screen": (15629189429, "rust-feed-complete-comparison", "f71f938ac600373bef98aa10c8d275a1890a38977419422313d770851f55ad69"),
    "adaptive": (15633567844, "rust-adaptive-comparison", "150959484d3985a561584d0ed272b30848ab6bed042fc79477769a0275e06194"),
    "endurance": (15635930938, "rust-endurance-comparison", "975730fcb837c9c7bed019191da13cd53a6c13d06c1bcd72d97e3de2baa7c288"),
    "decision": (15636027087, "pitwall-combined-continuation-decision", "ddcaf5631971e99b00bcd42e5d3cefd26631cf76e3dc3300dd27fc94d0cf74fc"),
}
STAGE_ARTIFACT = (15629393528, STAGE_NAME, "4eb69f7b8df50cfa4ab5e4b7fd13c8f4768b63b45d023a944f5b78fc48fa93af")
QUALITIES = (("sd576",25,8),("sd576",50,8),("hd704",50,8),("fhd1088",50,4))
CONTROL = {"TRACK":"compose","EDGE":"compose_edge","PIT":"compose_pit"}
PHASES = ("priority-tv","priority-phone","activation-gaps","missing-endurance",
          "tv-sd25","tv-sd50","tv-hd50","tv-fhd50",
          "phone-sd25","phone-sd50","phone-hd50","phone-fhd50")
REQUIREMENTS = [f"{group}-{i:02}" for group,n in (("HUD",7),("B972",13),("R4",8)) for i in range(1,n+1)]
# These are explicit outstanding measurement/implementation obligations, not
# zero values. In particular legacy OVERLAY_5S counts are not displayed FPS.
BLOCKERS = {
    "no_video": "Existing fixture always attaches a player; dedicated HUD-only test required.",
    "native_plain": "NATIVE is View plus RenderNode; independent direct View comparison requires new test switch.",
    "optimized_compose": "Retained foreground path exists, but is not in the sealed Rust variant asset.",
    "mixed_backends": "Only combinations in the exact APK variant asset are runnable; additional ordered pairs and flags require new admission/fixture proof.",
    "damage_swappy": "Exact APK explicitly admits damage and Swappy mutually exclusively; combined activation not a valid current mask.",
    "mixed_quality_25fps_hd_fhd": "Exact fixture has uniform SD25/50, HD50 and FHD50 up to four; other source/quality cases require validated fixture and codec support.",
    "hud_motion_fps": "Raw stage counters and swap/present support are proxies; revision-correlated per-panel physical present and motion error not established.",
    "tower_latency": "Existing stage timings cannot prove changed-row event-to-visible latency or all dirty-row counts.",
    "physical": "SwiftShader guest is not TCL/S22 hardware, protected playback, HWC, actual display, thermal or power acceptance.",
    "full_requirements": "28 per-ID correctness/performance gates need exact-source review and any missing targeted proof; this delta is not a requirement sign-off.",
}
require = rust.require

def key(job, variant):
    return (job["profile_id"],job["quality"],job["fps"],job["feeds"],job["scope"],variant)

def load(folder):
    folder=Path(folder)
    return [json.loads((folder/name/"summary.json").read_text()) for name in ("screen","adaptive","endurance")]+[
        json.loads((folder/"decision"/"decision-evidence.json").read_text())]

def verify_baseline(screen, adaptive, endurance, decision):
    all_rows=[]
    for doc, count in zip((screen,adaptive,endurance),(562,352,40)):
        require(doc["source"]==SOURCE and doc["bundle"]==BUNDLE and doc["apks"]==APKS,"baseline identity mismatch")
        require(doc["planned_cases"]==len(doc["results"])==count and doc["counts"]=={"PASS":count} and not doc["errors"],"incomplete baseline")
        for r in doc["results"]:
            require(r["status"]=="PASS" and r["case"] in rust.cases(r["job"]) and
                    rust.publication_label(r)==rust.LIVE_BOTH,"invalid baseline row")
        all_rows.extend(doc["results"])
    require(len({(r["job"]["id"],r["case"]["id"]) for r in all_rows})==954,"duplicate historical rows")
    ci_adaptive.validate_summary(screen,SOURCE,"focused",rust.matrix("focused")["include"])
    require(decision["source"]==SOURCE and decision["bundle"]==BUNDLE and decision["apks"]==APKS and
            decision["status"]=="PHYSICAL_ACCEPTANCE_REQUIRED" and len(decision["coverage"])==88 and
            len(decision["candidates"])==26,"wrong canonical decision")
    require(sum(c["active"] for c in decision["coverage"])==472 and
            sum(c["screen_cases"] for c in decision["coverage"])==562,"coverage drift")
    require(sum(not c["endurance"] for c in decision["candidates"])==7,"missing endurance inventory drift")
    require(sum(r["activation"]=="PARTIAL_OR_UNSUPPORTED" for r in screen["results"])==90,"activation drift")

def make_job(profile,quality,fps,feeds,scope,kind,suffix,**extra):
    api,target,arch,device,ram=rust.PROFILES[profile]
    return dict(id=f"plan-i-{profile}-{quality}-{fps}fps-{feeds}feed-{scope.lower()}-{kind}-{suffix}",
                profile_id=profile,quality=quality,fps=fps,feeds=feeds,scope=scope,kind=kind,
                api=api,target=target,arch=arch,device=device,ram=ram,tier="plan_i",**extra)

def screen_jobs(profile,quality,fps,feeds,scope,variants=None):
    names=[n for n,v in ((x["id"],x) for x in rust.SPEC["variants"]) if scope in v["scopes"]]
    if variants is not None:
        require(set(variants)<=set(names),"invalid requested gap")
        names=[n for n in names if n in variants]
    if scope=="OFF":
        return [make_job(profile,quality,fps,feeds,scope,"screen","off",control_variant="off",plan_i_variants=["off"])] if names else []
    jobs=[]
    for style,control in CONTROL.items():
        group=[n for n in names if rust.VARIANTS[n].get("map","TRACK")==style and n!=control]
        if not group and control not in names:continue
        for i in range(0,max(1,len(group)),5):
            jobs.append(make_job(profile,quality,fps,feeds,scope,"screen",f"{style.lower()}-{i//5+1:02}",
                          control_variant=control,plan_i_variants=[control,*group[i:i+5]]))
    return jobs

def missing_endurance(decision):
    jobs=[]
    for c in decision["candidates"]:
        if c["endurance"]:continue
        p,q,f,n,s=c["workload"];v=c["variant"]
        jobs.append(make_job(p,q,f,n,s,"endurance",v,control_variant=CONTROL[rust.VARIANTS[v].get("map","TRACK")],selected_variant=v))
    require(len(jobs)==7,"missing endurance count")
    return jobs

def history_index(screen):
    result=collections.defaultdict(list)
    for r in screen["results"]:
        result[key(r["job"],r["case"]["variant"])].append(r)
    return result

def full_inventory(screen):
    historical=history_index(screen)
    rows=[]
    for p in rust.PROOF_PROFILES:
        for q,f,max_feeds in QUALITIES:
            for n in range(1,max_feeds+1):
                for scope in rust.SCOPES:
                    for v,spec in ((x["id"],x) for x in rust.SPEC["variants"]):
                        if scope not in spec["scopes"]:continue
                        matches=historical.get((p,q,f,n,scope,v),[])
                        rows.append(dict(profile=p,quality=q,fps=f,feeds=n,scope=scope,variant=v,
                            map_backend=spec["mapBackend"],tower_backend=spec["towerBackend"],requested_features=spec,
                            prior_active=sum(r["activation"] in ci_adaptive.ACTIVE_STATES for r in matches),
                            prior_partial=sum(r["activation"]=="PARTIAL_OR_UNSUPPORTED" for r in matches),
                            historical_cases=[r["job"]["id"]+"/"+r["case"]["id"] for r in matches],
                            schema="HISTORICAL_VIDEO_AND_STAGE_PROXY",physical="NOT_ESTABLISHED",
                            new_hud_metrics="REQUIRED"))
    require(len(rows)==5488 and len({(r["profile"],r["quality"],r["fps"],r["feeds"],r["scope"],r["variant"]) for r in rows})==len(rows),"inventory drift")
    return rows

def select(phase,screen,decision):
    require(phase in PHASES,"unknown Plan I phase")
    jobs=[]
    if phase in ("priority-tv","priority-phone"):
        p="tv31-lowram" if phase.endswith("tv") else "phone31"
        for f in (25,50):
            for s in rust.SCOPES:jobs.extend(screen_jobs(p,"sd576",f,1,s))
        # The first dispatch closes all seven known sustained gaps too.
        if phase=="priority-tv":jobs+=missing_endurance(decision)
    elif phase=="missing-endurance":jobs=missing_endurance(decision)
    elif phase=="activation-gaps":
        groups=collections.defaultdict(set)
        for r in screen["results"]:
            if r["activation"]=="PARTIAL_OR_UNSUPPORTED" and not (r["job"]["quality"]=="sd576" and r["job"]["feeds"]==1):
                k=key(r["job"],r["case"]["variant"]);groups[k[:-1]].add(k[-1])
        for k,names in sorted(groups.items()):jobs.extend(screen_jobs(*k,names))
    else:
        device,tier=phase.split("-")
        p="tv31-lowram" if device=="tv" else "phone31"
        q,f,max_feeds={"sd25":QUALITIES[0],"sd50":QUALITIES[1],"hd50":QUALITIES[2],"fhd50":QUALITIES[3]}[tier]
        hist=history_index(screen)
        for n in range(2 if q=="sd576" else 1,max_feeds+1):
            for s in rust.SCOPES:
                # Only genuinely unscreened existing-schema cases; activation gaps have their own stage.
                # Fresh controls accompany missing candidates; old controls
                # never get spliced into a new paired comparison.
                names=[v for v,spec in ((x["id"],x) for x in rust.SPEC["variants"]) if s in spec["scopes"] and
                       not hist.get((p,q,f,n,s,v),[])]
                jobs.extend(screen_jobs(p,q,f,n,s,names))
    require(0<len(jobs)<=256 and len({j["id"] for j in jobs})==len(jobs),"invalid Actions stage inventory")
    return jobs

def check_source(tooling):
    require(ci_resume.git("rev-parse","HEAD")==tooling,"wrong checkout")
    subprocess.run(["git","merge-base","--is-ancestor",SOURCE,tooling],check=True)
    changed=ci_resume.git("diff","--name-only","--no-renames",SOURCE,tooling).splitlines()
    allowed=ci_resume.SAFE_CHANGES|{"scripts/plan_i.py","scripts/test_plan_i.py"}
    require(all(p in allowed or p.startswith("docs/") for p in changed),"measured APK source changed; cannot reuse")
    # Exact original stage runner and current legacy candidate spec retained.
    return changed

def pinned_artifact(repo, record):
    aid,name,sha=record
    item=ci_resume.api(f"repos/{repo}/actions/artifacts/{aid}")
    require(item["id"]==aid and item["name"]==name and item["digest"]=="sha256:"+sha and
            not item["expired"],"missing or changed pinned artifact: "+name)
    return item

def prepare(repo,phase,tooling,out):
    out=Path(out);out.mkdir(parents=True,exist_ok=False)
    changed=check_source(tooling)
    run=ci_resume.api(f"repos/{repo}/actions/runs/{BASE_RUN}")
    require(run["conclusion"]=="success" and run["head_sha"]==BASE_TOOLING,"wrong completed continuation")
    provenance={}
    for name,record in ARTIFACTS.items():
        provenance[name]=ci_resume.download(repo,pinned_artifact(repo,record),out/"baseline"/name)
    pinned_artifact(repo,STAGE_ARTIFACT)
    screen,adaptive,endurance,decision=load(out/"baseline")
    verify_baseline(screen,adaptive,endurance,decision)
    jobs=select(phase,screen,decision)
    counts=collections.Counter(j["kind"] for j in jobs)
    rows=full_inventory(screen)
    plan=dict(schema=1,source=SOURCE,bundle=BUNDLE,apks=APKS,tooling=tooling,phase=phase,
              qualification="PLAN_I_STAGE_A_HISTORICAL_SCHEMA_ONLY_NOT_PHYSICAL_ACCEPTANCE",
              jobs=jobs,prior_artifacts=provenance,source_diff=changed,stage_artifact=STAGE_ARTIFACT,
              prior_cases=954,planned_cases=sum(len(rust.cases(j)) for j in jobs),
              planned_shards=len(jobs),planned_by_kind=dict(counts),
              measurement_seconds=sum(rust.phase_ms(j,c)*2//1000 for j in jobs for c in rust.cases(j)),
              outstanding=BLOCKERS,requirements={r:"REVALIDATION_REQUIRED" for r in REQUIREMENTS})
    ci_resume.dump(out/"selection.json",plan)
    ci_resume.dump(out/"coverage.json",rows)
    with (out/"coverage.csv").open("w",newline="") as f:
        cols=["profile","quality","fps","feeds","scope","variant","map_backend","tower_backend","prior_active","prior_partial","physical","new_hud_metrics"]
        writer=csv.DictWriter(f,fieldnames=cols,extrasaction="ignore");writer.writeheader();writer.writerows(rows)
    return plan

def verify_selection(plan,tooling):
    require(plan["source"]==SOURCE and plan["bundle"]==BUNDLE and plan["apks"]==APKS and
            plan["tooling"]==tooling and plan["phase"] in PHASES,"wrong stage selection")
    require(plan["planned_shards"]==len(plan["jobs"])==len({j["id"] for j in plan["jobs"]}) and
            plan["planned_cases"]==sum(len(rust.cases(j)) for j in plan["jobs"]),"selection inventory mismatch")

def run(selection,jid,out,bundle,tooling):
    plan=ci_resume.read(selection);verify_selection(plan,tooling)
    require(rust.digest(bundle)==BUNDLE and ci_resume.actual_apks()==APKS,"wrong original encrypted bundle/APK bytes")
    job=next(j for j in plan["jobs"] if j["id"]==jid)
    return rust.run_job(job,out,SOURCE,bundle,reset_packages=True)

def report(root,selection,out,tooling):
    plan=ci_resume.read(selection);verify_selection(plan,tooling)
    passed=rust.report(root,SOURCE,out,"adaptive",selection)
    out=Path(out);summary=ci_resume.read(out/"summary.json")
    # Preserve the actual reported stage windows. These are neither per-panel
    # displayed FPS nor event-to-visible latency, and windows can be partial.
    windows=[]
    for row in summary["results"]:
        if row["status"]!="PASS":continue
        job,case=row["job"],row["case"]
        path=Path(root)/("rust-feed-"+job["id"])/(case["id"]+".log")
        for line in path.read_text(errors="replace").splitlines():
            if "OVERLAY_5S owner=" not in line:continue
            fields=rust.fields(line)
            windows.append(dict(shard=job["id"],case=case["id"],profile=job["profile_id"],
                  variant=case["variant"],scope=job["scope"],owner=fields.get("owner"),fields=fields,
                  qualification="STAGE_WINDOW_PROXY_NOT_VISIBLE_FPS"))
    ci_resume.dump(out/"hud-stage-windows.json",windows)
    ci_resume.dump(out/"plan-i-stage-status.json",dict(
        qualification=plan["qualification"],physical="NOT_ESTABLISHED",
        source=SOURCE,tooling=tooling,bundle=BUNDLE,phase=plan["phase"],planned=plan["planned_cases"],
        observed=summary["counts"],activation=dict(collections.Counter(r["activation"] for r in summary["results"] if r["status"]=="PASS")),
        raw_stage_windows=len(windows),outstanding=BLOCKERS,requirements=plan["requirements"],
        architecture_decision="NOT_READY",apk_publication=False))
    return passed

def main():
    action,*args=sys.argv[1:]
    if action=="prepare":
        plan=prepare(*args)
        # Small output: job configs only; baseline evidence stays in artifacts.
        matrix={"include":ci_adaptive.schedule(plan["jobs"])}
        with open(os.environ["GITHUB_OUTPUT"],"a") as f:f.write("matrix="+json.dumps(matrix,separators=(",",":"))+"\n")
        print(json.dumps({k:plan[k] for k in ("phase","planned_cases","planned_shards","measurement_seconds")}))
    elif action=="run":sys.exit(0 if run(*args) else 1)
    elif action=="report":sys.exit(0 if report(*args) else 1)
    else:raise ValueError(action)

if __name__=="__main__":main()
