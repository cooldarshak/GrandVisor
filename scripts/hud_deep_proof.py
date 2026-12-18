"""Exact-bundle second-stage HUD proof; no new compilation or release."""
import json
import math
from analyze_hud_candidates import flow_metrics, matched_flow
import contextlib
import re
import sys
from pathlib import Path
from statistics import median
from emulator_shards import PROFILES, HUD_SHARDS, FULL_SHARDS, digest, require, validate_guest, verify
from analyze_hud_candidates import LABELS, activation, compare, read_rows, stats, backend_matrix

RATES = (25, 50)
RATE_METRICS = ("submitted_1x_per_s", "submitted_15x_per_s")

def control_trial(family, chosen):
    if family in ("full25","full50"): return ((chosen-1)//5)*5+1
    if family in ("coord25","coord50") and chosen==3: return 4
    return 2 if family in ("atlas25", "atlas50") and chosen > 2 else 1

def validate_requested_candidate(row, family, trial):
    """Verify the measured trial actually requested the selected implementation.

    Runtime fallback is retained as evidence and assessed separately by
    activation(); a missing or different request is a corrupt proof record.
    """
    truth = lambda value: str(value).lower()
    if family.startswith(("atlas", "coord")):
        coord = family.startswith("coord")
        expected = {
            "atlasRequested": (coord and trial!=4) or (not coord and trial!=1),
            "instancingRequested": trial == 3,
            "damageRequested": not coord and trial == 4,
            "coordinatedRequested": coord and trial in (2,3),
            "hints": not coord and trial == 5,
            "rawRequested": not coord and trial == 6,
            "swappyRequested": not coord and trial == 7,
            "fineTower": (coord and trial==3) or (not coord and trial==8),
        }
        require(all(row.get(key) == truth(value) for key, value in expected.items()),
                "wrong deep candidate request")
        if coord:
            backend="NATIVE" if trial==4 else "GLES"
            require(row.get("mapBackend")==row.get("towerBackend")==backend,"wrong combined renderer reference")
    elif family in ("full25","full50"):
        index=trial-1
        pairs=(("COMPOSE","COMPOSE"),("COMPOSE","NATIVE"),("NATIVE","COMPOSE"),("NATIVE","NATIVE"),("GLES","GLES"))
        require(0<=index<15 and row.get("map")==("TRACK","EDGE","PIT")[index//5] and (row.get("mapBackend"),row.get("towerBackend"))==pairs[index%5] and row.get("hints")=="false","wrong matched renderer request")
    elif family.startswith("surface"):
        require(row.get("panelStrategy") == str(trial - 1), "wrong deep panel request")
    elif family.startswith("raw"):
        require(row.get("fullRawRequested") == truth(trial != 1) and
                row.get("combinedRaw") == truth(trial == 3), "wrong deep raw request")
    else:
        raise ValueError("unknown deep candidate family")

def shortlist(comparisons, scope, fps):
    """Choose a candidate for more testing, never a performance winner.

    Preserve the existing repeated trials even when no candidate improves.
    A least-bad candidate is explicitly marked exploratory, never a winner.
    Pixel and physical-device acceptance remain separate for every candidate.
    """
    active = []
    for c in comparisons:
        if c["scope"] != scope or not c["proof"].endswith(str(fps)):
            continue
        if not c["activation"].startswith("ACTIVE") or c.get("flow_and_fixture_matched") is not True:
            continue
        a, b = c["control_metrics"], c["candidate_metrics"]
        if any(a[k] <= 0 for k in RATE_METRICS):
            continue
        beneficial = (all(b[k] >= a[k] for k in RATE_METRICS) and
            any(b[k] > a[k] for k in RATE_METRICS) and
            b["pss_after_mib"] <= a["pss_after_mib"] and
            (a.get("peak_pss_mib") is None or b.get("peak_pss_mib") is None or
             b["peak_pss_mib"] <= a["peak_pss_mib"]))
        active.append((c, beneficial))
    if not active:
        return None
    def score(item):
        c, beneficial = item
        a, b = c["control_metrics"], c["candidate_metrics"]
        return (beneficial, min(b[k] / a[k] for k in RATE_METRICS),
                -(b["pss_after_mib"] - a["pss_after_mib"]), c["proof"], c["candidate"])
    c, beneficial = max(active, key=score)
    chosen = next(i for i, name in LABELS[c["proof"]].items() if name == c["candidate"])
    return c["proof"], chosen, beneficial

def make_job(profile,kind,family,scope,chosen,fps,suffix=""):
    api,target,arch,device,ram=PROFILES[profile]
    return dict(id=f"{profile}-{kind}-{scope.lower()}-{fps}{suffix}",profile_id=profile,
                api=api,target=target,arch=arch,device=device,ram=ram,
                kind=kind,family=family,scope=scope,chosen=chosen,source_fps=fps)


def thermal_jobs():
    # Fixed controls are independent of the screening shortlist.
    return [make_job(profile,"thermal",f"atlas{fps}","MAP",5,fps)
            for profile in ("phone31","tv31-lowram") for fps in RATES]


def thermal_selection(source,bundle):
    return dict(source=source,bundle=digest(bundle),include=thermal_jobs(),decisions=[])


def select(root, layout, source):
    with contextlib.redirect_stdout(sys.stderr):
        verify(root, layout, True, source)
    manifests = [(p.parent,json.loads(p.read_text())) for p in Path(root).glob("*/pitwall-shard-manifest.json")]
    bundle = manifests[0][1]["bundle"]
    jobs = []
    decisions = []
    for profile in ("phone31","tv31-lowram"):
        rows = [r for p,m in manifests if m["profile"]==profile and
                m["mode"] in (("full",) if layout=="serial" else HUD_SHARDS)
                for r in read_rows(p)]
        comparisons=compare(rows)
        backends=backend_matrix([r for p,m in manifests if m["profile"]==profile and m["mode"] in (("full",) if layout=="serial" else FULL_SHARDS) for r in read_rows(p)])
        def add(kind,family,scope,chosen,fps,suffix=""):
            jobs.append(make_job(profile,kind,family,scope,chosen,fps,suffix))
        for fps in RATES:
            candidates={}
            for scope in ("MAP","TOWER","BOTH"):
                selected=shortlist(comparisons,scope,fps)
                status = ("SHORTLIST_FOR_REPEAT_ONLY" if selected and selected[2] else
                    "EXPLORATORY_REPEAT_NO_SCREENING_GAIN" if selected else "NO_ACTIVE_SCREENING_CANDIDATE")
                decisions.append(dict(profile_id=profile,scope=scope,source_fps=fps,
                    status=status,
                    family=selected[0] if selected else None,chosen=selected[1] if selected else None))
                if selected:
                    candidates[scope]=selected[:2]
                    add("repeat",selected[0],scope,selected[1],fps)
            # Repeat combined engine vs native even if the screening pair is not shortlisted.
            # If either feature falls back, repeated result stays NOT_A_WIN.
            if any(r.get("proof")==f"coord{fps}" and r.get("trial")=="3" for r in rows) and candidates.get("BOTH")!=(f"coord{fps}",3):
                add("repeat",f"coord{fps}","BOTH",3,fps,"-combined-native")
            # These controls remain mandatory even if screening finds no candidate.
            add("thermal",f"atlas{fps}","MAP",5,fps)
            family,chosen=candidates.get("BOTH",(f"surface{fps}",1))
            add("endurance",family,"BOTH",chosen,fps)
            for scope in ("MAP","TOWER","BOTH"):
                for map_mode in ("TRACK","EDGE","PIT"):
                    options=[r for r in backends if r["proof"]==f"full{fps}" and r["scope"]==scope and r["map"]==map_mode and r["matched"] and r["trial"]!=r["baseline_trial"]]
                    if not options: continue
                    def score(r):
                        a,b=r["control_metrics"],r["metrics"]
                        rates=[b[k]/a[k] if a[k]>0 else 0 for k in RATE_METRICS]
                        return (all(x>=1 for x in rates) and b["pss_after_mib"]<=a["pss_after_mib"],min(rates),-b["pss_after_mib"],-r["trial"])
                    selected=max(options,key=score)
                    add("repeat",f"full{fps}",scope,selected["trial"],fps,"-backend-"+map_mode.lower())
    require([j for j in jobs if j["kind"]=="thermal"]==thermal_jobs(),"thermal selection drift")
    return dict(source=source,bundle=bundle,include=jobs,decisions=decisions)

MEMORY_FIELDS = ["pssKiB","platformGraphicsKiB","platformNativeHeapKiB","platformJavaHeapKiB","jvmUsedBytes","nativeHeapAllocatedBytes","nativeEngineReservedBytes","nativeFragmentCapacityBytes","nativeFragmentLiveCapacityBytes","nativeFragmentPeakCapacityBytes","nativeEnginePeakPayloadBytes","nativeCompactTimingBytes","nativeCompactCoordinateBytes","nativeCompactCoordinateWindowOwners","nativeCompactCoordinateWindowIndexBytes","nativeCompactCoordinateWindowLogicalSamples","nativeCompactCoordinateWindowSpans","nativeCompactTelemetryBytes","nativeCompactDirectTimingBytes","nativeCompactWindowOwners","nativeCompactWindowIndexBytes","nativeCompactWindowLogicalSamples","nativeCompactWindowSpans","nativeCompactSnapshotDeltaBytes","nativeCompactSnapshotDeltaRows","nativeCompactRegistryPayloadBytes","nativePositionBindingOwners","nativePositionBindingVectorBytes","nativeFloorBindingOwners","nativeFloorBindingVectorBytes","nativeCircuitOwners","nativeCircuitPayloadBytes","nativeHudOwners","nativeHudResidentTextures","nativeHudTexturePayloadBytes","nativeHudCpuGeometryVectorBytes","nativeHudVboExtentBytes","media3AllocatorOwners","media3InUseBytes","media3FreePoolBytes","media3PendingRetirements","media3UnverifiedRetirements","sceneGraphicsOwners","scenePendingRetirements","sceneUnverifiedRetirements","sceneEglContexts","sceneEglWindows","sceneCaptureQueues","sceneDecoderTextures","sceneCaptureTextures","speculativeForecastBytes","foregroundForecastBytes","optionalForecastLimitBytes","optionalForecastRemainingBytes","fragmentAdmissionHeadroomBytes","hudRasterBytes","hudRasterPinnedBytes","hudRasterCapBytes","hudRasterCapEntries","hudGpuOwnerCap","hudGpuReservedOwners","hudGpuReservedBytes","hudGeometryReservedBytes","hudWorkers","hudQuarantinedWorkers","replayCoreDiskFiles","replayCoreDiskBytes","replayPreviewDiskFiles","replayPreviewDiskBytes","externalCodecGpu"]
def validate_memory_samples(lines,row):
    samples={}
    for line in lines:
        if "PitwallOverlayTrial" not in line or " memoryTrial=" not in line:
            continue
        v=dict(re.findall(r"(\w+)=([^\s]+)",line))
        if v.get("memoryTrial")!=row["trial"]:
            continue
        require(v.get("memorySchema")=="1" and all(v.get(k)==row.get(k) for k in
            ("proof","scope","runKind","block","fixtureSha256")),"unmatched memory evidence")
        name=v.get("memorySample")
        require(name in ("before","after","sampledPeak") and name not in samples,"duplicate/invalid memory sample")
        require(all(k in v for k in MEMORY_FIELDS),"missing memory field")
        require(v["externalCodecGpu"] in ("NOT_MEASURED","UNAVAILABLE"),"unsupported external codec accounting")
        for k in MEMORY_FIELDS:
            if k=="externalCodecGpu":continue
            require(v[k].upper()=="UNAVAILABLE" or v[k].isdigit(),"invalid memory field "+k)
        samples[name]={k:v[k] for k in MEMORY_FIELDS}
    require(set(samples)=={"before","after","sampledPeak"},"missing process memory samples")
    for name,key in (("before","pssBeforeKiB"),("after","pssAfterKiB"),("sampledPeak","peakPssKiB")):
        require(samples[name]["pssKiB"]==row[key],"PSS/sample identity mismatch")
    return samples

def block_ids(job):
    return list(range(1,7)) if job["kind"]=="repeat" else [1,2] if job["kind"]=="thermal" else [0]


def execution_plan(jobs):
    """Split only independent thermal pairs; never split a candidate/control pair.
    Repeat groups stay on one guest for consistent six-block comparison.
    Endurance runs stay continuous and unchanged.
    """
    parts=[]
    for job in jobs:
        blocks=block_ids(job)
        if job["kind"]=="thermal":
            parts.extend(dict(job,id=job["id"]+f"-block{block}",logical_id=job["id"],blocks=[block]) for block in blocks)
        else:
            parts.append(dict(job,logical_id=job["id"],blocks=blocks))
    require(len(parts)<=256 and len({p["id"] for p in parts})==len(parts),"invalid HUD execution inventory")
    return schedule(parts)


def rows_for(root,job,blocks=None):
    root=Path(root)
    blocks=block_ids(job) if blocks is None else list(blocks)
    require(bool(blocks) and len(set(blocks))==len(blocks) and set(blocks)<=set(block_ids(job)),"wrong deep block selection")
    expected_files={f"block-{b}.{ext}" for b in blocks for ext in ("txt","log")}
    require({p.name for p in root.glob("block-*")}==expected_files,"wrong deep block inventory")
    groups=[]
    for block in blocks:
        raw=(root/f"block-{block}.txt").read_text()
        require(len(re.findall(r"(?m)^OK \(1 test\)\s*$",raw))==1 and not re.search(r"FAILURES!!!|INSTRUMENTATION_FAILED|INSTRUMENTATION_ABORTED|Process crashed",raw),"instrumentation footer missing or failed")
        lines=(root/f"block-{block}.log").read_text().splitlines()
        rows=[dict(re.findall(r"(\w+)=([^\s]+)",l)) for l in lines
              if "PitwallOverlayTrial" in l and " fixture=" in l]
        chosen=job["chosen"]; kind=job["kind"]; family=job["family"]
        control=control_trial(family,chosen)
        order=[chosen] if kind=="endurance" else [control,chosen]
        if kind in ("repeat","thermal") and block%2==0: order.reverse()
        require([int(r["trial"]) for r in rows]==order,"wrong deep candidate/order")
        for r in rows:
            require((r["runKind"],r["proof"],r["scope"],int(r["block"]),int(r["chosen"]))==
                (kind,family,job["scope"],block,chosen),"wrong deep identity")
            validate_requested_candidate(r,family,int(r["trial"]))
            fps=job["source_fps"]
            require(fps in RATES and family.endswith(str(fps)),"wrong deep source rate")
            require(r["fixture"]==f"22drivers_22rows_clear_atlas{fps}" and r["sourceFps"]==str(fps) and
                r["correlationOwned"]=="true","wrong deep fixture")
            duration={"repeat":30000,"thermal":300000,"endurance":300000}[kind]
            for phase in ("1x","15x"):
                require(int(r["videoPhase"+phase+"Ms"])>=duration and
                    int(r["videoSubmitted"+phase])>=2 and int(r["videoCodecCallbacks"+phase])>=2,"truncated/stalled deep trial")
            require(int(r["peakPssKiB"])>=max(int(r["pssBeforeKiB"]),int(r["pssAfterKiB"])),"invalid PSS peak")
            if kind!="repeat": require(int(r["minChunkSubmissions"])>=2,"stalled sustained trial")
            require(int(r["seeks"])==(100 if kind=="endurance" else 0),"wrong seek count")
            display=float(r["displayHz"])
            require(math.isfinite(display) and (display==-1 or display>0),"invalid display rate")
            for phase in ("1x","15x"):
                flow=flow_metrics(r,phase,required=True)
                require(flow["Fresh"]>=2,"no actual fresh GL flow")
            require(bool(re.fullmatch(r"[0-9a-f]{64}",r.get("fixtureSha256",""))),"missing exact fixture digest")
            stats(r)
            r["memorySamples"]=validate_memory_samples(lines,r)
        if len(rows)==2:
            require(rows[0]["fixtureSha256"]==rows[1]["fixtureSha256"],"different fixture bytes")
            for phase in ("1x","15x"):
                a,b=(int(r["videoPhase"+phase+"Ms"]) for r in rows)
                require(abs(a-b)<=max(1000,min(a,b)*0.05),"unmatched phase duration")
        if kind=="endurance":
            storage=[dict(re.findall(r"(\w+)=([^\s]+)",line)) for line in lines if "soakReplayStorageSchema=1 " in line]
            require(len(storage)==1 and storage[0]["replayPreviewDiskFiles"].isdigit() and 0<int(storage[0]["replayPreviewDiskFiles"])<=12 and storage[0]["replayPreviewDiskBytes"].isdigit() and 0<int(storage[0]["replayPreviewDiskBytes"])<=16*1024*1024,"missing/bounded replay soak storage evidence")
            for r in rows: r["replayStorage"]=storage[0]
        if kind in ("thermal","endurance"):
            terminal=[dict(re.findall(r"(\w+)=([^\s]+)",line)) for line in lines if "memoryTerminalSchema=1 " in line]
            require(len(terminal)==1 and all(k in terminal[0] for k in MEMORY_FIELDS),"missing terminal owner sample")
            require(all(terminal[0].get(k)==str(v) for k,v in (("proof",family),("scope",job["scope"]),("runKind",kind),("block",block))),"wrong terminal owner sample identity")
            for r in rows: r["terminalMemory"]=terminal[0]
        groups.append(rows)
    return groups

def seal(root,selection,job_id,bundle):
    root=Path(root); s=json.loads(Path(selection).read_text())
    part=next(p for p in execution_plan(s["include"]) if p["id"]==job_id)
    job=next(j for j in s["include"] if j["id"]==part["logical_id"])
    require(digest(bundle)==s["bundle"],"different APK bundle")
    rows_for(root,job,part["blocks"])
    guest=validate_guest(root,job["profile_id"])
    data=dict(schema=2,part=part,job=job,source=s["source"],bundle=s["bundle"],guest=guest,
              files={p.name:digest(p) for p in root.glob("block-*")})
    (root/"deep-manifest.json").write_text(json.dumps(data,sort_keys=True)+"\n")

def summarize(groups,job):
    chosen=job["chosen"]; family=job["family"]; kind=job["kind"]
    measurements=[]; deltas=[]; active=True
    regression_blocks=[]
    display_mismatch=False
    for rows in groups:
        by={int(r["trial"]):r for r in rows}
        candidate=by[chosen]
        status=activation(candidate,family,chosen)
        active &= status.startswith("ACTIVE") or status=="CONTROL" and kind=="endurance"
        entry=dict(activation=status,metrics=stats(candidate),peak_pss_kib=int(candidate["peakPssKiB"]),
            max_thermal=int(candidate["maxThermal"]),energy_delta_nwh=candidate["energyDeltaNWh"],
            seeks=int(candidate["seeks"]),display_hz=float(candidate["displayHz"]),
            physical_presentation=candidate.get("physicalPresentation","UNAVAILABLE"),
            memory_samples=candidate.get("memorySamples"),terminal_memory=candidate.get("terminalMemory"),replay_storage=candidate.get("replayStorage"),peak_scope="SAMPLED_PROCESS_PSS")
        if kind!="endurance":
            control=control_trial(family,chosen)
            c=by[control]; a=stats(c); b=stats(candidate)
            active &= activation(c,family,control) in ("ACTIVE","CONTROL","CONTROL_NATIVE_REFERENCE")
            entry["control"]=a
            entry["control_memory_samples"]=c.get("memorySamples")
            entry["control_peak_pss_kib"]=int(c["peakPssKiB"])
            entry["control_energy_delta_nwh"]=c["energyDeltaNWh"]
            entry["control_max_thermal"]=int(c["maxThermal"])
            entry["control_display_hz"]=float(c["displayHz"])
            entry["control_physical_presentation"]=c.get("physicalPresentation","UNAVAILABLE")
            require(all(a[k]>0 for k in RATE_METRICS),"nonpositive control submission rate")
            delta={k:100*(b[k]/a[k]-1) for k in RATE_METRICS}
            deltas.append(delta)
            regressions=[k for k in RATE_METRICS if b[k]<a[k]]
            if not matched_flow(c,candidate):
                regressions.append("flow_or_fixture_not_matched")
            for phase in ("1x","15x"):
                old,new=flow_metrics(c,phase),flow_metrics(candidate,phase)
                if old is None or new is None:continue
                for metric in ("PendingRepeat","NoImage","Unavailable","LongGaps"):
                    if new[metric]>old[metric]:
                        regressions.append("flow_"+metric+"_"+phase)
            if entry["peak_pss_kib"]>entry["control_peak_pss_kib"]:
                regressions.append("peak_pss_kib")
            if int(candidate["pssAfterKiB"])>int(c["pssAfterKiB"]):
                regressions.append("settled_pss_kib")
            if (not math.isfinite(entry["display_hz"]) or not math.isfinite(entry["control_display_hz"]) or
                    entry["display_hz"]<=0 or entry["control_display_hz"]<=0 or
                    abs(entry["display_hz"]-entry["control_display_hz"])>0.1):
                display_mismatch=True
                regressions.append("display_rate_not_matched")
            if kind=="thermal":
                if entry["max_thermal"]<0 or entry["control_max_thermal"]<0:
                    regressions.append("thermal_unavailable")
                elif entry["max_thermal"]>entry["control_max_thermal"]:
                    regressions.append("thermal_regression")
                try:
                    energy,control_energy=(int(entry[k]) for k in ("energy_delta_nwh","control_energy_delta_nwh"))
                    if min(energy,control_energy)<0: regressions.append("energy_unavailable")
                    elif energy>control_energy: regressions.append("energy_regression")
                except (TypeError,ValueError): regressions.append("energy_unavailable")
            entry["paired_regressions"]=regressions
            entry["paired_change_pct"]=delta
            if regressions:
                regression_blocks.append(dict(block=len(measurements)+1,metrics=regressions))
        measurements.append(entry)
    paired_medians={k:median(d[k] for d in deltas) for k in deltas[0]} if deltas else {}
    # Conservative shortlist evidence only. A speed increase on one block
    # cannot erase another block's regression or an unmeasured display.
    # This does not establish visual parity, device acceptance or promotion.
    repeat_eligible=(kind=="repeat" and len(deltas)==6 and active and not regression_blocks
        and any(v>0 for v in paired_medians.values()))
    return dict(job=job,fully_active=active,measurements=measurements,
                median_paired_change_pct=paired_medians,regression_blocks=regression_blocks,
                display_rate_matched=not display_mismatch if deltas else None,
                repeated_no_regression_gain=repeat_eligible,
                physical_acceptance="NOT_ESTABLISHED",
                conclusion=("REPEATED_EMULATOR_GAIN_NOT_A_WIN_OR_PHYSICAL_ACCEPTANCE" if repeat_eligible else
                    "REPEATED_EMULATOR_EVIDENCE_NOT_A_WIN_OR_PHYSICAL_ACCEPTANCE" if active else
                    "UNSUPPORTED_OR_MIXED_NO_ACCEPTANCE"))

def finish(root,selection,screen,layout,source,output):
    s=json.loads(Path(selection).read_text())
    require(s==select(screen,layout,source),"selection not reproducible from sealed screen")
    wanted={j["id"]:j for j in s["include"]}
    parts={p["id"]:p for p in execution_plan(s["include"])}
    seen=set(); groups={jid:{} for jid in wanted}; guests={jid:{} for jid in wanted}
    for p in Path(root).glob("*/deep-manifest.json"):
        d=json.loads(p.read_text()); part=d["part"]; ident=part["id"]
        require(d.get("schema")==2 and ident in parts and part==parts[ident] and ident not in seen,"unexpected/duplicate deep job")
        job=wanted[part["logical_id"]]
        require(d["job"]==job,"wrong logical deep job")
        require(p.parent.name=="hud-deep-"+ident and d["source"]==source and d["bundle"]==s["bundle"],"wrong deep source/bundle")
        require(d["guest"]==validate_guest(p.parent,job["profile_id"]),"wrong guest")
        require(d["files"]=={f.name:digest(f) for f in p.parent.glob("block-*")},"deep digest mismatch")
        rows=rows_for(p.parent,job,part["blocks"])
        for block,group in zip(part["blocks"],rows):
            require(block not in groups[job["id"]],"duplicate deep block")
            groups[job["id"]][block]=group
            guests[job["id"]][block]=d["guest"]
        seen.add(ident)
    require(seen==set(parts),"missing deep proof")
    found={}
    for jid,job in wanted.items():
        blocks=block_ids(job)
        require(set(groups[jid])==set(blocks),"missing deep block")
        found[jid]=summarize([groups[jid][b] for b in blocks],job)
        found[jid]["execution_topology"]="INDEPENDENT_GUEST_PER_MATCHED_THERMAL_PAIR" if job["kind"]=="thermal" else "SINGLE_GUEST_LOGICAL_GROUP"
        found[jid]["block_guests"]=guests[jid]
    Path(output).write_text(json.dumps(dict(source=source,bundle=s["bundle"],
        decisions=s["decisions"],results=found),indent=2)+"\n")

def schedule(jobs):
    # Long thermal jobs run first instead of waiting behind two waves
    # of repeat jobs. Keep the exact selection and all paired blocks intact.
    weights={"thermal":20,"repeat":15,"endurance":12}
    return sorted(jobs,key=lambda j:(-weights[j["kind"]],j["source_fps"],j["profile_id"],j["id"]))


if __name__=="__main__":
    action,*a=sys.argv[1:]
    if action=="select":
        result=select(*a[:3]); Path(a[3]).write_text(json.dumps(result,sort_keys=True)+"\n")
        print("matrix="+json.dumps({"include":execution_plan([j for j in result["include"] if j["kind"]!="thermal"])},separators=(",",":")))
    elif action=="thermal-matrix":
        print(json.dumps({"include":execution_plan(thermal_jobs())},separators=(",",":")))
    elif action=="thermal-selection":
        source,bundle,out=a
        Path(out).write_text(json.dumps(thermal_selection(source,bundle),sort_keys=True)+"\n")
    elif action=="seal": seal(*a)
    elif action=="finish": finish(*a)
    else: raise ValueError(action)
