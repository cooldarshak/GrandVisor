#!/usr/bin/env python3
"""Flag visible and audible anomalies near camera changes in a local external recording.

This produces review intervals. It cannot certify camera identity, distinguish
programme silence from a dropout, or show that the recording itself never stalled.
"""
import argparse
import bisect
from collections import Counter
import json
from pathlib import Path
import re
import subprocess
import threading

from plan_a2_qualification import digest, require
from plan_a31_windows import inspect_windows, timeline
from plan_a31_evidence import changes, continuity_round_count, read

VIDEO = re.compile(r"\bn:\s*(\d+) pts:\s*(-?\d+) .*?mean:\[(\d+)] stdev:\[([0-9.]+)]")
AUDIO = re.compile(r"\bn:\s*(\d+) pts:\s*(-?\d+) .*?rate:48000 nb_samples:(\d+)")
EVENT = re.compile(r"(silence|freeze)_(start|end): ([-0-9.eE+]+)")
PREFIX = ("A22_CONTINUITY_", "A22_REPLACE_", "A22_RESTORE_AFTER_REPLACE_")
RECOVERY_PREFIX = ("A31_RECOVERY_", "A31_REPLACE_RECOVERY_")
RECOVERY = re.compile(r"A31_(?:RECOVERY_([0-5])_([0-9]{1,2})|REPLACE_RECOVERY_([0-5]))")


def parse(lines):
    frames, audio_end, active, intervals = [], None, {}, []
    audio_count = 0
    audio_start = None
    dark = None
    for line in lines:
        if "Parsed_showinfo_" in line and " pts:" in line:
            found = VIDEO.search(line)
            require(found is not None, "Unsupported video diagnostic format")
            n, pts, mean, deviation = found.groups()
            time = int(pts)
            require(int(n) == len(frames) and (not frames or time > frames[-1]), "Missing or reordered frame")
            if frames and time - frames[-1] > 100000:
                intervals.append(("VIDEO_TIMESTAMP_GAP",frames[-1],time))
            frames.append(time)
            if int(mean) <= 8 and float(deviation) <= 5:
                if dark is None:
                    dark = time
            elif dark is not None:
                intervals.append(("NEAR_BLACK",dark,time))
                dark = None
        elif "Parsed_ashowinfo_" in line and " pts:" in line:
            found = AUDIO.search(line)
            require(found is not None, "Unsupported audio diagnostic format")
            n, pts, length = map(int,found.groups())
            require(n == audio_count and length > 0, "Missing audio block")
            start = round(pts * 1e6 / 48000)
            if audio_count == 0:
                audio_start = start
            else:
                require(start >= audio_end-2000,"Overlapping or reordered audio")
                if start-audio_end > 20000:
                    intervals.append(("AUDIO_TIMESTAMP_GAP",audio_end,start))
            audio_end = round((pts+length)*1e6/48000)
            audio_count += 1
        elif "freezedetect @" in line or "silencedetect @" in line:
            match = EVENT.search(line)
            if not match:
                continue
            kind, edge, value = match.groups()
            at = round(float(value)*1e6)
            if edge == "start":
                require(kind not in active, "Repeated detector start")
                active[kind] = at
            else:
                require(kind in active and at >= active[kind], "Detector endpoints invalid")
                intervals.append((kind.upper(),active.pop(kind),at))
    require(len(frames) > 1 and audio_count > 1, "Both picture and sound are required")
    if dark is not None:
        intervals.append(("NEAR_BLACK",dark,frames[-1]))
    for kind, begin in active.items():
        intervals.append((kind.upper(),begin,audio_end if kind == "silence" else frames[-1]))
    return frames, (audio_start,audio_end), sorted(intervals,key=lambda x:x[1])


