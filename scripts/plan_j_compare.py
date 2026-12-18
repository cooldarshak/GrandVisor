#!/usr/bin/env python3
"""Matched physical Plan J comparison, using existing phone shell identity and app logs.
No synthetic performance result, no automatic default promotion."""
import argparse
import hashlib
import json
import math
import statistics
from collections import defaultdict
from pathlib import Path
from plan_j_archive import open_log
import plan_j_physical as physical
import plan_i_physical as identity
import check_pitwall_diagnostic_bundle as diag
import plan_j_shizuku as shizuku

NAMED=("J-MOB-00","J-MOB-01","J-MOB-02","J-MOB-03","J-MOB-04","J-MOB-05","J-MOB-06","J-TV-03","J-TV-05")
SCOPES=("OFF","MAP","TOWER","BOTH")
CUSTOM=("explicit-compose","direct-circuit-events","native-native","retained-native","retained-hwui","map-host","separate-hwui","combined-hwui","raw-markers","full-raw","combined-raw","gl-extras","raw-map-hwui-tower","hwui-map-raw-tower")
DISPLAY=("60_FIXED","120_ADAPTIVE")
def functional_inventory():
    return [{"id":f"{profile}:{custom or 'named'}:{feeds}:{scope}:{display}",
             "profile":profile,"custom":custom,"feeds":feeds,"scope":scope,"displayPolicy":display,
             "purpose":"FUNCTIONAL_AND_ACTIVATION","requiredSeconds":30}
            for profile,custom in [(p,None) for p in NAMED]+[("J-MOB-07",v) for v in CUSTOM]
            for feeds in range(1,9) for scope in SCOPES for display in DISPLAY]
def inventory():
    return [{"profile":p,"feeds":n,"scope":s,"speed":1,
             "purpose":"SCREEN" if n in (1,4,8) else "FUNCTIONAL_TARGETED",
             "screenSeconds":120,"repeatBlocks":3,"energySeconds":300}
            for p in NAMED for n in range(1,9) for s in SCOPES]

def require(ok,message):
    if not ok:raise ValueError(message)

