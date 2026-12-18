"""Read sealed trial logs; isolate like-for-like candidate comparisons.

This reports submission rates, not display FPS or physical acceptance.
Never rank an unsupported, mixed/fallback or unmeasured candidate as a win.
One screening pair cannot establish causality or sustained performance.
"""
import argparse
import json
import math
import re
from pathlib import Path
from emulator_shards import verify

LABELS = {
    "atlas50": {1:"individual GLES textures",2:"atlas",3:"atlas + ES3 instancing",
                4:"atlas + partial damage",5:"atlas + ADPF",6:"atlas + independent raw marker surface",
                7:"atlas + Swappy",8:"atlas + fine tower regions"},
    "coord50": {1:"independent atlas tickers",2:"coordinated atlas tickers",3:"combined atlas + ES3 instancing + fine tower + coordinator",4:"native RenderNode reference"},
    "surface50": {1:"complete panel window control",2:"independent complete panel SurfacePackage",3:"combined complete panel SurfacePackage"},
    "raw50": {1:"window GLES markers and Compose panel control",2:"complete independent raw panels",3:"one combined raw GLES panel"},
}
COUNTER = {("atlas50",2):"atlasFrames",("atlas50",3):"instancedFrames",
           ("atlas50",4):"damagedFrames",("atlas50",5):"hintedFrames",
           ("coord50",2):"coordinatedTicks",("coord50",3):"instancedFrames",("atlas50",6):"rawViews",
           ("atlas50",7):"swappyFrames",("atlas50",8):"fineFrames",
           ("surface50",2):"panelDraws",("surface50",3):"panelDraws",("raw50",2):"fullRawViews",("raw50",3):"fullRawViews"}

for _family in ("atlas","coord","surface","raw"):
    LABELS[_family+"25"]=dict(LABELS[_family+"50"])
for (_proof,_trial),_counter in list(COUNTER.items()):
    COUNTER[_proof.replace("50","25"),_trial]=_counter

def number(row,key):
    return int(row[key])

def optional_number(row, key):
    value=row.get(key)
    if value is None or value.upper()=="UNAVAILABLE":
        return None
    n=int(value)
    return None if n < 0 else n

def flow_metrics(row, phase, required=False):
    if row.get("flowSchema") is None:
        if required:
            raise ValueError("missing actual GL flow evidence")
        return None
    if row["flowSchema"]!="1":
        raise ValueError("unknown GL flow schema")
    keys=("Fresh","LayoutRepeat","PendingRepeat","Deferred","NoImage","Unavailable","LongGaps","MaxGapNs","TailNs")
    values={k:int(row["flow"+k+phase]) for k in keys}
    if any(v<0 for v in values.values()) or values["LongGaps"]>max(0,values["Fresh"]-1):
        raise ValueError("invalid GL flow counters")
    low,high=(float(row["flow"+k+phase]) for k in ("MinHz","MaxHz"))
    if not all(math.isfinite(v) for v in (low,high)) or not ((low==high==-1) or 0<low<=high):
        raise ValueError("invalid measured display range")
    values["MinHz"],values["MaxHz"]=low,high
    return values

def matched_flow(a,b):
    # Missing older data is not zero. Display mode changes within either
    # phase or a mismatch between paired phases cannot support a win.
    for phase in ("1x","15x"):
        x,y=flow_metrics(a,phase),flow_metrics(b,phase)
        if x is None or y is None:
            return False
        if min(x["MinHz"],y["MinHz"])<=0 or max(x["MaxHz"],y["MaxHz"])-min(x["MinHz"],y["MinHz"])>.1:
            return False
    return a.get("fixtureSha256")==b.get("fixtureSha256") and bool(re.fullmatch(r"[0-9a-f]{64}",a.get("fixtureSha256","")))