def decode(file, region=None):
    crop=""
    if region is not None:
        require(isinstance(region,list) and len(region)==4 and
                all(type(i) is int and 0<=i<=16384 for i in region) and min(region[2:])>0, "Invalid region")
        x,y,w,h = region
        crop=f"crop={w}:{h}:{x}:{y}:exact=1,"
    def log_lines():
        # Audio and video filters log from different workers. A single FFmpeg
        # invocation can interleave partial lines, losing time or frame identity.
        filters=(("0:v:0","-vf",crop+"scale=160:90,format=gray,settb=AVTB,freezedetect=n=-45dB:d=0.10,showinfo"),
                 ("0:a:0","-af","aresample=48000:async=0,ashowinfo,silencedetect=n=-50dB:d=0.02"))
        for stream, flag, chain in filters:
            args=["ffmpeg","-nostdin","-nostats","-hide_banner","-xerror","-copyts","-filter_threads","1","-threads","2",
                  "-protocol_whitelist","file","-i",str(file.resolve()),"-map",stream,flag,chain,"-f","null","-"]
            with subprocess.Popen(args,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE,text=True,errors="replace") as proc:
                timer=threading.Timer(1800,proc.kill)
                timer.start()
                try:
                    yield from proc.stderr
                    require(proc.wait()==0,"Recording did not decode completely")
                finally:
                    timer.cancel()
                    if proc.poll() is None:
                        proc.kill()
    lines=log_lines()
    try:
        return parse(lines)
    finally:
        lines.close()


def matches_recovery(report, position, label, rounds, ids):
    """Bind a recovery window to the failed selection within its own round."""
    match = RECOVERY.fullmatch(label)
    if not match or position == 0:
        return False
    round_id, slot, replace_round_id = match.groups()
    index = int(round_id if round_id is not None else replace_round_id)
    if index >= rounds:
        return False
    arms = [arm for arm in report.get("continuity") or []
            if isinstance(arm, dict) and type(arm.get("index")) is int and arm["index"] == index]
    if len(arms) != 1:
        return False
    start, end = (arms[0].get(key) for key in ("actionStart", "actionEnd"))
    if not (type(start) is int and type(end) is int and 0 <= start < position < end <= len(report["actions"])):
        return False
    prior = report["actions"][position - 1]
    prior_id = prior.get("actionId")
    if (prior.get("result") != "TERMINAL_COMPOSITION_FAILURE_RECOVERABLE" or
            not isinstance(prior_id, str) or not prior_id.startswith(str(report["run"]) + ":") or ids[prior_id] != 1):
        return False
    if slot is None:
        return prior.get("action") == f"A22_REPLACE_{index}"
    prefix = f"A22_CONTINUITY_{index}_TO_"
    selections = [name for name, _ in changes(index) if name.startswith(prefix)]
    return int(slot) < len(selections) and prior.get("action") in selections