def read_capture(root,row):
    paths=[identity.safe_path(root,x) for x in row["logs"]]
    require(paths and len(set(paths))==len(paths),"missing or duplicate log paths")
    expected_hashes=row.get("logSha256")
    actual_hashes={str(x.relative_to(root.resolve())):diag.digest(x) for x in paths}
    require(expected_hashes==actual_hashes,"missing or changed raw app log seal")
    def lines():
        for path in paths:
            with open_log(path) as stream:yield from stream
    if row.get("bundle"):
        bundle=identity.safe_path(root,row["bundle"])
        meta=diag.manifest(bundle/"manifest.txt")
        shell=identity.device_identity(bundle)["properties"]
        require(shell["model"].upper().startswith("SM-S908"),"wrong phone")
        require(meta["mode"]=="memory","use low-overhead memory shell capture for battery comparison")
        diag.verify(bundle);apk=diag.hash_record(bundle/"apk-start.sha256")
    else:
        meta,shell,apk=shizuku.identity_from_logs(lines(),row["captureId"])
    result=physical.audit(lines(),minimum_ms={"ENERGY":300000,"SCREEN":120000,"FUNCTIONAL":30000}[row["phase"]])
    require(not result["parseErrors"],"malformed app logs")
    captures=[c for c in result["captures"] if c["captureId"]==row["captureId"]]
    require(len(captures)==1,"missing capture ID")
    c=captures[0]
    require(c["status"]=="GAUGE_AND_SCENE_SCREEN_ONLY" if row["phase"]=="ENERGY" else c["screenQualified"],"unqualified app window: "+",".join(c["issues"]))
    start=c["videoStart"];end=c["videoEnd"];scene=c["scene"];b=c["battery"]
    require(start["model"]==shell["model"] and start["fingerprint"]==shell["fingerprint"] and str(start["sdk"])==shell["ro.build.version.sdk"] and start["abi"]==shell["ro.product.cpu.abi"],"app/shell identity mismatch")
    require(str(start["pid"])==meta["pid"]==str(end["pid"]),"app/shell PID mismatch")
    require(isinstance(start.get("sourceSha"),str) and __import__("re").fullmatch(r"[0-9a-f]{40}",start["sourceSha"]),"source commit missing from APK")
    require(start["sourceSha"]==row["sourceSha"],"APK source mismatch with requested source")
    require(apk==row["apkSha256"],"APK does not match requested build digest")
    require(int(meta["start_uptime_ms"])<=c["elapsedStartMs"]<=c["elapsedEndMs"]<=int(meta["end_uptime_ms"]),"app window outside shell capture")
    require(scene.get("requested")==row["profile"] and int(scene["feeds"])==row["feeds"],"wrong profile or feed count")
    scopes={"OFF":"OFF","map":"MAP","tower":"TOWER","map+tower":"BOTH"}
    require(scopes.get(scene["scope"])==row["scope"],"wrong scope")
    require(row["phase"] in ("SCREEN","ENERGY","FUNCTIONAL") and row["displayPolicy"] in DISPLAY,"invalid phase or refresh policy")
    require(row["profile"] in NAMED or row["profile"]=="J-MOB-07","unknown profile")
    if row["phase"]!="FUNCTIONAL":require(row["candidate"]!= "J-MOB-00","candidate cannot be original")
    require(start.get("displayHz") and end.get("displayHz"),"actual refresh unavailable")
    refresh=c["refreshSamplesHz"]
    require(refresh and all(isinstance(x,(int,float)) and 0<x<=240 for x in refresh),"missing refresh samples")
    require(row["displayPolicy"]!="60_FIXED" or all(58<=x<=62 for x in refresh),"60Hz mismatch")
    require(row["displayPolicy"]!="120_ADAPTIVE" or (max(refresh)>=110 and float(start.get("configuredPeakHz") or 0)>=110),"120Hz adaptive not established")
    require(start.get("brightness",-1)>=0 and start.get("networkType") not in ("UNKNOWN",None),"brightness or network unknown")
    require(start.get("route") and start.get("decoderCount",0)>0,"decoder route unavailable")
    require(start["decoderMode"]=="SINGLE" and start["decoderCount"]==1,"not the requested single decoder experiment")
    if row["feeds"]>1:
        require(start.get("route")=="ARCHIVE_ATLAS" and start.get("archiveStitchingActual")=="RUST","archive Rust route not established")
    require(all(f.get("actualWidth",0)>0 and f.get("actualHeight",0)>0 for f in start["feeds"]),"actual source format unavailable")
    require(b.get("startTempC") is not None and b.get("maxThermalStatus") is not None and b.get("startPercent") is not None,"battery/thermal state missing")
    require(c["cpuSingleCorePercent"] is not None and c["decoderRenderedDelta"] is not None and c["decoderDroppedDelta"] is not None,"missing CPU or decoder evidence")
    require(c["windowFrames"]>0 and c["windowMissedReports"]==0 and c["windowCoverageMs"]>=c["elapsedEndMs"]-c["elapsedStartMs"]-12000,"missing/incomplete UI frame reporting")
    require(c["playbackEvents"]["rebufferMs"] is not None,"buffer state boundary unavailable")
    require(not c["playbackEvents"]["errors"] and not c["playbackEvents"]["discontinuities"],"playback error or discontinuity during steady window")
    if start["singleScene"]:
        stage=c["videoStage"]
        require(stage and stage["qualified"] and stage["latched"] and stage["uniqueSubmits"],"composed video stage coverage incomplete")
        require(stage["timestampRegressions"]==0 and stage["unavailableDraws"]==0,"composed video regression")
    require(row.get("observations") in ("PASS","FAIL"),"explicit owner visual/feature observation required")
    # All selected/actual qualities, scene geometry, speed, display, audio, DRM
    # and network must match; epoch differs across intentional replay seeks.
    # Use explicit field names rather than relying on array shape for comparison.
    keys=("build","sourceSha","versionCode","versionName","package","model","sdk","abi","hardware","fingerprint","brightness","windowBrightness","configuredPeakHz","configuredMinHz","decoderMode","decoderCount","singleScene","route","atlasRustRequested","archiveStitchingActual","networkType","speed")
    workload={k:start.get(k) for k in keys}
    workload["feeds"]=[{k:f.get(k) for k in ("contentId","channelId","requested","actualWidth","actualHeight","codedWidth","codedHeight","codedFps","softwareDrm","drmSecurityLevel","decoder","activeDecoders","drmKeysLoaded","audible","geometry")} for f in start["feeds"]]
    workload["scene"]={k:scene.get(k) for k in ("layout","map","mapOpacity","towerOpacity","mapGeometry","towerGeometry","audio","captions","rustRequested","scope")}
    vector=scene["raw"].split("requestedVector=",1)[1].split(" actual=",1)[0] if "requestedVector=" in scene["raw"] else None
    require(vector is not None,"missing exact requested renderer vector")
    if row["profile"]=="J-MOB-07":
        require(vector!="null","missing custom vector")
        if row["phase"]=="FUNCTIONAL":
            require(row.get("custom") in CUSTOM,"unknown representative custom case")
            require(scene.get("customCase")==row["custom"],"actual representative Custom vector differs")
    return dict(row,apk=apk,shell=shell,workload=workload,vector=vector,legacyRenderer=scene["raw"].split("legacyRenderer=",1)[-1].split(" ",1)[0],
                startPosition=start["positionMs"],mediaDuration=end["positionMs"]-start["positionMs"],
                actualMs=c["elapsedEndMs"]-c["elapsedStartMs"],metrics=c,
                hashes=actual_hashes)