def stats(row):
    result={}
    for phase in ("1x","15x"):
        elapsed=number(row,"videoPhase"+phase+"Ms")
        flow=flow_metrics(row,phase)
        if flow is not None:
            for key in ("Fresh","LayoutRepeat","PendingRepeat","Deferred","NoImage","Unavailable","LongGaps","MaxGapNs","TailNs","MinHz","MaxHz"):
                result["flow_"+key+"_"+phase]=flow[key]
        count=optional_number(row,"compositorCount"+phase)
        delay=optional_number(row,"compositorMaxDelayNs"+phase)
        evidence=row.get("compositorEvidence"+phase,"UNAVAILABLE")
        if evidence not in ("UNAVAILABLE","CLEAR_EGL_TIMESTAMP") or (evidence=="CLEAR_EGL_TIMESTAMP") != bool(count):
            raise ValueError("invalid clear compositor attribution")
        result["compositor_count_"+phase]=count
        result["compositor_max_delay_ms_"+phase]=delay/1e6 if count and delay is not None else None
        if elapsed<=0: raise ValueError("nonpositive measurement")
        result["submitted_"+phase+"_per_s"]=round(number(row,"videoSubmitted"+phase)*1000/elapsed,3)
        result["codec_"+phase+"_per_s"]=round(number(row,"videoCodecCallbacks"+phase)*1000/elapsed,3)
        latched=optional_number(row,"latch"+phase)
        result["latched_"+phase+"_per_s"]=None if latched is None else round(latched*1000/elapsed,3)
    elapsed=number(row,"elapsedMs")
    if elapsed<=0: raise ValueError("nonpositive total measurement")
    result["cpu_core_pct"]=round(number(row,"cpuMs")*100/elapsed,2)
    result["pss_before_mib"]=round(number(row,"pssBeforeKiB")/1024,2)
    result["pss_after_mib"]=round(number(row,"pssAfterKiB")/1024,2)
    result["window_p95_ms"]=None if number(row,"p95Ns")<0 else round(number(row,"p95Ns")/1e6,3)
    result["window_gpu_p95_ms"]=None if number(row,"gpuP95Ns")<0 else round(number(row,"gpuP95Ns")/1e6,3)
    swaps=number(row,"overlaySwaps")
    for key in ("overlaySwaps","overlayDrawCalls","overlayUploads","atlasFrames","cpuMs","pssBeforeKiB","pssAfterKiB","videoSubmitted1x","videoSubmitted15x","videoCodecCallbacks1x","videoCodecCallbacks15x"):
        if number(row,key)<0: raise ValueError("negative observed count: "+key)
    native_reference=row["proof"] in ("coord25","coord50") and row.get("trial")=="4" and row.get("mapBackend")==row.get("towerBackend")=="NATIVE"
    if swaps<=0 and not native_reference and row["proof"] not in ("surface50","surface25","full25","full50"): raise ValueError("missing overlay swap evidence")
    result["draw_calls_per_swap"]=round(number(row,"overlayDrawCalls")/swaps,3) if swaps else None
    result["uploads_per_swap"]=round(number(row,"overlayUploads")/swaps,3) if swaps else None
    result["atlas_fraction"]=round(number(row,"atlasFrames")/swaps,4) if swaps else None
    result["overlay_swaps"]=swaps
    # Independent HUD producer timestamps, not video/display FPS. Older
    # artifacts and unsupported devices have no usable physical HUD evidence.
    supported=optional_number(row,"hudPresentSupported")
    result["hud_present_supported"]=supported
    if supported is not None and supported not in (0,1):
        raise ValueError("invalid HUD present capability")
    counts={key:optional_number(row,"hudPresent"+key) for key in
            ("Requested","Completed","Invalid","QueryFailed","Expired","IdFailed","MaxDelayNs")}
    if supported==1:
        if any(v is None for v in counts.values()):
            raise ValueError("missing HUD presentation evidence")
        terminal=sum(counts[k] for k in ("Completed","Invalid","QueryFailed","Expired"))
        if counts["Requested"]>swaps or terminal>counts["Requested"]:
            raise ValueError("inconsistent HUD presentation attribution")
        result["hud_present_completed"]=counts["Completed"]
        result["hud_present_unresolved"]=counts["Requested"]-terminal
        result["hud_present_invalid"]=counts["Invalid"]
        result["hud_present_failed"]=counts["QueryFailed"]+counts["IdFailed"]
        result["hud_present_expired"]=counts["Expired"]
        result["hud_present_max_delay_ms"]=round(counts["MaxDelayNs"]/1e6,3) if counts["Completed"] else None
    else:
        if any(v for v in counts.values() if v is not None):
            raise ValueError("unsupported HUD reported presentation counts")
        for key in ("completed","unresolved","invalid","failed","expired","max_delay_ms"):
            result["hud_present_"+key]=None
    for counter,metric in (("damagedFrames","damage_fraction"),("instancedFrames","instanced_fraction"),
                           ("hintedFrames","hinted_fraction"),("swappyFrames","swappy_fraction")):
        count=optional_number(row,counter)
        if count is not None and count>swaps:
            raise ValueError("overlay activation exceeds swapped frames: "+counter)
        result[metric]=round(count/swaps,4) if count is not None and swaps>0 else None
    incremental=optional_number(row,"incrementalUploads")
    result["incremental_uploads_per_swap"]=round(incremental/swaps,3) if incremental is not None and swaps>0 else None
    # Maxima are per worker, not simultaneous process/driver allocation.
    for counter,metric in (("maxWorkerTextureBytes","max_worker_logical_texture_mib"),
                           ("maxWorkerUploadScratchBytes","max_worker_upload_scratch_mib")):
        amount=optional_number(row,counter)
        if amount is not None and amount>4*1024*1024:
            raise ValueError("HUD worker allocation exceeds logical budget: "+counter)
        result[metric]=round(amount/(1024*1024),4) if amount is not None else None
    peak=optional_number(row,"peakPssKiB")
    if peak is not None and peak<max(number(row,"pssBeforeKiB"),number(row,"pssAfterKiB")):
        raise ValueError("invalid peak PSS")
    result["peak_pss_mib"]=None if peak is None else round(peak/1024,2)
    # A zero/unreported graphics PSS from the emulator is not a measurement
    # of zero graphics allocation. Keep unknown values out of deltas.
    graphics=optional_number(row,"graphicsAfterKiB")
    result["graphics_after_mib"]=round(graphics/1024,2) if graphics else None
    frames=optional_number(row,"frames")
    missed=optional_number(row,"deadlineMisses")
    if frames is not None and missed is not None and missed>frames:
        raise ValueError("window deadline misses exceed measured frames")
    result["window_deadline_miss_fraction"]=round(missed/frames,4) if frames and missed is not None else None
    return result

