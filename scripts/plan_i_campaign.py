#!/usr/bin/env python3
"""Fresh-source Plan I campaign. Exhaustive *supported fixture* coverage.
Physical/protected acceptance is never implied by a software-guest result.
"""
import collections
import json
import os
import sys
from pathlib import Path
import plan_i
import ci_resume
import rust_feed_benchmark as rust
import plan_i_continuous as continuous
import plan_i_evidence as evidence
import plan_i_requirements as requirements

require=rust.require
ASSET=rust.PLAN_I_SPEC
# Exact 1018 canonical decision candidates, extracted from the verified archive.
HISTORICAL=[['phone31', 'sd576', 25, 8, 'BOTH', 'hwui_combined'], ['phone31', 'sd576', 25, 8, 'BOTH', 'native'], ['phone31', 'sd576', 25, 8, 'BOTH', 'engine_raw_combined'], ['phone31', 'sd576', 50, 1, 'BOTH', 'native'], ['phone31', 'sd576', 50, 1, 'BOTH', 'engine'], ['phone31', 'sd576', 50, 4, 'BOTH', 'hybrid_compose_native'], ['phone31', 'sd576', 50, 4, 'BOTH', 'hybrid_native_compose'], ['phone31', 'sd576', 50, 8, 'MAP', 'atlas_instanced'], ['phone31', 'sd576', 50, 8, 'MAP', 'atlas'], ['phone31', 'sd576', 50, 8, 'TOWER', 'hwui_independent'], ['phone31', 'sd576', 50, 8, 'TOWER', 'engine_raw_markers'], ['phone31', 'sd576', 50, 8, 'BOTH', 'hwui_combined'], ['phone31', 'sd576', 50, 8, 'BOTH', 'hybrid_gles_native'], ['phone31', 'sd576', 50, 8, 'BOTH', 'engine_raw_combined'], ['tv31-lowram', 'sd576', 25, 8, 'BOTH', 'native'], ['tv31-lowram', 'sd576', 25, 8, 'BOTH', 'hwui_combined'], ['tv31-lowram', 'sd576', 50, 1, 'BOTH', 'native'], ['tv31-lowram', 'sd576', 50, 4, 'BOTH', 'native'], ['tv31-lowram', 'sd576', 50, 4, 'BOTH', 'engine'], ['tv31-lowram', 'sd576', 50, 8, 'MAP', 'atlas'], ['tv31-lowram', 'sd576', 50, 8, 'MAP', 'engine_raw_full'], ['tv31-lowram', 'sd576', 50, 8, 'TOWER', 'native'], ['tv31-lowram', 'sd576', 50, 8, 'TOWER', 'engine_raw_markers'], ['tv31-lowram', 'sd576', 50, 8, 'BOTH', 'hwui_combined'], ['tv31-lowram', 'sd576', 50, 8, 'BOTH', 'engine'], ['tv31-lowram', 'sd576', 50, 8, 'BOTH', 'native']]
STAGES=("priority_tv","priority_phone","breadth","repeat","endurance")
# User-approved scope: preserve HUD-only and use only 1/4/8 video feeds.
VIDEO_FEEDS=(1,4,8)

