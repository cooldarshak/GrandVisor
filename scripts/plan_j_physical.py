#!/usr/bin/env python3
"""Conservative Plan J phone-log audit, not a physical acceptance decision.

Supply all rotated app log files from one capture. Never treats missing,
unqualified, fallback or different workload observations as a winner.
"""
import argparse
from collections import defaultdict
import hashlib
import json
import math
import re
from pathlib import Path
from plan_j_archive import open_log

TOKEN = re.compile(r"\b(captureId|uptimeMs|generation|requested|canonical|customCase|status|scope|inactive|feeds|requestedFeeds|decoder|requestedDecoder|requestedQuality|softwareDrm|layout|map|speed|playing|chrome|towerRequested|requestedScope|mapOpacity|towerOpacity|mapGeometry|towerGeometry|audio|captions|rustRequested)=([^\s]+)")
SOURCES = {"ENERGY_COUNTER": "energyCounter",
           "CHARGE_VOLTAGE_ESTIMATE": "chargeVoltageEstimate",
           "CURRENT_INTEGRATION_ESTIMATE": "currentIntegrationEstimate"}


def raw_energy(samples, source):
    if len(samples)<2:
        return None
    energy=charge=volt_time=0.0
    for a,b in zip(samples,samples[1:]):
        dt=b["elapsedMs"]-a["elapsedMs"]
        if not 0<dt<=6000 or any(s.get("plugged")!=0 or s.get("batteryStatus")!=3 for s in (a,b)):
            return None
        hours=dt/3600000
        if source=="ENERGY_COUNTER":
            x,y=a.get("energyNWh"),b.get("energyNWh")
            if not isinstance(x,int) or not isinstance(y,int) or min(x,y)<=0 or not 0<=x-y<=(200000*hours+10)*1000000:
                return None
            energy+=(x-y)/1000000
        elif source=="CHARGE_VOLTAGE_ESTIMATE":
            x,y=a.get("chargeUAh"),b.get("chargeUAh")
            v,w=a.get("voltageMV"),b.get("voltageMV")
            if not all(isinstance(i,int) for i in (x,y,v,w)) or min(x,y)<=0 or not 0<=x-y<=30000000*hours+1000 or not(1000<=v<=20000 and 1000<=w<=20000):
                return None
            charge+=(x-y)/1000
            volt_time+=(v+w)/2*dt
        elif source=="CURRENT_INTEGRATION_ESTIMATE":
            x,y=a.get("currentUA"),b.get("currentUA")
            v,w=a.get("voltageMV"),b.get("voltageMV")
            if not all(isinstance(i,int) for i in (x,y,v,w)) or not(-30000000<=x<=0 and -30000000<=y<=0 and 1000<=v<=20000 and 1000<=w<=20000):
                return None
            energy+=(-x*v-y*w)/2000000*hours
        else:
            return None
    if source=="CHARGE_VOLTAGE_ESTIMATE":
        energy=charge*volt_time/(samples[-1]["elapsedMs"]-samples[0]["elapsedMs"])/1000
    return energy if energy>0 else None


