"""Output screens for A3.1. FrameTimeline verifies layer cadence only."""
import bisect
import csv
import io
import math
from collections import defaultdict
import subprocess
import threading

from plan_a2_qualification import digest, require


def valid(value):
    return type(value) in (int, float) and math.isfinite(value)


def endpoint(view):
    if not isinstance(view, dict) or view.get("scope") != "OUTPUT_GEOMETRY_ONLY":
        return False
    if view.get("path") not in {"DIRECT_TEXTURE_VIEW","DIRECT_SURFACE_VIEW",
                                 "COMPOSED_TEXTURE_VIEW","COMPOSED_SURFACE_VIEW"}:
        return False
    if not all(type(view.get(k)) is int and view[k] >= 0 for k in ("elapsedNs","owner","display")):
        return False
    if not all(valid(view.get(k)) and view[k] > 0 for k in ("width","height")):
        return False
    rows = view.get("windows")
    if not isinstance(rows,list) or not 1 <= len(rows) <= 8:
        return False
    if view["path"].startswith("DIRECT"):
        if len(rows)!=1 or not isinstance(rows[0],dict) or rows[0].get("source") != 0 or view.get("sourceRevision") is not None:
            return False
    elif type(view.get("sourceRevision")) is not int or view["sourceRevision"] <= 0:
        return False
    for row in rows:
        if not isinstance(row,dict) or not all(type(row.get(k)) is int for k in ("source","tile")):
            return False
        if row["source"] < 0 or not valid(row.get("z")):
            return False
        rect = row.get("xywh")
        if not isinstance(rect,list) or len(rect)!=4 or not all(map(valid,rect)) or min(rect[2:])<=0:
            return False
    return all(len({r[k] for r in rows}) == len(rows) for k in ("source","tile"))


def endpoints(action, expected_feeds=None):
    motion = action.get("motionEvidence") or {}
    before, after = (motion.get(k) for k in ("viewportBefore","viewportAfter"))
    start,end = (action.get(k) for k in ("intentAtElapsedMs","readinessObservedAtElapsedMs"))
    if not (endpoint(before) and endpoint(after) and type(start) is int and type(end) is int and
            start*1000000 <= before["elapsedNs"] <= after["elapsedNs"] < (end+1)*1000000 and
            before["display"] == after["display"]):
        return None
    for key,v in (("before",before),("after",after)):
        state = action.get(key) or {}
        if state.get("presentationPath",v["path"]) != v["path"] or state.get("outputDisplayId",v["display"]) != v["display"]:
            return None
    prior = [r["priorTile"] for r in after["windows"] if r.get("priorTile") is not None]
    if (not all(type(t) is int for t in prior) or len(set(prior)) != len(prior) or
            not set(prior) <= {r["tile"] for r in before["windows"]}):
        return None
    expected = expected_feeds if expected_feeds is not None else (
        int(action["action"].rsplit("_",1)[-1]) if "_TO_" in action["action"] else 4)
    if type(expected) is not int or len(after["windows"]) != expected:
        return None
    return before,after


# Coordinates are proportional to the independently marked video viewport.
# Exclude occluding tiles. A small hidden window cannot receive a passing score.
W, H = 640, 360


def mask(view, row):
    def box(r):
        x,y,w,h = r["xywh"]
        return (x*W/view["width"], y*H/view["height"], (x+w)*W/view["width"], (y+h)*H/view["height"])
    left,top,right,bottom = box(row)
    covers = [box(r) for r in view["windows"] if r is not row and r["z"] >= row["z"]]
    points = []
    for j in range(18):
        y = int(top+(bottom-top)*(j+1)/19)
        for i in range(32):
            x = int(left+(right-left)*(i+1)/33)
            if 0<=x<W and 0<=y<H and not any(a<=x<c and b<=y<d for a,b,c,d in covers):
                points.append(y*W+x)
    return sorted(set(points))


def raw_frames(file, crop, times):
    args = ["ffprobe","-v","error","-protocol_whitelist","file","-select_streams","v:0",
            "-show_entries","stream=width,height","-of","csv=p=0",str(file.resolve())]
    w,h = map(int,subprocess.check_output(args,text=True,timeout=30).strip().split(","))
    x,y,cw,ch = crop
    require(x+cw<=w and y+ch<=h,"Viewport exceeds recording")
    args = ["ffmpeg","-nostdin","-loglevel","error","-xerror","-copyts","-filter_threads","1",
            "-threads","2","-protocol_whitelist","file","-i",str(file.resolve()),"-map","0:v:0",
            "-vf",f"crop={cw}:{ch}:{x}:{y}:exact=1,scale={W}:{H},format=gray",
            "-fps_mode","passthrough","-f","rawvideo","pipe:1"]
    with subprocess.Popen(args,stdout=subprocess.PIPE) as proc:
        timer=threading.Timer(1800,proc.kill)
        timer.start()
        try:
            for stamp in times:
                frame=proc.stdout.read(W*H)
                require(len(frame)==W*H,"Missing cropped video frame")
                yield stamp,frame
            require(not proc.stdout.read(1) and proc.wait()==0,"Video frame count mismatch")
        finally:
            timer.cancel()
            if proc.poll() is None:
                proc.kill()