def trace_metrics(lines,scope,speeds=("1x","15x"),schema=1):
    import math
    stages={}; ends={}; samples=collections.defaultdict(list); quality={}
    for line in lines:
        if "PLAN_I_STAGE " in line:
            x=rust.fields(line); key=(x["phase"],x["owner"])
            require(key not in stages,"duplicate HUD stage")
            stages[key]=x
        elif "PLAN_I_RAW " in line:
            x=rust.fields(line);key=(x["phase"],x["owner"])
            require(int(x["start"])==len(samples[key]),"HUD raw sequence discontinuity")
            rows=[list(map(int,s.split(":"))) for s in x["values"].split(",")]
            require(all(len(row)==4 and row[0]>=0 and row[1]>=0 for row in rows),"invalid HUD sample")
            samples[key].extend(rows)
        elif "PLAN_I_QUALITY " in line:
            x=rust.fields(line); key=(x["phase"],x["owner"])
            require(key not in quality,"duplicate HUD quality")
            n,bad=int(x["count"]),int(x["failures"])
            total,maximum=float(x["total"]),float(x["max"])
            require(n>0 and 0<=bad<=n and math.isfinite(total) and math.isfinite(maximum) and
                0<=maximum<=total+1e-8 and total<=n*maximum+1e-8*max(1,total),"invalid HUD quality aggregate")
            quality[key]=dict(phase=key[0],owner=key[1],count=n,failures=bad,total=total,max=maximum,mean=total/n)
        elif "PLAN_I_END " in line:
            x=rust.fields(line);require(x["phase"] not in ends,"duplicate HUD phase")
            ends[x["phase"]]=x
    require(set(ends)==set(speeds) and all(k[0] in speeds for k in stages),"missing or extra HUD phases")
    require(set(samples)==set(stages),"raw/stage identity mismatch")
    require(all(k[0] in speeds for k in quality),"unexpected HUD quality phase")
    result=[]
    for phase,end in ends.items():
        phase_stages=[(k,v) for k,v in stages.items() if k[0]==phase]
        require(int(end["owners"])==len(phase_stages) and int(end["elapsedNs"])>0,"HUD phase count")
        require(int(end.get("rejected","0"))==0,"HUD trace owner overflow")
        if schema>=3:
            require(int(end["qualityOwners"])==sum(k[0]==phase for k in quality)<=32,"HUD quality owner count")
        require(end["physicalPresent"]=="UNAVAILABLE","unqualified present claim")
        for key,x in phase_stages:
            raw=samples[key]
            require(len(raw)==int(x["stored"])<=2048 and int(x["count"])>=len(raw)>0,"HUD sample count")
            require(all(a[0]<=b[0] for a,b in zip(raw,raw[1:])),"unordered HUD samples")
            require(all(0<=r[0]<=int(end["elapsedNs"]) and r[2]>=0 for r in raw),"invalid HUD timestamp or dirty count")
            require(int(x["freshMedia"])<=int(x["count"]),"invalid fresh count")
            result.append(dict(phase=phase,owner=key[1],summary=x,
                qualification="DRAW_OR_SUBMIT_PROXY_NOT_SCANOUT"))
        if scope!="OFF":
            require(bool(phase_stages),"HUD active scope without trace")
    result=dict(phases=ends,stages=result,physical_display="UNAVAILABLE",raw_samples="SEALED_LOG")
    if schema>=3:result["quality"]=list(quality.values())
    return result

def additional_hud_evidence(lines,scope):
    import math
    calibration=[rust.fields(l) for l in lines if "PLAN_I_CALIBRATION " in l]
    require(len(calibration)==3 and {x["block"] for x in calibration}=={"0","1","2"},"missing calibration blocks")
    for x in calibration:
        require(int(x["calls"])==2048 and int(x["disabledNs"])>0 and int(x["enabledNs"])>0,"invalid calibration")
        require(x["qualification"]=="TRACE_CALL_MICROBENCHMARK_NOT_FRAME_OVERHEAD","invalid calibration qualification")
    result=dict(calibration=calibration)
    if scope in ("MAP","BOTH"):
        m=rust.one(lines,"PLAN_I_MAP_ORACLE ")
        err=float(m["maxCoordinateError"])
        require(int(m["points"])>0 and int(m["samples"])==31 and math.isfinite(err) and 0<=err<=.05,"map coordinate oracle failed")
        require(m["qualification"]=="SOURCE_COORDINATES_NOT_SCREEN_PIXELS","map oracle qualification")
        result["map_oracle"]=m
    return result