def activation(row,proof,trial):
    swaps=number(row,"overlaySwaps")
    if proof in ("full25","full50"):
        return "CONTROL" if (trial-1)%5==0 else "ACTIVE_RENDERER_FIXTURE"
    if proof in ("coord25","coord50") and trial==4:
        if swaps!=0 or row.get("mapBackend")!="NATIVE" or row.get("towerBackend")!="NATIVE":
            raise ValueError("invalid native reference")
        return "CONTROL_NATIVE_REFERENCE"
    if proof in ("coord25","coord50") and trial==3:
        if swaps<=0 or number(row,"instancedFrames")==0 or number(row,"fineFrames")==0 or number(row,"coordinatedTicks")==0:
            return "NOT_ACTIVE"
        return "ACTIVE_COMBINED_ENGINE" if number(row,"atlasFrames")==number(row,"instancedFrames")==swaps and number(row,"atlasFallbackFrames")==0 else "MIXED_ACTIVATION"
    if trial==1:
        if row.get("atlasRequested")=="true" and (swaps<=0 or number(row,"atlasFallbackFrames")!=0 or number(row,"atlasFrames")!=swaps):
            return "MIXED_ATLAS_FALLBACK"
        return "CONTROL"
    count=number(row,COUNTER[proof,trial])
    if proof in ("surface50","surface25","raw50","raw25"):
        # Match the instrumentation's complete-panel owner inventory. A
        # positive draw count from only one panel is not a BOTH activation.
        scope=row["scope"]
        if scope not in ("MAP","TOWER","BOTH"):
            raise ValueError("invalid panel scope")
        if trial==3 and scope!="BOTH":
            raise ValueError("combined panel requires BOTH scope")
        expected=2 if scope=="BOTH" and trial==2 else 1
        if count<=0: return "NOT_ACTIVE"
        if proof.startswith("surface"):
            owners=number(row,"panelActive")
            return "ACTIVE_EMBEDDED_PANEL" if owners==expected and number(row,"panelArea")>0 else "MIXED_ACTIVATION"
        return "ACTIVE_COMPLETE_RAW" if count==expected and swaps>0 else "MIXED_ACTIVATION"
    if count<=0: return "NOT_ACTIVE"
    # A partial update is expected only on frames with a small changed region.
    # Even then, report duty cycle; no inference from presence alone.
    if number(row,"atlasFallbackFrames")>0: return "MIXED_ATLAS_FALLBACK"
    if trial==4 and proof in ("atlas50","atlas25"): return "ACTIVE_DAMAGE"
    if trial==6 and proof in ("atlas50","atlas25"): return "ACTIVE_RAW_MARKERS"
    if trial==8 and proof in ("atlas50","atlas25"): return "ACTIVE_FINE_REGIONS" if count==swaps else "MIXED_ACTIVATION"
    if proof in ("coord50","coord25"): return "ACTIVE_COORDINATOR"
    return "ACTIVE" if count==swaps else "MIXED_ACTIVATION"