def correlate(report, sync, observation):
    require(type(report.get("run")) is int and report["run"] > 0 and
            all(sync.get(k)==report.get(k) for k in ("run","sourceSha","apkSha256")) and
            all(re.fullmatch("[a-f0-9]{%d}" % n,report.get(k) or "") for k,n in (("sourceSha",40),("apkSha256",64))),
            "Recording belongs to another build or run")
    anchors=sync["anchors"]
    require(len(anchors)>=2, "Two independent synchronization marks required")
    clocks, stamps, errors = ([a[k] for a in anchors] for k in ("elapsedMs","recordingPtsUs","uncertaintyUs"))
    require(all(type(v) is int for v in clocks+stamps+errors) and min(clocks)>=0 and
            all(0 <= e <= 5000 for e in errors), "Invalid or uncertain synchronization")
    for a,b,x,y in zip(clocks,clocks[1:],stamps,stamps[1:]):
        require(b>a and y>x and abs(y-x-(b-a)*1000) <= (b-a)*2, "Clock reset or excessive drift")
    def pts(t):
        i=max(0,bisect.bisect_left(clocks,t)-1)
        return stamps[i]+round((t-clocks[i])*(stamps[i+1]-stamps[i])/(clocks[i+1]-clocks[i]))
    frames, audio, events = observation
    lower, upper=max(frames[0],audio[0]),min(frames[-1],audio[1])
    actions = [(index, action) for index, action in enumerate(report.get("actions", []))
               if (action.get("action") or "").startswith(PREFIX + RECOVERY_PREFIX)]
    rounds = continuity_round_count(report.get("campaignMode"))
    planned = Counter(name for i in range(rounds) for name, _ in changes(i))
    expected = sum(planned.values())
    ids = Counter(action["actionId"] for _, action in actions if isinstance(action.get("actionId"), str))
    results=[]
    for position, a in actions:
        name, key = a["action"],a.get("actionId")
        row=dict(action=name,actionId=key,appResult=a.get("result"),status="UNVERIFIED")
        results.append(row)
        if not isinstance(key,str) or not key.startswith(str(report["run"])+":") or ids[key]!=1:
            row["reason"]="UNEXPECTED_OR_DUPLICATE_ACTION"
            continue
        if name.startswith(RECOVERY_PREFIX):
            if not matches_recovery(report, position, name, rounds, ids):
                row["reason"] = "UNMATCHED_RECOVERY"
                continue
            row.update(actionScope="RECOVERY_SELECTION", expectedFeeds=1)
        else:
            if planned[name] <= 0:
                row["reason"] = "UNEXPECTED_OR_DUPLICATE_ACTION"
                continue
            planned[name] -= 1
            row["actionScope"] = "PLANNED_SELECTION"
        start,end=a.get("intentAtElapsedMs"),a.get("readinessObservedAtElapsedMs")
        if (type(start) is not int or type(end) is not int or not clocks[0]<=start-125<start<=end<end+125<=clocks[-1]):
            row["reason"]="OUTSIDE_SYNC_MARKS"
            continue
        begin,finish=pts(start-125)-max(errors),pts(end+125)+max(errors)
        left,right=bisect.bisect_left(frames,begin),bisect.bisect_right(frames,finish)
        row.update(fromPtsUs=begin,toPtsUs=finish,frames=right-left)
        if lower>begin or upper<finish or right-left<2:
            row["reason"]="RECORDING_INCOMPLETE"
            continue
        observed=[dict(kind=k,fromPtsUs=x,toPtsUs=y) for k,x,y in events if x<=finish and y>=begin]
        row.update(status="REVIEW" if observed else "NO_ANOMALY_DETECTED",events=observed)
    return dict(scope="EXTERNAL_RECORDING_SCREEN_ONLY",run=report["run"],frames=len(frames),
                expected=expected,missing=list(planned.elements()),actions=results,counts=Counter(r["status"] for r in results),
                physicalAcceptance="PENDING",cameraIdentity="INDEPENDENT_REVIEW_REQUIRED",
                scanoutAndAcousticContinuity="UNVERIFIED")


def audit(campaign, recording, sync, trace=None, processor=None):
    require(sync.get("campaignSha256")==digest(campaign) and sync.get("recordingSha256")==digest(recording),
            "Changed campaign or recording")
    from plan_a31_windows import raw_frames
    report=read(campaign)
    crop=sync.get("cropXYWH")
    observation=decode(recording,crop)
    result=correlate(report,sync,observation)
    rows=result["actions"]
    for row in rows:
        row.update(windowEvidence="UNVERIFIED",compositor={"status":"UNVERIFIED"})
    if crop:
        frames=raw_frames(recording,crop,observation[0])
        try:
            inspect_windows(report,rows,frames)
        finally:
            frames.close()
    if trace is not None:
        timeline(report,rows,trace,processor,sync.get("timeline") or {})
        result["traceSha256"]=sync["timeline"]["sha256"]
    result["counts"]=Counter(r["status"] for r in rows)
    require(sync["recordingSha256"]==digest(recording) and sync["campaignSha256"]==digest(campaign),
            "Capture changed during review")
    return dict(result,recordingSha256=sync["recordingSha256"],campaignSha256=sync["campaignSha256"])


if __name__ == "__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    for arg in ("campaign","recording","sync"):
        parser.add_argument(arg,type=Path)
    parser.add_argument("--trace",type=Path)
    parser.add_argument("--processor",type=Path)
    args=parser.parse_args()
    print(json.dumps(audit(args.campaign,args.recording,json.loads(args.sync.read_text()),args.trace,args.processor),indent=2))