def pilot_inventory():
    # Validate all four scope toggles at every approved feed count in both
    # guest profiles, without launching the full multi-hour campaign.
    jobs=[]
    for profile in rust.PROOF_PROFILES:
        for fps in (25,50):
            for n in VIDEO_FEEDS:
                for scope,candidate in (("OFF",None),("MAP","atlas"),("TOWER","native"),("BOTH","hybrid_gles_native")):
                    control="off" if scope=="OFF" else "compose"
                    j=plan_i.make_job(profile,"sd576",fps,n,scope,"screen","pilot",
                        control_variant=control,plan_i_variants=[control]+([candidate] if candidate else []))
                    j.update(id="pilot-"+j["id"],tier="plan_i_v2",pilot=True)
                    jobs.append(j)
    for profile in rust.PROOF_PROFILES:
        for scope,candidate in (("MAP","atlas"),("TOWER","native"),("BOTH","hybrid_gles_native")):
            j=plan_i.make_job(profile,"hud_only",25,0,scope,"screen","pilot-hud",
                control_variant="compose",plan_i_variants=["compose",candidate])
            j.update(id="pilot-"+j["id"],tier="plan_i_v2",pilot=True)
            jobs.append(j)
        for n in VIDEO_FEEDS:
            j=plan_i.make_job(profile,"sd576",50,n,"BOTH","endurance","pilot-stress",
                control_variant="compose",selected_variant="hybrid_gles_native")
            j.update(id="pilot-"+j["id"],tier="plan_i_v2",pilot=True)
            jobs.append(j)
    for j in jobs:j["protocol"]="short-v1"
    return jobs

def inventory(mode="campaign"):
    require(mode in ("campaign","campaign-pilot"),"invalid campaign mode")
    if mode=="campaign-pilot":return pilot_inventory()
    # Keep all compatible named variants, including diagnostic-only paths,
    # and all supported fixture feed counts. Shared controls are repeated
    # on each matched shard; never compare new metrics to the old APK.
    jobs=[]
    for profile in rust.PROOF_PROFILES:
        for q,f,max_n in plan_i.QUALITIES:
            for n in VIDEO_FEEDS:
                if n>max_n:continue
                for scope in rust.SCOPES:
                    for style,control in plan_i.CONTROL.items():
                        if scope=="OFF":
                            if style!="TRACK":continue
                            control="off"
                        names=[v for v,s in rust.ALL_VARIANTS.items() if scope in s["scopes"] and s.get("map","TRACK")==style and v!=control]
                        if not names and (scope!="OFF" or style!="TRACK"):continue
                        for i in range(0,max(1,len(names)),8):
                            job=plan_i.make_job(profile,q,f,n,scope,"screen",f"{style.lower()}-{i//8+1:02}",
                                   control_variant=control,plan_i_variants=[control,*names[i:i+8]])
                            job["id"]="v2-"+job["id"];job["tier"]="plan_i_v2"
                            jobs.append(job)
        # HUD-only isolates the panels from codec, scene and stitcher load.
        for fps in (25,50):
            for scope in ("MAP","TOWER","BOTH"):
                for style,control in plan_i.CONTROL.items():
                    names=[v for v,s in rust.ALL_VARIANTS.items() if scope in s["scopes"] and s.get("map","TRACK")==style and v!=control]
                    if not names:continue
                    for i in range(0,len(names),8):
                        j=plan_i.make_job(profile,"hud_only",fps,0,scope,"screen",f"{style.lower()}-{i//8+1:02}",
                            control_variant=control,plan_i_variants=[control,*names[i:i+8]])
                        j["id"]="v2-"+j["id"];j["tier"]="plan_i_v2";jobs.append(j)
    # Predeclare mandatory family comparisons and every historical inconclusive
    # workload. Diagnostic-only incomplete map routes never qualify for promotion.
    qualification=set(tuple(x) for x in HISTORICAL)
    for profile in rust.PROOF_PROFILES:
        for fps in (25,50):
            for scope in ("MAP","TOWER","BOTH"):
                for v in ("native","gles","atlas","atlas_instanced","engine",
                          "plan_native_plain","hwui_independent","plan_map_retained",
                          "plan_tower_direct","plan_compose_optimized","hybrid_gles_native",
                          "hybrid_native_gles","engine_raw_markers","engine_raw_full",
                          "engine_raw_combined","hwui_combined"):
                    if scope in rust.ALL_VARIANTS[v]["scopes"]:
                        qualification.add((profile,"sd576",fps,1,scope,v))
    for profile,q,f,n,scope,v in sorted(qualification):
        for kind in ("repeat","endurance"):
            job=plan_i.make_job(profile,q,f,n,scope,kind,v,
                    control_variant=plan_i.CONTROL[rust.ALL_VARIANTS[v].get("map","TRACK")],selected_variant=v)
            job["id"]="v2-"+job["id"];job["tier"]="plan_i_v2";jobs.append(job)
    for j in jobs:j["protocol"]="short-v1"
    require(all(j["feeds"] in (0,*VIDEO_FEEDS) for j in jobs),"out-of-scope feed count")
    require(len(jobs)==len({j["id"] for j in jobs}),"duplicate jobs")
    return jobs