def compare(rows):
    indexed={}
    for row in rows:
        proof=row.get("proof")
        if proof not in LABELS: continue
        key=(proof,row["scope"],int(row["trial"]))
        if key in indexed: raise ValueError("duplicate trial "+str(key))
        indexed[key]=row
    result=[]
    for (proof,scope,trial),row in sorted(indexed.items()):
        if trial==1 or (proof in ("coord25","coord50") and trial==4): continue
        baseline=4 if proof in ("coord25","coord50") and trial==3 else 1 if proof in ("coord50","surface50","coord25","surface25","raw50","raw25") or trial==2 else 2
        control=indexed[proof,scope,baseline]
        a,b=stats(control),stats(row)
        status=activation(row,proof,trial)
        control_status=activation(control,proof,baseline)
        if control_status not in ("CONTROL","ACTIVE","CONTROL_NATIVE_REFERENCE"):
            status="CONTROL_NOT_FULLY_ACTIVE"
        delta={key:round(b[key]-a[key],3) for key in a if a[key] is not None and b[key] is not None}
        result.append(dict(proof=proof,scope=scope,candidate=LABELS[proof][trial],
            control=LABELS[proof][baseline],activation=status,control_activation=control_status,
            candidate_metrics=b,control_metrics=a,delta=delta,
            candidate_active_count=number(row,COUNTER[proof,trial]),
            control_physical_presentation=control.get("physicalPresentation","UNAVAILABLE"),
            candidate_physical_presentation=row.get("physicalPresentation","UNAVAILABLE"),
            flow_and_fixture_matched=matched_flow(control,row),
            conclusion="SCREENING_ONLY_NO_ACCEPTANCE"))
    return result

def read_rows(directory):
    for p in sorted(directory.glob("pitwall-overlay-production-*.txt")):
        for line in p.read_text().splitlines():
            if "PitwallOverlayTrial" in line and " fixture=" in line:
                yield dict(re.findall(r"(\w+)=([^\s]+)",line))

def backend_matrix(rows):
    indexed={}
    for r in rows:
        if r.get("proof") not in ("full25","full50"): continue
        key=(r["proof"],r["scope"],int(r["trial"]))
        if key in indexed: raise ValueError("duplicate backend matrix trial")
        indexed[key]=r
    result=[]
    for (proof,scope,trial),row in sorted(indexed.items()):
        baseline=((trial-1)//5)*5+1
        control=indexed[proof,scope,baseline]
        metrics=stats(row)
        original=stats(control)
        result.append(dict(proof=proof,scope=scope,map=row["map"],trial=trial,
            map_backend=row["mapBackend"],tower_backend=row["towerBackend"],
            strategy_scope="BASE_RENDERER_MATRIX_NOT_COMBINED_GAME_ENGINE",
            baseline_trial=baseline,metrics=metrics,control_metrics=original,
            paired_delta={k:round(metrics[k]-v,3) for k,v in original.items()
                          if v is not None and metrics[k] is not None},
            matched=matched_flow(control,row),
            verdict="CONTROL" if trial==baseline else "SCREENING_ONLY_NO_ACCEPTANCE"))
    return result

def report(root,layout,proof,source):
    verify(root,layout,proof,source)
    out=[]
    backend_runs=[]
    for p in sorted(Path(root).glob("*/pitwall-shard-manifest.json")):
        manifest=json.loads(p.read_text())
        mode=manifest["mode"]
        expected_by_mode={"full":46,"raw50":4,"raw25":4,"hud50":15,"surface50":4,"hud-map50":6,"hud-tower50":7,"hud-combined50":6,
                          "hud-map25":6,"hud-tower25":7,"hud-combined25":6}
        if mode=="full" or mode.startswith(("full25-","full50-")):
            rows=backend_matrix(read_rows(p.parent))
            expected=68 if mode=="full" else 15 if mode.endswith("-both") else 1 if mode.endswith("-off") else 9
            if len(rows)!=expected: raise ValueError("incomplete matched renderer matrix")
            backend_runs.append(dict(profile=manifest["profile"],mode=mode,source=source,trials=rows))
        if mode not in expected_by_mode: continue
        rows=compare(read_rows(p.parent))
        expected=expected_by_mode[mode]
        if len(rows)!=expected: raise ValueError(f"incomplete HUD comparison inventory {mode}: {len(rows)} != {expected}")
        out.append(dict(profile=manifest["profile"],mode=mode,source=source,comparisons=rows))
    return dict(note="Emulator clear synthetic video submissions; not display FPS. One pair per candidate and profile; no physical or sustained acceptance.",
                comparison_boundary="Base renderer matrix and isolated feature ablations are distinct. Never label base GLES as the fully optimized game-engine candidate; unsupported damage/raw activation cannot be ranked.",
                runs=out,backend_matrix=backend_runs)

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("root");p.add_argument("layout")
    p.add_argument("proof",choices=["0","1"]);p.add_argument("source");p.add_argument("output")
    a=p.parse_args()
    Path(a.output).write_text(json.dumps(report(a.root,a.layout,a.proof=="1",a.source),indent=2)+"\n")