def inspect_windows(report, results, frames):
    actions={a.get("actionId"):a for a in report["actions"]}
    tasks=[]
    for row in results:
        if "fromPtsUs" not in row or "events" not in row:
            continue
        action=actions[row["actionId"]]
        pair=endpoints(action,row.get("expectedFeeds"))
        if not pair:
            row["windowEvidence"]="MISSING_OR_STALE_GEOMETRY"
            continue
        before,after=pair
        row["transition"]=[before["path"],after["path"]]
        row["windowEvidence"]="ENDPOINT_REGIONS_ONLY"
        row["windows"]=[]
        # The selected programme is shared by all windows.
        row["programmeEvents"]=[e for e in row["events"] if e["kind"] in ("AUDIO_TIMESTAMP_GAP","SILENCE")]
        prior={r["tile"]:mask(before,r) for r in before["windows"]}
        for phase,view in (("before",before),("after",after),("retainedRegion",after)):
            for r in view["windows"]:
                pixels=mask(view,r)
                if phase=="retainedRegion" and pixels!=prior.get(r.get("priorTile")):
                    continue
                detail=dict(phase=phase,tile=r["tile"],source=r["source"],samples=0,
                            status="UNVERIFIED",events=[],advances=0)
                row["windows"].append(detail)
                if len(pixels)<100:
                    detail["reason"]="OCCLUDED_OR_TOO_SMALL"
                    continue
                lo,hi=row["fromPtsUs"],row["toPtsUs"]
                # Use the inner 110 ms at each endpoint. Exclude sync error
                # and never assume that a pending layout is already visible.
                if phase=="before":
                    lo,hi=lo+11000,lo+121000
                elif phase=="after":
                    lo,hi=hi-121000,hi-11000
                else:
                    row["windowEvidence"]="ENDPOINTS_AND_STABLE_REGIONS"
                tasks.append((lo,hi,detail,pixels))
    if not tasks:
        for row in results:
            if row.get("windows") and row["status"]!="REVIEW":
                row["status"]="UNVERIFIED"
        return
    tasks.sort(key=lambda t:-t[0])
    active=[]
    for stamp,frame in frames:
        while tasks and tasks[-1][0]<=stamp:
            lo,hi,d,indices=tasks.pop()
            active.append([hi,d,indices,None,None])
        active=[t for t in active if t[0]>=stamp]
        for t in active:
            _,d,indices,prior,absolute=t
            plane=bytes(frame[i] for i in indices)
            d["samples"]+=1
            if max(plane)<=12:
                if d.get("blackEnd")==d["samples"]-1:
                    d["black"]["toPtsUs"]=stamp
                else:
                    d["black"]=dict(kind="NEAR_BLACK",fromPtsUs=stamp,toPtsUs=stamp)
                    d["events"].append(d["black"])
                d["blackEnd"]=d["samples"]
            if prior is None or sum(abs(a-b) for a,b in zip(plane,prior))>len(indices):
                if prior is not None:
                    d["advances"]+=1
                t[3:]=plane,stamp
            elif stamp-absolute>=80000:
                if d.get("freeze",{}).get("fromPtsUs")!=absolute:
                    d["freeze"]=dict(kind="POSSIBLE_FREEZE",fromPtsUs=absolute)
                    d["events"].append(d["freeze"])
                d["freeze"]["toPtsUs"]=stamp
            if d["events"]:
                d["status"]="REVIEW"
            elif d["samples"]>=3 and d["advances"]>=2:
                d["status"]="MOVING_REGION"
    for row in results:
        windows=row.get("windows",[])
        for w in windows:
            for k in ("black","blackEnd","freeze"):
                w.pop(k,None)
        if any(w["status"]=="REVIEW" for w in windows):
            row["status"]="REVIEW"
        if windows and any(w["status"]=="UNVERIFIED" for w in windows):
            row["windowEvidence"]="INSUFFICIENT_REGION_EVIDENCE"
            if row["status"]!="REVIEW":
                row["status"]="UNVERIFIED"


SQL = """
SELECT p.pid,p.name,f.upid,f.ts,f.dur,f.display_frame_token AS token,
       coalesce(f.surface_frame_token,0) AS surface, f.layer_name AS layer,
       f.present_type AS presentation,
       (SELECT sum(value) FROM stats WHERE severity='data_loss') AS loss
FROM actual_frame_timeline_slice f JOIN process p USING(upid)
WHERE p.name IN ('app.grandvisor','surfaceflinger','/system/bin/surfaceflinger')
ORDER BY f.ts
"""