def extended_inventory():
    jobs=inventory()
    for profile in rust.PROOF_PROFILES:
        for fps in (25,50):
            j=plan_i.make_job(profile,"hud_only",fps,0,"OFF","screen","idle",
                control_variant="off",plan_i_variants=["off"])
            j.update(id="v2-"+j["id"],tier="plan_i_v2",protocol="short-v1")
            jobs.append(j)
        # FHD and HD 25fps are exact encoded inputs; mixed 1x main/SD
        # onboard probes exercise actual native mixed geometry. FHD eight
        # remains an explicit unsupported fixture (four camera assets).
        for q,f,counts in (("hd704",25,VIDEO_FEEDS),("fhd1088",25,(1,4)),
                          ("mixed",25,(4,8)),("mixed",50,(4,8))):
            for n in counts:
                for scope in rust.SCOPES:
                    for style,control in plan_i.CONTROL.items():
                        if scope=="OFF":
                            if style!="TRACK":continue
                            control="off"
                        names=[v for v,s in rust.ALL_VARIANTS.items() if scope in s["scopes"] and s.get("map","TRACK")==style and v!=control]
                        if not names and scope!="OFF":continue
                        for i in range(0,max(1,len(names)),8):
                            j=plan_i.make_job(profile,q,f,n,scope,"screen",f"{style.lower()}-{i//8+1:02}",
                                control_variant=control,plan_i_variants=[control,*names[i:i+8]])
                            j.update(id="v2-"+j["id"],tier="plan_i_v2",protocol="short-v1")
                            jobs.append(j)
    from plan_i_gpu import additional_groups
    jobs.extend(additional_groups(jobs))
    require(len({j["id"] for j in jobs})==len(jobs),"extended inventory duplicate")
    return [dict(j,trace_schema=4) for j in jobs]

def stage(j):
    if j.get("pilot"):return "priority_tv" if j["profile_id"]=="tv31-lowram" else "priority_phone"
    if j["kind"] in ("repeat","endurance"):return j["kind"]
    if j["feeds"]==0 or (j["feeds"]==1 and j["quality"]=="sd576"):
        return "priority_tv" if j["profile_id"]=="tv31-lowram" else "priority_phone"
    return "breadth"