def pair(control,candidate):
    a=control["metrics"];b=candidate["metrics"]
    reasons=[]
    def check(ok,reason):
        if not ok:reasons.append(reason)
    for field in ("apk","shell","workload","phase","feeds","scope","displayPolicy"):
        check(control[field]==candidate[field],"MISMATCH_"+field)
    check(abs(control["startPosition"]-candidate["startPosition"])<=2000,"REPLAY_POSITION")
    check(abs(control["actualMs"]-candidate["actualMs"])<=3000,"MEASUREMENT_DURATION")
    check(abs(control["mediaDuration"]-candidate["mediaDuration"])<=3000,"MEDIA_DURATION")
    x=a["battery"];y=b["battery"]
    if control["phase"]=="ENERGY":check(x["selectedSource"]==y["selectedSource"],"ENERGY_METHOD")
    check(abs(x["startTempC"]-y["startTempC"])<=1.0,"START_TEMPERATURE")
    check(abs(x["startPercent"]-y["startPercent"])<=5,"START_BATTERY")
    check(control["observations"]==candidate["observations"]=="PASS","VISUAL_FUNCTIONAL_FAILURE")
    check(a["elapsedEndMs"]<=b["elapsedStartMs"] or b["elapsedEndMs"]<=a["elapsedStartMs"],"OVERLAPPING_WINDOWS")
    check(y["maxThermalStatus"]<=x["maxThermalStatus"],"THERMAL_REGRESSION")
    ar=a["decoderRenderedDelta"]/(control["actualMs"]/1000)
    br=b["decoderRenderedDelta"]/(candidate["actualMs"]/1000)
    check(ar>0 and br>=.95*ar,"DECODER_THROUGHPUT")
    def drop_rate(m):return m["decoderDroppedDelta"]/max(1,m["decoderRenderedDelta"]+m["decoderDroppedDelta"])
    check(drop_rate(b)<=drop_rate(a)+.01,"DECODER_DROP_REGRESSION")
    check(b["pssKiB"]["peak"]<=1.05*a["pssKiB"]["peak"],"PEAK_PSS_GUARD")
    check(b["pssKiB"]["growth"]<=a["pssKiB"]["growth"]+10240,"PSS_GROWTH_GUARD")
    check(b["windowSlowFrames"]/b["windowFrames"]<=a["windowSlowFrames"]/a["windowFrames"]+.02,"WINDOW_JANK_GUARD")
    if a.get("playbackEvents") and b.get("playbackEvents"):
        check(b["playbackEvents"]["rebufferMs"]<=a["playbackEvents"]["rebufferMs"]+250,"BUFFERING_GUARD")
    if a.get("videoStage") and b.get("videoStage"):
        va,vb=a["videoStage"],b["videoStage"]
        check(vb["uniqueSubmits"]/vb["intervalMs"]>=.95*va["uniqueSubmits"]/va["intervalMs"],"UNIQUE_SUBMIT_THROUGHPUT")
        check(vb["maxGapMs"]<=1.1*va["maxGapMs"],"VIDEO_GAP_GUARD")
    def pct(c,d):return (d-c)*100/c if c is not None and c!=0 and d is not None else None
    return dict(block=control["block"],controlId=control["captureId"],candidateId=candidate["captureId"],
        order="AB" if a["elapsedStartMs"]<b["elapsedStartMs"] else "BA",
        issues=reasons,qualified=not reasons,controlMW=x.get("averageMW"),candidateMW=y.get("averageMW"),
        energyDeltaPercent=pct(x.get("averageMW"),y.get("averageMW")),medianPssDeltaPercent=pct(a["pssKiB"]["median"],b["pssKiB"]["median"]),
        cpuDeltaPercent=pct(a["cpuSingleCorePercent"],b["cpuSingleCorePercent"]),decoderFramesPerSecond=[ar,br],
        qualification="STAGE_PROXY_AND_OWNER_OBSERVATION_NOT_PHYSICAL_SCANOUT")