def timeline(report,results,trace,processor,binding):
    require(processor and binding.get("sha256")==digest(trace), "Missing processor or wrong trace")
    output=subprocess.check_output([str(processor.resolve()),"-Q",SQL,str(trace.resolve())],
                                   timeout=300,text=True)
    require(digest(trace)==binding["sha256"],"Trace changed")
    correlate_timeline(report,results,csv.DictReader(io.StringIO(output)),binding)


def correlate_timeline(report,results,frames,binding):
    pid=binding.get("mainPid")
    require(type(pid) is int and pid>0 and binding.get("clock")=="BOOTTIME","Invalid trace binding")
    sf,video=defaultdict(list),defaultdict(list)
    processes=set()
    for frame in frames:
        require(frame["loss"] in ("0","[NULL]",0,None),"Trace reports data loss")
        token=int(frame["token"])
        if frame["name"]=="app.grandvisor" and int(frame["pid"])==pid:
            processes.add(frame["upid"])
            video[frame["layer"]].append(frame)
        elif frame["name"] in ("surfaceflinger","/system/bin/surfaceflinger") and int(frame["surface"])==0:
            sf[token].append(frame)
    actions={a.get("actionId"):a for a in report["actions"]}
    for row in results:
        receipt=row["compositor"]=dict(status="UNVERIFIED",scope="FRAME_TIMELINE_LAYER_ONLY")
        if "events" not in row or len(processes)!=1:
            continue
        a=actions[row["actionId"]]
        pair=endpoints(a,row.get("expectedFeeds"))
        bound=binding.get("layers",{}).get(row["actionId"],[])
        if not pair or not isinstance(bound,list) or len(bound)!=2:
            continue
        names=[]
        for view,b in zip(pair,bound):
            texture=view["path"].endswith("_TEXTURE_VIEW")
            if (not isinstance(b,dict) or
                (view["path"]!="DIRECT_TEXTURE_VIEW" and type(view.get("surfaceGeneration")) is not int) or
                any(k not in b or k not in view or view[k]!=b[k] for k in ("display","owner","surfaceGeneration","path"))):
                break
            name=b.get("layer","")
            if (not isinstance(name,str) or ("SurfaceView" in name)==texture or
                "app.grandvisor" not in name or (texture and b.get("sharedWindow") is not True)):
                break
            names.append(name)
        if len(names)!=2:
            receipt["reason"]="UNISOLATED_OR_MISMATCHED_LAYER"
            continue
        shared=any(v["path"].endswith("_TEXTURE_VIEW") for v in pair)
        if shared:
            receipt.update(scope="SHARED_WINDOW_ONLY",videoLayer="UNVERIFIED")
        start=a["intentAtElapsedMs"]*1000000
        end=a["readinessObservedAtElapsedMs"]*1000000
        lower,upper=start-125000000,end+125000000
        presented=defaultdict(list)
        missing=dropped=0
        seen=set()
        for name in set(names):
            for f in video[name]:
                ts,dur,token,surface=(int(f[k]) for k in ("ts","dur","token","surface"))
                if ts>upper or ts+max(0,dur)<lower-100000000:
                    continue
                if "drop" in f["presentation"].lower():
                    dropped+=1
                    continue
                if (dur<=0 or surface<=0 or token<=0 or len(sf[token])!=1 or
                    (name,surface) in seen):
                    missing+=1
                    continue
                seen.add((name,surface))
                display=sf[token][0]
                finish=int(display["ts"])+int(display["dur"])
                if (int(display["dur"])<=0 or finish<ts or
                    any(x["presentation"] not in {"On-time Present","Late Present","Early Present"}
                        for x in (f,display))):
                    missing+=1
                elif lower<=finish<=upper:
                    presented[name].append(finish)
        times=sorted(set(t for vv in presented.values() for t in vv))
        gaps=[(x,y) for x,y in zip(times,times[1:]) if y-x>100000000]
        receipt.update(unmatched=missing,dropped=dropped,frames=len(times),gapsNs=gaps)
        if gaps or dropped:
            receipt["status"]=row["status"]="REVIEW"
        elif (missing or len(set(t for t in presented[names[0]] if t<=start))<2 or
              len(set(t for t in presented[names[1]] if t>=end))<2 or
              times[0]>lower+100000000 or times[-1]<upper-100000000):
            receipt["reason"]="INCOMPLETE_TOKEN_COVERAGE"
        elif names[0]!=names[1] and (max(presented[names[0]])>end or min(presented[names[1]])<start):
            receipt["reason"]="AMBIGUOUS_HANDOFF"
        else:
            receipt["status"]="NO_WINDOW_GAP_DETECTED" if shared else "NO_LAYER_GAP_DETECTED"