def chunks(jobs,limit=256):
    worker_budget_seconds=1800
    if jobs and all(j.get("pilot") for j in jobs):
        grouped=collections.defaultdict(list)
        for j in jobs:grouped[(j["profile_id"],"stress" if j["kind"]=="endurance" else str(j["fps"]))].append(j)
        out=[]
        for (profile,fps),js in sorted(grouped.items()):
            first=js[0]
            out.append(dict(id=f"{profile}-pilot-{fps}",profile_id=profile,api=first["api"],
                target=first["target"],arch=first["arch"],device=first["device"],ram=first["ram"],
                jobs=[j["id"] for j in js],seconds=sum(u["seconds"] for u in continuous.units(js))))
        require(len(out)<=limit,"pilot worker limit")
        return {"include":out}
    profiles=collections.defaultdict(list)
    for j in jobs:profiles[j["profile_id"]].append(j)
    out=[]
    for profile,js in profiles.items():
        units=continuous.units(js)
        # Use enough runners to respect the estimated per-worker budget,
        # instead of launching one emulator for every short group.
        import math
        count=min(len(units),limit//len(profiles),
            max(1,math.ceil(sum(u["seconds"] for u in units)/worker_budget_seconds)))
        bins=[(0,[]) for _ in range(count)]
        for unit in sorted(units,key=lambda u:-u["seconds"]):
            i=min(range(count),key=lambda i:bins[i][0])
            elapsed,items=bins[i]
            bins[i]=(elapsed+unit["seconds"],items+[unit])
        first=js[0]
        for i,(seconds,items) in enumerate(bins):
            out.append(dict(id=f"{profile}-{i:03}",profile_id=profile,api=first["api"],
                            target=first["target"],arch=first["arch"],device=first["device"],ram=first["ram"],
                            jobs=[jid for u in items for jid in u["jobs"]],seconds=seconds))
    require(len(out)<=256 and sum(len(x["jobs"]) for x in out)==len(jobs),"matrix coverage")
    return {"include":out}

def prepare(source,bundle,out,mode="campaign",reuse_manifest=None):
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    jobs=inventory(mode)
    selection=dict(schema=4,mode=mode,tooling=os.environ.get("GITHUB_SHA",source),source=source,bundle=rust.digest(bundle),apks=ci_resume.actual_apks(),
        jobs=jobs,qualification="EMULATOR_RESEARCH_NOT_PHYSICAL_ACCEPTANCE",
        variants=rust.ALL_VARIANTS,incompatibilities=ASSET.get("incompatible_pairs",[]),
        planned_cases=sum(len(rust.cases(j)) for j in jobs),
        continuous_sessions=[session for stage_name in STAGES for session in continuous.sessions([j for j in jobs if stage(j)==stage_name])],
        duration_protocol="short-v1",
        original=dict(run=plan_i.BASE_RUN,source=plan_i.SOURCE,cases=954,
                      disposition="HISTORICAL_DISTINCT_APK_NOT_NEW_METRICS"),
        unresolved=dict(physical="REQUIRES_TCL_AND_S22",protected="REQUIRES_ENTITLED_DEVICE",
            mixed_renditions="FIXTURE_UNAVAILABLE",actual_scanout="NOT_ESTABLISHED",
            full_hardware_counters="NOT_ESTABLISHED"))
    if reuse_manifest:
        reuse=ci_resume.read(reuse_manifest)
        require(reuse["tooling"]==selection["tooling"],"wrong reuse manifest")
        selection["reused_job_provenance"]=reuse["selected"]
    ci_resume.dump(out/"selection.json",selection)
    matrices={s:chunks([j for j in jobs if stage(j)==s]) for s in STAGES}
    for name,m in matrices.items():
        ci_resume.dump(out/(name+".json"),m)
        with open(os.environ["GITHUB_OUTPUT"],"a") as f:f.write(name+"="+json.dumps(m,separators=(",",":"))+"\n")
    print(json.dumps(dict(jobs=len(jobs),cases=selection["planned_cases"],
          stages={s:dict(groups=sum(len(x["jobs"]) for x in m["include"]),workers=len(m["include"]),
              estimated_seconds=sum(x["seconds"] for x in m["include"])) for s,m in matrices.items()})))

