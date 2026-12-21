#!/usr/bin/env python3
"""Separate, bounded startup/seek evidence. Never rank energy while seeking.
Only a correlated begin/completion on the same feed owner can qualify.
"""
import argparse
import json
import re
import zlib
from pathlib import Path
from plan_j_archive import open_log
import check_pitwall_diagnostic_bundle as diag
import plan_i_physical as identity
import plan_j_shizuku as shizuku
PROFILE_INVENTORY=json.loads(Path(__file__).with_name("plan_j_profile_inventory.json").read_text())

def require(ok,message):
    if not ok:raise ValueError(message)

def read_capture(root,row):
    role=row.get("deviceRole", "phone")
    require(role in ("phone", "tv"), "unknown device role")
    require(row["profile"] in PROFILE_INVENTORY[role], "profile is not valid for device role")
    paths=[identity.safe_path(root,p) for p in row["logs"]]
    require(paths and len(paths)==len(set(paths)),"missing/duplicated logs")
    hashes={str(p.relative_to(root)):diag.digest(p) for p in paths}
    require(hashes==row["logSha256"],"raw log seal mismatch")
    cid=row["captureId"];begin=[];end=[];events=[];video=[]
    if row.get("bundle"):
        bundle=identity.safe_path(root,row["bundle"]);diag.verify(bundle)
        meta=diag.manifest(bundle/"manifest.txt");shell=identity.device_identity(bundle)["properties"]
        props={"model":shell.get("model",""),"fingerprint":shell.get("fingerprint",""),
               "sdk":str(shell.get("ro.build.version.sdk","")),"abi":shell.get("ro.product.cpu.abi",""),
               "qemu":str(shell.get("ro.kernel.qemu",""))}
        shizuku.validate_device_role(props, role)
        require(meta["mode"]=="memory","lifecycle capture must use same memory-only shell mode")
        apk=diag.hash_record(bundle/"apk-start.sha256")
    else:
        def lines():
            for path in paths:
                with open_log(path) as stream:yield from stream
        meta,shell,apk=shizuku.identity_from_logs(lines(),cid,role)
    require(apk==row["apkSha256"],"APK digest mismatch")
    for path in paths:
        with open_log(path) as stream:
            for line in stream:
                if cid not in line:continue
                fields=dict(re.findall(r"(\w+)=([^\s]+)",line))
                if fields.get("captureId")==cid:
                    if "PLAN_J_LIFECYCLE_BEGIN " in line:begin.append(fields)
                    if "PLAN_J_LIFECYCLE_END " in line:end.append(fields)
                if fields.get("planJCaptureId")==cid and "PitwallPlayback" in line:events.append(fields)
                if "PLAN_J_PLAYBACK " in line:
                    v=json.loads(line.split("PLAN_J_PLAYBACK ",1)[1])
                    if v["captureId"]==cid:video.append(v)
    def unique(items):return list({json.dumps(x,sort_keys=True):x for x in items}.values())
    begin,end=unique(begin),unique(end)
    require(len(begin)==len(end)==1 and end[0]["sealed"]=="true","missing complete lifecycle window")
    b,e=begin[0],end[0]
    lo,hi=int(b["uptimeMs"]),int(e["uptimeMs"])
    require(120000<=hi-lo<=130000,"invalid lifecycle duration")
    require(int(meta["start_uptime_ms"])<=lo<hi<=int(meta["end_uptime_ms"]),"outside shell interval")
    require(b["pid"]==meta["pid"] and b["profile"]==row["profile"] and b["sourceSha"]==row["sourceSha"] and re.fullmatch(r"[0-9a-f]{40}",b["sourceSha"]),"source/profile/PID mismatch")
    events=sorted((x for x in unique(events) if lo<=int(x["uptimeMs"])<=hi),key=lambda x:int(x["uptimeMs"]))
    video=sorted((x for x in unique(video) if lo<=x["elapsedMs"]<=hi),key=lambda x:x["elapsedMs"])
    require(video,"no actual playback samples")
    require(all(str(v["pid"])==meta["pid"] and v["sourceSha"]==row["sourceSha"] and
                v["model"]==shell["model"] and v["fingerprint"]==shell["fingerprint"] and
                str(v["sdk"])==shell["ro.build.version.sdk"] and v["abi"]==shell["ro.product.cpu.abi"]
                for v in video),"playback identity mismatch")
    active={str(f["feedOwner"]) for v in video for f in v["feeds"] if f.get("activeDecoders",0)>0}
    require(active,"no active video owner")
    events=[x for x in events if x.get("feed") in active]
    pending={};completed=[];errors=[]
    for x in events:
        key=(x["feed"],x["event"]);t=int(x["uptimeMs"])
        if x["event"]=="startup-created":pending[(key[0],"startup","0")]=(int(x["createdMs"]),None)
        elif x["event"]=="archive-startup-begin":pending[(key[0],"archive",x["generation"])]=(t,None)
        elif x["event"]=="discontinuity" and x.get("reason")=="1":
            pending[(key[0],"seek",x["seek"])]=(t,int(x["toMs"]))
        elif x["event"] in ("startup-rendered","archive-startup-rendered","seek-rendered"):
            kind={"startup-rendered":"startup","archive-startup-rendered":"archive","seek-rendered":"seek"}[x["event"]]
            k=(key[0],kind,x.get("seek") if kind=="seek" else x.get("generation") if kind=="archive" else "0")
            prior=pending.pop(k,None)
            latency=int(x["elapsedMs"])
            if prior is None or not lo<=prior[0]<=t<=hi or latency<0 or abs(t-prior[0]-latency)>1000:
                errors.append("UNMATCHED_OR_INVALID_"+kind.upper());continue
            if kind=="seek" and (int(x["targetMs"])!=prior[1] or abs(int(x["eventPositionMs"])-prior[1])>1500):
                errors.append("SEEK_TARGET_MISMATCH");continue
            completed.append({"feedOwner":key[0],"kind":kind,"latencyMs":latency,"targetMs":prior[1]})
        elif x["event"]=="error":errors.append("PLAYBACK_ERROR")
    if pending:errors.append("UNFINISHED_ACTION")
    kinds={x["kind"] for x in completed}
    requested=row["action"]
    require(requested in ("STARTUP","SEEK","BOTH"),"unknown action")
    if requested in ("STARTUP","BOTH") and not kinds.intersection(("startup","archive")):errors.append("MISSING_STARTUP")
    if requested in ("SEEK","BOTH") and "seek" not in kinds:errors.append("MISSING_SEEK")
    if row.get("observations")!="PASS":errors.append("OWNER_OBSERVATION_NOT_PASS")
    return {"captureId":cid,"deviceRole":role,"profile":row["profile"],"action":requested,"status":"QUALIFIED_DECODER_ACTIONS" if not errors else "INCONCLUSIVE",
        "actions":completed,"issues":errors,"apkSha256":row["apkSha256"],"sourceSha":row["sourceSha"],"hashes":hashes,
        "physicalPresentation":"UNKNOWN","qualification":"DECODER_CALLBACK_NOT_END_TO_END_SCANOUT_OR_ENERGY"}
def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--root",type=Path,required=True);p.add_argument("--manifest",type=Path,required=True);a=p.parse_args()
    results=[]
    for row in json.loads(a.manifest.read_text())["captures"]:
        try:results.append(read_capture(a.root.resolve(),row))
        except (ValueError,KeyError,TypeError,OSError,EOFError,zlib.error) as e:results.append({"captureId":row.get("captureId"),"status":"REJECTED","issues":[str(e)]})
    print(json.dumps(results,indent=2));return 0 if results and all(r["status"]=="QUALIFIED_DECODER_ACTIONS" for r in results) else 2
if __name__=="__main__":raise SystemExit(main())