def audit(lines, minimum_ms=120000):
    samples, summaries, scenes = defaultdict(list), defaultdict(list), defaultdict(list)
    playback, memory, overlay, frames, video_stages, events=(defaultdict(list) for _ in range(6))
    errors = []
    for line in lines:
        try:
            for kind, target in (("SAMPLE", samples), ("SUMMARY", summaries)):
                marker = "PLAN_J_BATTERY_" + kind + " "
                if marker in line:
                    row = json.loads(line.split(marker, 1)[1].strip())
                    if row["schema"] != 1:
                        raise ValueError("unknown battery schema")
                    target[row["captureId"]].append(row)
            if "PLAN_J_PLAYBACK " in line:
                row=json.loads(line.split("PLAN_J_PLAYBACK ",1)[1].strip())
                playback[row["captureId"]].append(row)
            if "GC_PROCESS_MEMORY " in line and " planJCaptureId=" in line:
                fields=dict(re.findall(r"(\w+)=([^\s]+)",line))
                memory[fields["planJCaptureId"]].append(fields)
            if " planJCaptureId=" in line and ("OVERLAY_5S " in line or "PitwallFrames:" in line):
                fields=dict(re.findall(r"(\w+)=([^\s]+)",line))
                (overlay if "OVERLAY_5S " in line else frames)[fields["planJCaptureId"]].append(fields)
            if "PLAN_J_VIDEO_STAGE " in line:
                fields=dict(re.findall(r"(\w+)=([^\s]+)",line.split("PLAN_J_VIDEO_STAGE ",1)[1]))
                video_stages[fields["captureId"]].append(fields)
            if "PitwallPlayback" in line and " planJCaptureId=" in line:
                fields=dict(re.findall(r"(\w+)=([^\s]+)",line))
                events[fields["planJCaptureId"]].append(fields)
            if "PLAN_J_SCENE " in line:
                part = line.split("PLAN_J_SCENE ", 1)[1]
                fields = dict(TOKEN.findall(part))
                if "captureId" in fields and "uptimeMs" in fields:
                    # The vector/effective text is retained exactly, separately.
                    fields["raw"] = part.split(" captureId=", 1)[0]
                    scenes[fields["captureId"]].append(fields)
        except (ValueError, KeyError, TypeError) as exc:
            errors.append(str(exc))
    result = []
    for cid in sorted(set(samples) | set(summaries) | set(scenes)):
        # Exact copies can recur in rotating-log context. Conflicting rows
        # for the same index still fail the sequence check.
        def unique(rows):
            return list({json.dumps(row,sort_keys=True):row for row in rows}.values())
        raw = sorted(unique(samples[cid]), key=lambda x: x["index"])
        summaries[cid]=unique(summaries[cid])
        proof = sorted(unique(scenes[cid]), key=lambda x: int(x["uptimeMs"]))
        issues = []
        if len(summaries[cid]) != 1:
            issues.append("MISSING_OR_DUPLICATE_SEAL")
        seal = summaries[cid][0] if len(summaries[cid]) == 1 else {}
        if len(raw) < 2 or [r["index"] for r in raw] != list(range(len(raw))):
            issues.append("MISSING_OR_DUPLICATE_SAMPLES")
        if seal.get("sampleCount") != len(raw):
            issues.append("SAMPLE_COUNT_MISMATCH")
        duration = raw[-1]["elapsedMs"] - raw[0]["elapsedMs"] if raw else 0
        if duration < minimum_ms or seal.get("durationMs") != duration:
            issues.append("SHORT_OR_MISMATCHED_DURATION")
        if any(not 0 < b["elapsedMs"] - a["elapsedMs"] <= 6000
               for a, b in zip(raw, raw[1:])):
            issues.append("BATTERY_SAMPLE_GAP")
        if any(r.get("plugged") != 0 or r.get("batteryStatus") != 3 for r in raw):
            issues.append("NOT_CONTINUOUS_DISCHARGE")
        if seal.get("sealed") is not True or seal.get("dropped") != 0:
            issues.append("INCOMPLETE_WINDOW_SEAL")
        if seal.get("status") != "QUALIFIED_GAUGE_WINDOW":
            issues.append("UNQUALIFIED_GAUGE")
        source = seal.get("selectedSource")
        method = seal.get(SOURCES.get(source, ""), {})
        energy = seal.get("selectedMWh")
        if (not isinstance(energy, (int, float)) or not math.isfinite(energy) or energy <= 0
                or method.get("reason") != "QUALIFIED" or method.get("unit") != "mWh"
                or method.get("validMs") != duration or method.get("value") != energy):
            issues.append("INVALID_ENERGY_METHOD")
        # Samsung and other vendor gauges can disagree by three orders of
        # magnitude despite nominal Android units. Do not infer a scale factor.
        estimates=[value for method in SOURCES for value in [raw_energy(raw,method)] if value is not None and value>0]
        if len(estimates)>=2 and max(estimates)/min(estimates)>10.0:
            issues.append("BATTERY_GAUGE_DISAGREEMENT")
        recomputed=raw_energy(raw,source)
        if recomputed is None or not isinstance(energy,(int,float)) or not math.isclose(recomputed,energy,rel_tol=1e-5,abs_tol=0.001):
            issues.append("RAW_ENERGY_MISMATCH")
        if duration > 0 and isinstance(energy, (int, float)):
            power = seal.get("averageMW")
            if not isinstance(power, (int, float)) or not math.isclose(power, energy * 3600000 / duration, rel_tol=1e-6):
                issues.append("POWER_UNIT_MISMATCH")
        inside = [p for p in proof if raw and raw[0]["elapsedMs"] <= int(p["uptimeMs"]) <= raw[-1]["elapsedMs"]]
        if (not inside or int(inside[0]["uptimeMs"]) - raw[0]["elapsedMs"] > 3000
                or raw[-1]["elapsedMs"] - int(inside[-1]["uptimeMs"]) > 3000
                or any(not 0 < int(b["uptimeMs"]) - int(a["uptimeMs"]) <= 3000
                       for a, b in zip(inside, inside[1:]))):
            issues.append("SCENE_COVERAGE_GAP")
        if any(p.get("status") not in ("ORIGINAL", "ACTIVATED", "NO_ACTIVE_HUD")
               or p.get("inactive") == "true" for p in inside):
            issues.append("RENDERER_NOT_ACTIVATED")
        if inside and any(p.get("requestedScope")!=p.get("scope") for p in inside):
            issues.append("REQUESTED_HUD_SCOPE_NOT_ACTIVE")
        if inside and len({p["raw"] for p in inside}) != 1:
            issues.append("SCENE_OR_WORKLOAD_CHANGED")
        if any(p.get("speed") not in ("1", "1.0") or p.get("feeds") not in tuple(map(str, range(1, 9)))
               for p in inside):
            issues.append("INVALID_PLAYBACK_WORKLOAD")
        video=sorted(unique(playback[cid]),key=lambda r:r["elapsedMs"])
        mem=sorted(unique(memory[cid]),key=lambda r:int(r["uptimeMs"]))
        def in_window(rows,key):
            return [r for r in rows if raw and raw[0]["elapsedMs"]<=int(r[key])<=raw[-1]["elapsedMs"]]
        video=in_window(video,"elapsedMs");mem=in_window(mem,"uptimeMs")
        if not raw or not video or video[0]["elapsedMs"]-raw[0]["elapsedMs"]>6000 or raw[-1]["elapsedMs"]-video[-1]["elapsedMs"]>6000 or any(not 0<b["elapsedMs"]-a["elapsedMs"]<=6000 for a,b in zip(video,video[1:])):
            issues.append("VIDEO_COVERAGE_GAP")
        def workload(v):
            return [v.get(k) for k in ("build","sourceSha","versionCode","versionName","package","model","sdk","abi","hardware","fingerprint","brightness","windowBrightness","configuredPeakHz","configuredMinHz","decoderMode","decoderCount","singleScene","route","atlasRustRequested","archiveStitchingActual","networkType","epoch","speed")]+[
                [f.get(k) for k in ("contentId","channelId","requested","actualWidth","actualHeight","codedWidth","codedHeight","codedFps","softwareDrm","drmSecurityLevel","decoder","activeDecoders","drmKeysLoaded","audible","geometry")] for f in v["feeds"]]
        if video:
            if not str(video[0].get("model","")).upper().startswith("SM-S908") or video[0].get("sdk",0)<31 or not str(video[0].get("abi","")).startswith(("arm64","armeabi")):
                issues.append("TARGET_DEVICE_UNCONFIRMED")
            if any(workload(v)!=workload(video[0]) for v in video):
                issues.append("ACTUAL_VIDEO_WORKLOAD_CHANGED")
            if any(not v.get("playing") or v.get("cast") or v.get("speed")!=1 or not v.get("feeds") or any(not f.get("actualWidth") or not f.get("actualHeight") or f.get("coolingOff") or f.get("heldForSpeed") or f.get("heldForDecoder") for f in v["feeds"]) for v in video):
                issues.append("ACTUAL_VIDEO_UNQUALIFIED")
            if any(v.get("singleScene") and v.get("decoderCount")!=1 for v in video):
                issues.append("DECODER_COUNT_MISMATCH")
            if inside and any(len(v["feeds"])!=int(inside[0].get("feeds","0")) for v in video):
                issues.append("FEED_COUNT_MISMATCH")
            if len(video)>1 and video[-1]["positionMs"]-video[0]["positionMs"]<.95*(video[-1]["elapsedMs"]-video[0]["elapsedMs"]):
                issues.append("VIDEO_PROGRESS_REGRESSION")
        if len(mem)<2 or (raw and mem and (int(mem[0]["uptimeMs"])-raw[0]["elapsedMs"]>20000 or raw[-1]["elapsedMs"]-int(mem[-1]["uptimeMs"])>20000)) or any(not r.get("pssKiB","").isdigit() for r in mem):
            issues.append("MEMORY_COVERAGE_MISSING")
        pss=[int(r["pssKiB"]) for r in mem if r.get("pssKiB","").isdigit()]
        if any(int(b["uptimeMs"])-int(a["uptimeMs"])>20000 for a,b in zip(mem,mem[1:])):issues.append("MEMORY_COVERAGE_GAP")
        cpu=None
        if len(mem)>=2:
            try:
                dc=int(mem[-1]["processCpuMs"])-int(mem[0]["processCpuMs"]);dt=int(mem[-1]["uptimeMs"])-int(mem[0]["uptimeMs"])
                if dc>=0 and dt>0:cpu=100*dc/dt
            except (KeyError,ValueError):pass
        def complete_intervals(rows):
            return [r for r in in_window(unique(rows),"uptimeMs")
                    if 0<int(r.get("intervalMs","0")) and int(r["uptimeMs"])-int(r["intervalMs"])>=raw[0]["elapsedMs"]]
        frame_rows=[r for r in complete_intervals(frames[cid]) if r.get("role")=="player"]
        overlay_rows=complete_intervals(overlay[cid])
        stage_rows=complete_intervals(video_stages[cid])
        event_rows=in_window(unique(events[cid]),"uptimeMs")
        stages=defaultdict(list)
        for x in overlay_rows:
            if x.get("owner"):stages[x["owner"]].append(x)
        frame_count=sum(int(x.get("frames","0")) for x in frame_rows)
        frame_coverage=sum(int(x.get("intervalMs","0")) for x in frame_rows if x.get("role")=="player")
        slow=sum(int(x.get("slow","0")) for x in frame_rows)
        missed=sum(int(x.get("missedReports","0")) for x in frame_rows)
        def integers(rows,key):
            vals=[int(x[key]) for x in rows if re.fullmatch(r"[0-9]+",x.get(key,""))]
            return vals if len(vals)==len(rows) and vals else None
        def stats(vals):
            if not vals:return None
            return {"start":vals[0],"end":vals[-1],"median":__import__("statistics").median(vals),
                    "p95":sorted(vals)[math.ceil(.95*len(vals))-1],"peak":max(vals),"growth":vals[-1]-vals[0]}
        def total(rows,key):
            v=integers(rows,key);return sum(v) if v is not None else None
        def maximum(rows,key):
            v=integers(rows,key);return max(v) if v is not None else None
        def histogram(rows,key,bounds):
            if not rows:return None
            try:
                bins=[list(map(int,x[key].split(","))) for x in rows]
                if any(len(b)!=len(bounds) or min(b)<0 for b in bins):return None
                values=list(map(sum,zip(*bins)));n=sum(values)
                if not n:return None
                rank=math.ceil(n*.95);seen=0
                for bound,count in zip(bounds,values):
                    seen+=count
                    if seen>=rank:return {"p95Upper":bound,"bins":values,"samples":n}
            except (KeyError,ValueError):return None
        stage_summary={owner:{"samples":total(rows,"samples"),"maxUs":maximum(rows,"maxUs"),
            "freshMediaSamples":total(rows,"freshMediaSamples"),"maxFreshGapMs":maximum(rows,"maxFreshGapMs"),
            "backwardsMedia":total(rows,"backwardsMedia"),
            "duration":histogram(rows,"binsUs250_500_1000_2000_4000_8000_16000_32000",[250,500,1000,2000,4000,8000,16000,32000,None])}
            for owner,rows in stages.items()}
        scene_stage=None
        if stage_rows:
            stage_rows.sort(key=lambda x:int(x["uptimeMs"]))
            stable=len({(x["owner"],x["epoch"],x["route"]) for x in stage_rows})==1
            continuous=all(0<int(b["uptimeMs"])-int(a["uptimeMs"])<=8000 for a,b in zip(stage_rows,stage_rows[1:]))
            interval=total(stage_rows,"intervalMs")
            complete=stable and continuous and interval is not None and interval>=max(0,duration-15000)
            scene_stage={"qualified":complete,"intervalMs":interval,"windows":len(stage_rows),
                "latched":total(stage_rows,"latched"),"uniqueSubmits":total(stage_rows,"uniqueSubmits"),
                "maxGapMs":maximum(stage_rows,"maxGapMs"),"callbackGaps":total(stage_rows,"callbackGaps"),
                "duplicateDraws":total(stage_rows,"duplicateDraws"),"unavailableDraws":total(stage_rows,"unavailableDraws"),
                "timestampRegressions":total(stage_rows,"timestampRegressions"),"physicalPresentation":"UNKNOWN"}
        active_feeds={str(f.get("feedOwner")) for v in video for f in v["feeds"] if f.get("activeDecoders",0)>0}
        event_rows=[x for x in event_rows if x.get("feed") in active_feeds]
        buffer_events=[x for x in event_rows if x.get("event")=="buffer-episode" and x.get("phase")=="REBUFFER"]
        # A steady window with every active player READY at both boundaries
        # can report zero completed buffer episodes, not zero network stalls.
        ready_bounds=bool(active_feeds) and bool(video) and all(
            f.get("state")==3 for v in (video[0],video[-1]) for f in v["feeds"]
            if str(f.get("feedOwner")) in active_feeds)
        playback_events={"rebufferCount":len(buffer_events) if ready_bounds else None,
            "rebufferMs":(total(buffer_events,"durationMs") if buffer_events else 0) if ready_bounds else None,
            "seekRenderedMs":[int(x["elapsedMs"]) for x in event_rows if x.get("event")=="seek-rendered" and x.get("elapsedMs","").isdigit()],
            "startupRenderedMs":[int(x["elapsedMs"]) for x in event_rows if x.get("event") in ("startup-rendered","archive-startup-rendered") and x.get("elapsedMs","").isdigit()],
            "discontinuities":len([x for x in event_rows if x.get("event")=="discontinuity"]),
            "errors":len([x for x in event_rows if x.get("event")=="error"]),
            "qualification":"OBSERVED_PLAYER_STATE_EVENTS_NOT_NETWORK_CAUSE_OR_SCANOUT"}
        memory_summary={k:stats(integers(mem,k)) for k in ("pssKiB","rssKiB","platformGraphicsKiB","platformNativeHeapKiB","platformJavaHeapKiB","jvmUsedBytes","nativeHeapAllocatedBytes","nativeEngineReservedBytes","media3InUseBytes","hudWorkers","hudQuarantinedWorkers","hudRawSurfaceOwners")}
        gc_summary={k:(v[-1]-v[0] if v and len(v)>=2 and all(a<=b for a,b in zip(v,v[1:])) else None)
                    for k in ("gcCount","gcTimeMs","gcAllocatedBytes") for v in [integers(mem,k)]}
        def delta(key):
            # Hidden logical atlas tiles may reference the same player, or a
            # dormant decoder. Count each visible active decoder owner once.
            # Counter replacement/reset invalidates the window.
            if len(video)<2:return None
            previous=None;total=0
            for v in video:
                owners={}
                for f in v["feeds"]:
                    if f.get("activeDecoders",0)<=0:continue
                    owner=(f.get("playerOwner"),f.get("counterOwner"))
                    value=f.get(key)
                    if None in owner or not isinstance(value,int) or value<0:return None
                    if owner in owners and owners[owner]!=value:return None
                    owners[owner]=value
                if not owners or len(owners)!=v.get("decoderCount"):return None
                if previous is not None:
                    if owners.keys()!=previous.keys() or any(owners[k]<previous[k] for k in owners):return None
                    total+=sum(owners[k]-previous[k] for k in owners)
                previous=owners
            return total
        if inside and any(p.get("playing")!="true" or p.get("chrome")!="false" for p in inside):
            issues.append("CONTROLS_OR_PAUSE_DURING_WINDOW")
        gauge_issues={"UNQUALIFIED_GAUGE","INVALID_ENERGY_METHOD","RAW_ENERGY_MISMATCH","POWER_UNIT_MISMATCH","BATTERY_GAUGE_DISAGREEMENT"}
        screen_issues=[x for x in issues if x not in gauge_issues]
        refresh=[v.get("displayHz") for v in video]
        result.append({"captureId": cid, "status": "GAUGE_AND_SCENE_SCREEN_ONLY" if not issues else "INCONCLUSIVE",
                       "screenQualified":not screen_issues,"screenIssues":screen_issues,"refreshSamplesHz":refresh,
                       "issues": issues, "scene": inside[0] if inside else None,
                       "battery": seal, "rawSampleCount": len(raw), "videoSamples":len(video), "memorySamples":len(mem),
                       "actualWorkload":workload(video[0]) if video else None,
                       "videoStart":video[0] if video else None,"videoEnd":video[-1] if video else None,
                       "memoryStart":mem[0] if mem else None,"memoryEnd":mem[-1] if mem else None,
                       "elapsedStartMs":raw[0]["elapsedMs"] if raw else None,"elapsedEndMs":raw[-1]["elapsedMs"] if raw else None,
                       "pssKiB":{"start":pss[0],"end":pss[-1],"peak":max(pss),"median":__import__("statistics").median(pss),"p95":sorted(pss)[math.ceil(.95*len(pss))-1],"growth":pss[-1]-pss[0]} if pss else None,
                       "cpuSingleCorePercent":cpu,"windowFrames":frame_count,"windowSlowFrames":slow,"windowMissedReports":missed,"windowCoverageMs":frame_coverage,
                       "overlayStages":stage_summary,"videoStage":scene_stage,"playbackEvents":playback_events,
                       "memoryCategories":memory_summary,"gc":gc_summary,
                       "decoderRenderedDelta":delta("rendered"),"decoderDroppedDelta":delta("dropped"),"decoderSkippedDelta":delta("skipped"),
                       "metricQualification":"WINDOW_AND_DECODER_PROXY_NOT_PHYSICAL_SCANOUT"})
    return {"schema": 1, "parseErrors": errors, "captures": result,
            "qualification": "NO_WINNER; requires matching APK, actual qualities, physical identity, performance and independent blocks"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", nargs="+", type=Path)
    parser.add_argument("--minimum-ms", type=int, default=120000)
    args = parser.parse_args()
    def lines():
        for path in args.logs:
            with open_log(path, errors="replace") as stream:
                yield from stream
    output = audit(lines(), args.minimum_ms)
    output["files"] = [{"file": p.name, "sha256": hashlib.sha256(p.read_bytes()).hexdigest()} for p in args.logs]
    print(json.dumps(output, indent=2, allow_nan=False))
    return 0 if output["captures"] and not output["parseErrors"] and all(
        c["status"] == "GAUGE_AND_SCENE_SCREEN_ONLY" for c in output["captures"]) else 2


if __name__ == "__main__":
    raise SystemExit(main())