def read_plan(path,source,bundle=None):
    p=ci_resume.read(path)
    require(p["schema"]==4 and p["source"]==source and p["variants"]==rust.ALL_VARIANTS and
            p["jobs"]==inventory(p["mode"]),"campaign plan changed")
    require(p["duration_protocol"]=="short-v1" and p["planned_cases"]==sum(len(rust.cases(j)) for j in p["jobs"]),"campaign inventory mismatch")
    require(p["continuous_sessions"]==[session for stage_name in STAGES for session in continuous.sessions([j for j in p["jobs"] if stage(j)==stage_name])],"session inventory drift")
    if bundle is not None:
        require(p["bundle"]==rust.digest(bundle) and p["apks"]==ci_resume.actual_apks(),"campaign APK mismatch")
    return p

def run(selection,worker,stage_name,out,source,bundle):
    plan=read_plan(selection,source,bundle)
    matrix=chunks([j for j in plan["jobs"] if stage(j)==stage_name])
    w=next(x for x in matrix["include"] if x["id"]==worker)
    lookup={j["id"]:j for j in plan["jobs"]}
    passed=True
    continuous.install()
    worker_jobs=set(w["jobs"])
    assigned=[s for s in plan["continuous_sessions"] if set(s["jobs"])<=worker_jobs]
    grouped={jid for s in assigned for jid in s["jobs"]}
    require(grouped=={jid for jid in worker_jobs if continuous.eligible(lookup[jid])},"session assignment mismatch")
    for session in assigned:
        try:
            continuous.run_session(session,lookup,out,source,bundle,plan["apks"])
        except Exception as exc:
            print("CONTINUOUS FAILED",session["id"],str(exc),flush=True)
            passed=False
            # Never pretend a broken session completed; preserve original raw
            # files and allow unrelated healthy sessions to continue.
            if rust.emulator_gone():break
    for jid in w["jobs"]:
        if jid in grouped:continue
        j=lookup[jid]
        passed=rust.run_job(j,Path(out)/("rust-feed-"+jid),source,bundle,prepared=True,reset_packages=True) and passed
    return passed

def parse_hud_only(directory,job,case):
    stem=case["id"]; result=(directory/(stem+".txt")).read_text(errors="replace")
    require(result.splitlines().count("OK (1 test)")==1 and not any(s in result for s in ("FAILURES!!!","WATCHDOG_TIMEOUT","PROCESS_RETURN_CODE=")),"HUD-only instrumentation failed")
    lines=(directory/(stem+".log")).read_text(errors="replace").splitlines()
    row=rust.one(lines,"PLAN_I_HUD_RESULT ")
    require(row["variant"]==case["variant"] and row["scope"]==job["scope"] and int(row["fps"])==job["fps"] and row["players"]==row["decoders"]=="0","HUD-only identity")
    require(int(row["requestedPhaseMs"])==rust.phase_ms(job,case),"HUD phase duration mismatch")
    spec=rust.ALL_VARIANTS[case["variant"]]
    require(row["mapBackend"]==spec["mapBackend"] and row["towerBackend"]==spec["towerBackend"],"HUD-only backend mismatch")
    activation,issues=rust.activation(row,spec,job["scope"])
    retired=rust.one(lines,"PLAN_I_HUD_RETIRED ")
    mem=[rust.fields(l) for l in lines if "PLAN_I_HUD_MEMORY " in l]
    require(len(mem)==6*len(rust.speeds(job)) and all(k in retired for k in rust.REQUIRED_MEM),"HUD-only memory evidence missing")
    trace=trace_metrics(lines,job["scope"],rust.speeds(job),job.get("trace_schema",1))
    require(all(int(x["elapsedNs"])>=rust.phase_ms(job,case)*1000000 for x in trace["phases"].values()),"HUD phase too short")
    require(int(row["peakPssKiB"])>=max(int(m["pssKiB"]) for m in mem),"HUD-only peak")
    result=dict(status="PASS",activation=activation,activation_issues=issues,route="HUD_ONLY",
        hardwareProof="NO_CODEC",metrics=row,memory_samples=mem,terminal=retired,hud_trace=trace,
        **({"hud_oracles":additional_hud_evidence(lines,job["scope"])} if job.get("trace_schema",1)>=2 else {}))
    if job.get("trace_schema",1)>=4:
        from plan_i_gpu import parse
        gpu=parse(lines,row,spec,job["scope"])
        result["gpu_owners"]=gpu
        if gpu["issues"]:
            result["activation"]="PARTIAL_OR_UNSUPPORTED"
            result["activation_issues"]=sorted(set(issues+gpu["issues"]))
    return result