def compare(rows):
    groups=defaultdict(list);seen=set()
    for r in rows:
        require(r["captureId"] not in seen,"capture reused across independent blocks");seen.add(r["captureId"])
        key=(r["phase"],r["feeds"],r["scope"],r["displayPolicy"],r["candidate"])
        groups[key].append(r)
    out=[]
    for key,group in groups.items():
        by_block=defaultdict(list)
        for r in group:by_block[r["block"]].append(r)
        pairs=[]
        for block,items in by_block.items():
            controls=[r for r in items if r["profile"]=="J-MOB-00"]
            candidates=[r for r in items if r["profile"]==key[-1]]
            require(len(items)==2 and len(controls)==len(candidates)==1,"each block requires one original and one candidate")
            pairs.append(pair(controls[0],candidates[0]))
        good=[p for p in pairs if p["qualified"]]
        # A series of individually matched pairs is not one experiment if
        # APK, source, device or configuration changes between blocks.
        reference=group[0]
        consistent=all(all(r[k]==reference[k] for k in ("apk","shell","workload","phase","feeds","scope","displayPolicy")) and (key[0]!="ENERGY" or r["metrics"]["battery"]["selectedSource"]==reference["metrics"]["battery"]["selectedSource"]) for r in group)
        consistent=consistent and all(len({(r.get("vector"),r.get("legacyRenderer")) for r in group if r["profile"]==profile})==1 for profile in ("J-MOB-00",key[-1]))
        ordered=sorted(group,key=lambda r:r["metrics"]["elapsedStartMs"])
        independent=all(a["metrics"]["elapsedEndMs"]<=b["metrics"]["elapsedStartMs"] for a,b in zip(ordered,ordered[1:]))
        status="INCONCLUSIVE"
        if consistent and independent and len(good)==len(pairs)>=3 and {p["order"] for p in good}=={"AB","BA"}:
            cp=[p["controlMW"] for p in good];dp=[p["candidateMW"] for p in good]
            if key[0]=="ENERGY" and max(dp)<min(cp):status="LOWER_OBSERVED_POWER_NONOVERLAPPING_BLOCKS"
            elif key[0]=="ENERGY" and min(dp)>max(cp):status="HIGHER_OBSERVED_POWER_NONOVERLAPPING_BLOCKS"
            else:status="REPEAT_BLOCKS_QUALIFIED_NO_POWER_WINNER"
        out.append(dict(workload=key,status=status,pairs=pairs,qualifiedBlocks=len(good),
            consistentAcrossBlocks=consistent,independentWindows=independent,
            medianPowerDeltaPercent=statistics.median([p["energyDeltaPercent"] for p in good if p["energyDeltaPercent"] is not None]) if any(p["energyDeltaPercent"] is not None for p in good) else None))
    return {"schema":1,"comparisons":out,"promotion":"OWNER_APPROVAL_AND_FULL_FUNCTIONAL_MATRIX_REQUIRED"}

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--inventory",action="store_true");p.add_argument("--functional-inventory",action="store_true")
    p.add_argument("--root",type=Path);p.add_argument("--manifest",type=Path);a=p.parse_args()
    if a.inventory:print(json.dumps(inventory(),indent=2));return 0
    if a.functional_inventory:print(json.dumps(functional_inventory(),indent=2));return 0
    require(a.root and a.manifest,"provide --root and --manifest")
    rows=json.loads(a.manifest.read_text())["captures"];valid=[];invalid=[]
    for row in rows:
        try:valid.append(read_capture(a.root.resolve(),row))
        except (ValueError,KeyError,OSError,TypeError) as e:invalid.append({"captureId":row.get("captureId"),"reason":str(e)})
    ids=[r["captureId"] for r in valid]
    if len(ids)!=len(set(ids)):
        duplicates={i for i in ids if ids.count(i)>1}
        invalid.extend({"captureId":i,"reason":"capture reused across cases"} for i in sorted(duplicates))
        valid=[r for r in valid if r["captureId"] not in duplicates]
    functional=[r for r in valid if r["phase"]=="FUNCTIONAL"]
    try:report=compare([r for r in valid if r["phase"]!="FUNCTIONAL"])
    except (ValueError,KeyError,TypeError) as e:report={"schema":1,"comparisons":[],"comparisonError":str(e)}
    expected={r["id"] for r in functional_inventory()}
    verified=set()
    for r in functional:
        key=f"{r['profile']}:{r.get('custom') or 'named'}:{r['feeds']}:{r['scope']}:{r['displayPolicy']}"
        if r["observations"]=="PASS" and key in expected:verified.add(key)
    identities={(r["apk"],r["sourceSha"]) for r in functional}
    report["functionalCoverage"]={"expected":len(expected),"observedPass":len(verified),"outstanding":sorted(expected-verified),"singleSourceApk":len(identities)==1,"complete":verified==expected and len(identities)==1,"qualification":"ACTUAL_CAPTURE_AND_OWNER_OBSERVATION_NOT_ALL_LIFECYCLE_FEATURES"}
    report["rejected"]=invalid
    print(json.dumps(report,indent=2,allow_nan=False));return 2 if invalid or not valid or report.get("comparisonError") else 0

if __name__=="__main__":raise SystemExit(main())