def collect_results(raw,p,jobs,origin_by_worker=None):
    source=p["source"]
    origin_by_worker=origin_by_worker or {}
    expected={j["id"]:j for j in jobs};seen=set();results=[];errors=[]
    all_lookup={j["id"]:j for j in p["jobs"]}
    session_inventory={s["id"]:s for s in p["continuous_sessions"]}
    parsed_sessions={};session_hashes={};observation_ids=set()
    for path in sorted(Path(raw).glob("*/rust-feed-*/shard.json")):
        try:
            d=ci_resume.read(path);j=d["job"];jid=j["id"]
            require(jid in expected and jid not in seen and j==expected[jid],"unexpected or duplicate group")
            seen.add(jid)
            require(d["source"]==source and d["bundle"]==p["bundle"] and d["apks"]==p["apks"] and d["emulator"] is True,"wrong measured identity")
            require(d["guest"]==rust.validate_guest(path.parent,j["profile_id"]),"wrong guest")
            cases=rust.cases(j)
            session_id=d.get("continuous")
            session=None
            if session_id:
                session=session_inventory[session_id]
                require(jid in session["jobs"] and d["schema"]==2,"wrong continuous group")
                directory=path.parent.parent/session_id
                cache_key=str(directory)
                if cache_key not in parsed_sessions:
                    seal=ci_resume.read(directory/"session.json")
                    require(seal["source"]==source and seal["bundle"]==p["bundle"] and seal["apks"]==p["apks"] and
                            seal["guest"]==d["guest"] and seal["session"]==session and seal["raw"]==continuous.file_hashes(directory),
                            "continuous raw/session identity mismatch")
                    parsed_sessions[cache_key]=continuous.parse_session(directory,session,all_lookup)
                    session_hashes[cache_key]=seal["raw"]
            elif continuous.eligible(j):raise ValueError("missing continuous proof")
            require(d["expected"]==cases and len(d["records"])==len(cases),"wrong group inventory")
            for i,c in enumerate(cases):
                try:
                    rec=d["records"][i]
                    require(rec["case"]==c and rec["status"] in continuous.COMPLETE_STATUSES,"failed or missing case")
                    if session is not None:
                        measured=parsed_sessions[cache_key][continuous.state(j,c)]
                    else:
                        require(rec["raw"]=={ext:rust.digest(path.parent/(c["id"]+"."+ext)) for ext in ("txt","log")},"raw digest mismatch")
                        measured=rust.parse_case(path.parent,j,c)
                    require(all(rec[k]==v for k,v in measured.items()),"sealed measurement mismatch")
                    if session is not None:observation_ids.add(measured["observation_id"])
                    raw_digest=session_hashes[cache_key] if session is not None else rec["raw"]
                    origin=dict(provenance=origin_by_worker.get(path.parent.parent.name,{}),worker=path.parent.parent.name,group=jid)
                    if session is not None:origin["group"]=session["id"]
                    if measured["status"]==continuous.CAPABILITY_STATUS:
                        require(session is not None and measured["measurement_protocol"]=="SOURCE_ADMISSION_ONLY","invalid negative capability")
                        origin["group"]=measured["observation_id"]
                    results.append(dict(job=j,case=c,**measured,
                        evidence_key=evidence.case_key(j,c),
                        observation_key=evidence.observed_key(dict(case=c,**measured),source,p["apks"],p["bundle"],
                            d["guest"],raw_digest,origin),
                        raw_digest=raw_digest,guest=d["guest"],origin=origin,hud_metrics=evidence.hud_metrics(measured)))
                except Exception as ex:results.append(dict(job=j,case=c,status="FAIL",error=str(ex)))
        except Exception as ex:errors.append(str(ex))
    emitted={(r["job"]["id"],r["case"]["id"]) for r in results}
    for jid,j in sorted(expected.items()):
        for c in rust.cases(j):
            if (jid,c["id"]) not in emitted:
                results.append(dict(job=j,case=c,status="FAIL" if jid in seen else "MISSING",
                    error="GROUP_VALIDATION_FAILED" if jid in seen else "NO_RAW_GROUP"))
    return results,errors,observation_ids

def report(raw,selection,source,out,stage_name=None,worker=None):
    p=read_plan(selection,source)
    out=Path(out);out.mkdir(parents=True,exist_ok=True)
    jobs=[j for j in p["jobs"] if not stage_name or stage(j)==stage_name]
    if worker is not None:
        require(stage_name is not None,"worker requires stage")
        assigned=next(w for w in chunks(jobs)["include"] if w["id"]==worker)
        jobs=[j for j in jobs if j["id"] in assigned["jobs"]]
    results,errors,observation_ids=collect_results(raw,p,jobs)
    counts=dict(collections.Counter(r["status"] for r in results))
    acts=dict(collections.Counter(r["activation"] for r in results if r["status"]=="PASS"))
    summary=dict(mode=p["mode"],tooling=p.get("tooling",source),duration_protocol=p["duration_protocol"],
        endurance_qualification="TWO_MINUTE_1X_STRESS_NOT_LONG_DURATION_THERMAL_OR_LEAK_PROOF",source=source,bundle=p["bundle"],apks=p["apks"],planned=sum(len(rust.cases(j)) for j in jobs),
        counts=counts,activation=acts,errors=errors,results=results,physical="NOT_ESTABLISHED",
        qualification="RESEARCH_ONLY",architecture_decision="NOT_READY",apk_publication=False,
        requirements=requirements.ledger(results))
    summary.update(evidence.comparison_report(jobs,results,HISTORICAL))
    summary["coverage_ledger"]=[dict(job=r["job"]["id"],case=r["case"]["id"],
        key=evidence.case_key(r["job"],r["case"]),status=r["status"],
        activation=r.get("activation","NOT_EXECUTED"),observation=r.get("observation_key"),
        physical="NOT_ESTABLISHED") for r in results]
    summary["reused_job_provenance"]=p.get("reused_job_provenance",{})
    summary["reused_worker_provenance"]={f.parent.name:ci_resume.read(f) for f in Path(raw).glob("*/reuse-origin.json")}
    summary["unique_continuous_observations"]=len(observation_ids)
    summary["unique_passed_observations"]=len(observation_ids)+sum(r["status"]=="PASS" and "observation_id" not in r for r in results)
    summary["logical_case_references_are_not_independent_observations"]=True
    ci_resume.dump(out/"summary.json",summary)
    print(json.dumps({k:summary[k] for k in ("planned","counts","activation","errors")}))
    return not errors and counts.get("PASS",0)==summary["planned"]==len(results)

def main():
    cmd,*args=sys.argv[1:]
    if cmd=="prepare":prepare(*args)
    elif cmd=="run":sys.exit(0 if run(*args) else 1)
    elif cmd=="report":sys.exit(0 if report(*args) else 1)
    elif cmd=="inventory":
        jobs=inventory()
        print(json.dumps(dict(groups=len(jobs),cases=sum(len(rust.cases(j)) for j in jobs),
            stages={s:sum(len(rust.cases(j)) for j in jobs if stage(j)==s) for s in STAGES})))
    else:raise ValueError(cmd)
if __name__=="__main__":main()
