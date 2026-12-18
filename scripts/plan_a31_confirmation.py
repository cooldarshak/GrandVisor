#!/usr/bin/env python3
"""Compare device metrics from already sealed A2 physical campaign receipts."""
import argparse
from collections import Counter, defaultdict
import json
from pathlib import Path
import random
import subprocess
import plan_a31_scheduling as scheduling
from statistics import median

from plan_a2_physical_campaign import review
from plan_a31_evidence import number, battery_state, battery_temperature, sample_fault, memory_samples
from plan_a2_review_overlay_pairs import artifact, review as review_aa


# Detailed playback observes on a 250 ms cadence. Compare actual timestamps
# without requiring two Android threads to wake at the same tick.
SAMPLE_CLOCK_TOLERANCE_MS = 250


def paired_sampling(first, second):
    a, b = ([s["elapsedMs"] for s in record["samples"]] for record in (first, second))
    if len(a) != len(b):
        return None
    skew = max(abs(x-y) for x, y in zip(a,b))
    return skew if skew <= SAMPLE_CLOCK_TOLERANCE_MS else None


def calibrate(record, arm, cell, root):
    """Resolve independently witnessed lean/detail captures in the same scope."""
    calibration = record.get("observerCalibration")
    if not calibration:
        return None
    report = json.loads(artifact(root, calibration["report"], calibration["reportSha256"]).read_text())
    witnesses = calibration["witnesses"]
    if (report["kind"] != "A2_OBSERVER_AA" or report["sourceSha"] != arm["appSourceSha"] or
            report["apkSha256"] != arm["apkSha256"] or len(witnesses) != 6 or
            any(any(w.get(k) != arm[k] for k in ("scopeSha256","physicalDeviceTag","bootEpochTag")) or
                w["windowEndMonoNs"] > arm["startMonotonicNs"] for w in witnesses)):
        raise ValueError("observer scope mismatch or stale calibration")
    overlay=cell["overlays"]
    expected=(cell["feeds"], cell["speed"], overlay in ("MAP","BOTH"), overlay in ("TOWER","BOTH"),
              "OFF" if all(s.get("thermalPlaybackAdaptation") is False for s in record["samples"]) else record["samples"][0]["thermalStatus"])
    for row in report["cells"]:
        if tuple(row.get(k) for k in ("feeds","playbackSpeed","map","tower","thermal")) != expected:
            raise ValueError("observer workload mismatch")
    checked = review_aa(report,witnesses,root)
    noise = checked["reviewedObserverMaxAbsCpuPercentagePoints"]
    if not number(noise):
        raise ValueError("unverified observer calibration")
    return dict(maxPoints=noise, signedPoints=[p["cpuDeltaPercentagePoints"] for p in checked["pairs"]],
                run=report["run"],reportSha256=calibration["reportSha256"])



def meter_window(record, arm, root):
    """Use only a separately captured cumulative meter reading, never a CPU estimate."""
    if "externalPower" not in record:
        return None
    source=record["externalPower"]
    name=source["file"]
    data=json.loads(artifact(root,name,arm["artifacts"][name]).read_text())
    calibration=json.loads(artifact(root,source["calibration"],source["calibrationSha256"]).read_text())
    meter=calibration["meterTag"]
    if (not isinstance(meter,str) or not meter.strip() or meter!=data["meterTag"] or
        data["clock"] not in ("BOOTTIME","METER_MONOTONIC") or data["scope"]!="WHOLE_DEVICE" or
        any(data[k]!=arm[k] for k in ("appSourceSha","apkSha256","physicalDeviceTag","bootEpochTag",
                                     "scopeSha256","arm","cell","pair"))):
        raise ValueError("Meter or workload changed")
    measured=calibration["meterMilliJoules"]
    reference=calibration["referenceMilliJoules"]
    if (not number(measured) or not number(reference) or not min(measured,reference)
            or not str(calibration.get("referenceTag") or "").strip()):
        raise ValueError("Missing calibration")
    rows=data["readings"]
    times=[r["monotonicNs"] for r in rows]
    energy=[r["milliJoules"] for r in rows]
    start,end=arm["startMonotonicNs"],arm["endMonotonicNs"]
    if (len(rows)<2 or type(start) is not int or type(end) is not int or not 0<=start<end or
        not all(type(t) is int and t>=0 for t in times) or not all(number(j) for j in energy) or
        any(a>=b for a,b in zip(times,times[1:])) or any(a>b for a,b in zip(energy,energy[1:]))):
        raise ValueError("Invalid meter interval or reset")
    if data["clock"]=="BOOTTIME":
        if times[0]!=start or times[-1]!=end:
            raise ValueError("Meter endpoints differ from arm")
        low=high=energy[-1]-energy[0]
        spans=[0,0]
    else:
        # A hardware reading is sampled between two device BOOTTIME stamps.
        # Do not assume clock rate, latency or linear power between readings.
        ranges=[(r.get("bootBeforeNs"),r.get("bootAfterNs")) for r in rows]
        if (any(type(a) is not int or type(b) is not int or not 0<=a<=b for a,b in ranges)
                or any(a[1]>=b[0] for a,b in zip(ranges,ranges[1:]))):
            raise ValueError("Ambiguous device clock samples")
        def bracket(boundary):
            before=next((i for i in reversed(range(len(rows))) if ranges[i][1]<=boundary),None)
            after=next((i for i in range(len(rows)) if ranges[i][0]>=boundary),None)
            if before is None or after is None:
                raise ValueError("External clock does not bracket the arm")
            return before,after,ranges[after][1]-ranges[before][0]
        a,b,left=bracket(start)
        c,d,right=bracket(end)
        if b>=c:
            raise ValueError("Missing interior meter interval")
        low,high=energy[c]-energy[b],energy[d]-energy[a]
        spans=[left,right]
    low,high=low*reference/measured,high*reference/measured
    if not number(low) or not number(high) or not high:
        raise ValueError("No observed discharge")
    return dict(milliJoules=low if low==high else None,calibration=source["calibrationSha256"],
                points=len(rows),clock=data["clock"],endpointSpansNs=spans,milliJoulesBounds=[low,high])


def paired_metrics(control, candidate, meters=(None,None)):
    """Require observed stable conditions and matching independent captures."""
    controls = []
    if len(meters)!=2 or (any(meters) and
        (not all(meters) or meters[0]["calibration"]!=meters[1]["calibration"] or
         meters[0].get("clock")!=meters[1].get("clock"))):
        return {"reason":"POWER_SOURCE_MISMATCH"}
    for record,meter in zip((control,candidate),meters):
        rows = record.get("samples", [])
        if len(rows) < 3 or not all(number(r.get("elapsedMs")) for r in rows):
            return {"reason": "INSUFFICIENT_SAMPLES"}
        times = [r["elapsedMs"] for r in rows]
        if times[0] != 0 or times[-1] < 60000 or any(b <= a for a, b in zip(times, times[1:])):
            return {"reason": "INVALID_WINDOW"}
        fault = sample_fault(rows)
        if fault:
            return {"reason": fault}
        adjusts = any(r.get("thermalPlaybackAdaptation") is not False for r in rows)
        if adjusts and not all(type(r.get("thermalStatus")) is int and 0 <= r["thermalStatus"] < 3 for r in rows):
            return {"reason": "THERMAL_STRESS_OR_UNKNOWN"}
        if any(not number(r.get("processCpuMs")) or not number(r.get("pssKiB")) or not r["pssKiB"]
               for r in rows):
            return {"reason": "INVALID_METRIC"}
        if any(b["processCpuMs"] < a["processCpuMs"] for a, b in zip(rows, rows[1:])):
            return {"reason": "COUNTER_RESET"}
        if record.get("cadenceStable") is not True or record.get("actualOwnerVerified") is not True:
            return {"reason": "CADENCE_OR_OWNER_UNKNOWN"}
        noise = record.get("observerNoisePoints")
        if not number(noise):
            return {"reason": "MISSING_AA_NOISE"}
        joules = [r.get("energyNwh") for r in rows]
        discharge = all(number(v) for v in joules) and all(battery_state(r) == 0 for r in rows) and all(
            a >= b for a, b in zip(joules, joules[1:])) and joules[0] > joules[-1]
        cpu = rows[-1]["processCpuMs"] - rows[0]["processCpuMs"]
        energy_mj = (joules[0] - joules[-1])*0.0036 if discharge else None
        if meter:
            energy_mj=meter["milliJoules"]
            discharge=energy_mj is not None
        frames = [r.get("renderedFrames") for r in rows]
        rendered = frames[-1] - frames[0] if all(type(f) is int and f >= 0 for f in frames) and all(
            b >= a for a, b in zip(frames, frames[1:])) else None
        temps = [battery_temperature(r) for r in rows]
        rise = (temps[-1] - temps[0])/10 if all(number(t) for t in temps) else None
        controls.append(dict(renderedFrames=rendered,externalPower=meter,
                             energySource="EXTERNAL" if meter else ("BATTERY" if discharge else "UNAVAILABLE"),
                             renderedFps=1000*rendered/times[-1] if rendered else None,
                             deviceJoulesPerMinute=energy_mj * 60 / times[-1] if discharge else None,
                             deviceMilliJoulesPerFrame=energy_mj/rendered if discharge and rendered else None,
                             batteryRiseC=rise, cpuMs=cpu, wallMs=times[-1], cpuPct=100*cpu/times[-1],
                             componentPeaks=memory_samples(rows),
                             medianPssMiB=median(r["pssKiB"] for r in rows)/1024,
                             peakPssMiB=max(r["pssKiB"] for r in rows)/1024,
                             meanDeviceMw=energy_mj*1000/times[-1] if discharge else None,
                             thermal=[r.get("thermalStatus") for r in rows], adjusts=adjusts, noise=noise))
    a, b = controls
    sample_skew = paired_sampling(control, candidate)
    if sample_skew is None:
        return {"reason": "SAMPLING_MISMATCH"}
    if a["adjusts"] != b["adjusts"]:
        return {"reason": "THERMAL_POLICY_MISMATCH"}
    if a["adjusts"] and len(set(a["thermal"] + b["thermal"])) != 1:
        return {"reason": "THERMAL_DRIFT"}
    if not a["cpuPct"] or not b["cpuPct"]:
        return {"reason": "EMPTY_CPU"}
    bounds=None
    if all(m and "milliJoulesBounds" in m for m in meters):
        base_range,test_range=(m["milliJoulesBounds"] for m in meters)
        bounds = [1000*(test_range[0]/b["wallMs"] - base_range[1]/a["wallMs"]),
                  1000*(test_range[1]/b["wallMs"] - base_range[0]/a["wallMs"])]
    power_delta = (None if None in (a["meanDeviceMw"], b["meanDeviceMw"])
                   else b["meanDeviceMw"] - a["meanDeviceMw"])
    return {"thermalContext": "MATCHED" if all(type(t) is int and 0<=t<=6 for t in a["thermal"]+b["thermal"]) and len(set(a["thermal"] + b["thermal"])) == 1 else "MIXED_OR_UNKNOWN",
            "control": a, "candidate": b, "powerDeltaBoundsMw":bounds,
            "sampleClockMaxSkewMs":sample_skew,
            "powerDeltaUpperMw":bounds[1] if bounds is not None else power_delta,
            "cpuPoints": b["cpuPct"] - a["cpuPct"],
            "cpuRelativePct": 100*(b["cpuPct"]/a["cpuPct"]-1),
            "peakPssRelativePct": 100*(b["peakPssMiB"]/a["peakPssMiB"]-1),
            "batteryRiseDeltaC": None if None in (a["batteryRiseC"], b["batteryRiseC"])
                                 else b["batteryRiseC"] - a["batteryRiseC"],
            "powerDeltaMw": power_delta}


def estimate(rows, key):
    # Stratify by order so bootstrapping does not resample AB as BA.
    rng = random.Random(3101)
    by_order = [[r[key] for r in rows if r["order"] == order and r[key] is not None]
                for order in ("AB", "BA")]
    if min(map(len, by_order)) < 3:
        return {"counts": list(map(len, by_order)), "status": "INSUFFICIENT_BALANCED_PAIRS"}
    values = sum(by_order, [])
    centre = median(values)
    draws = sorted(median(sum((rng.choices(group, k=len(group)) for group in by_order), []))
                   for _ in range(2000))
    return {"n": len(values), "median": centre,
            "mad": median(abs(x-centre) for x in values), "bootstrap95": [draws[49], draws[1949]]}


def overlay_contrasts(valid, cells):
    """Difference of overlay increments on the same workload, boot and thermal class."""
    off = {}
    def key(cell, trial):
        return (cell["device"], cell["network"], cell["speed"], cell["feeds"],
                trial["pair"], trial["workload"], trial["boot"], trial["control"]["thermal"][0] if trial["control"].get("adjusts", True) else "OFF")
    for name, trials in valid.items():
        if cells[name]["overlays"] == "OFF":
            for trial in trials:
                if trial["workload"]:
                    off[key(cells[name], trial)] = trial
    results = {}
    for name, trials in valid.items():
        if cells[name]["overlays"] == "OFF":
            continue
        contrasts = []
        all_processes = []
        for trial in trials:
            baseline = off.get(key(cells[name], trial))
            if not baseline:
                continue
            a, b = [trial[k]["cpuPct"] - baseline[k]["cpuPct"] for k in ("control", "candidate")]
            noise = max(r[k]["noise"] for r in (trial, baseline) for k in ("control", "candidate"))
            contrasts.append(dict(pair=trial["pair"], order=trial["order"], controlPoints=a,
                                  candidatePoints=b, deltaPoints=b-a, noisePoints=noise,
                                  relativePct=100*(b/a-1) if a > noise and b >= 0 else None))
            # A process-local win may merely shift work to another app process.
            # Compare all four scheduling windows, including the overlay-off pair.
            traces = [r.get("scheduling") or [] for r in (trial, baseline)]
            if any(len(group) != 2 for group in traces):
                continue
            cpu = [v["appCpuPct"] for group in traces for v in group]
            control, candidate = cpu[0]-cpu[2], cpu[1]-cpu[3]
            comparable = all(scheduling.comparable_limits(pair) == "MATCHED_STABLE_CEILINGS"
                             for pair in (traces[0], traces[1], [traces[0][0],traces[1][0]]))
            calibrated = all(len(r.get("observerCalibration", [])) == 2 and all(r["observerCalibration"])
                             for r in (trial, baseline))
            all_processes.append(dict(pair=trial["pair"], order=trial["order"], offOrder=baseline["order"],
                controlPoints=control, candidatePoints=candidate, deltaPoints=candidate-control,
                noisePoints=noise, sameLimits=comparable, calibrated=calibrated,
                relativePct=100*(candidate/control-1) if control > noise and candidate >= 0 else None))
        app_relative = estimate(all_processes, "relativePct")
        app_delta = estimate(all_processes, "deltaPoints")
        app_target = (cells[name]["overlays"] == "MAP" and len(all_processes) == len(trials) and
                      all(r["calibrated"] and r["sameLimits"] and r["relativePct"] is not None for r in all_processes)
                      and "bootstrap95" in app_relative and app_relative["bootstrap95"][1] <= -25
                      and app_delta["bootstrap95"][1] < -max(r["noisePoints"] for r in all_processes)
                      and min(Counter(r["offOrder"] for r in all_processes)[key] for key in ("AB","BA")) >= 3)
        relative = estimate(contrasts, "relativePct")
        absolute = estimate(contrasts, "deltaPoints")
        results[name] = dict(trials=contrasts, relativePct=relative, deltaPoints=absolute,
            scope="MAIN_PROCESS_ONLY", allApp=dict(scope="MAIN_PLUS_APP_WORKERS",trials=all_processes,
                relativePct=app_relative,deltaPoints=app_delta,calibratedMapCpuTargetObserved=app_target),
            mapCpuTargetObserved=cells[name]["overlays"] == "MAP" and
                "bootstrap95" in relative and relative["bootstrap95"][1] <= -25 and
                absolute["bootstrap95"][1] < -max(c["noisePoints"] for c in contrasts))
    return results


def endurance_window(record, duration_ms, meter=None):
    """Summarise one endurance window, keeping thermal stops as observations."""
    samples = record.get("samples") or []
    times = [s["elapsedMs"] for s in samples]
    if (len(times)<3 or not all(number(t) for t in times) or times[0]!=0 or times[-1]!=duration_ms
            or any(a>=b for a,b in zip(times,times[1:]))):
        raise ValueError("Invalid endurance clock")
    fault = sample_fault(samples)
    if fault:
        raise ValueError(fault)
    levels=[s.get("thermalStatus") for s in samples]
    measured=all(type(s) is int and 0<=s<=6 for s in levels)
    severe=next((t for t,s in zip(times,levels) if type(s) is int and 3<=s<=6),None)
    counts=[s.get("renderedFrames") for s in samples]
    fps=[]
    if all(type(f) is int and f>=0 for f in counts) and all(b>=a for a,b in zip(counts,counts[1:])):
        fps=[1000*(b-a)/(t1-t0) for a,b,t0,t1 in zip(counts,counts[1:],times,times[1:])]
    values=[s.get("energyNwh") for s in samples]
    discharge=(all(number(v) for v in values) and all(battery_state(s)==0 for s in samples)
               and all(a>=b for a,b in zip(values,values[1:])) and values[0]>values[-1])
    energy=(values[0]-values[-1])*0.0036 if discharge else None
    if meter:
        energy=meter["milliJoules"]
        discharge=energy is not None
    frames=counts[-1]-counts[0] if fps else None
    temp=[battery_temperature(s) for s in samples]
    have_temp=all(number(v) for v in temp)
    return dict(durationMs=duration_ms, observedSamples=len(samples),
                adjusts=any(s.get("thermalPlaybackAdaptation") is not False for s in samples),
                meterCalibration=meter["calibration"] if meter else None,
                meterClock=meter.get("clock") if meter else None, externalPower=meter,
                maxSamplingIntervalMs=max(b-a for a,b in zip(times,times[1:])),
                firstSevereSampleMs=severe, thermalCoverage=measured,
                initialThermal=levels[0], peakThermal=max(levels) if measured else None,
                initialBatteryC=temp[0]/10 if have_temp else None,
                batteryRiseC=(temp[-1]-temp[0])/10 if have_temp else None,
                frames=frames, meanFps=1000*frames/duration_ms if fps else None,
                slowestIntervalFps=min(fps) if fps else None, lastIntervalFps=fps[-1] if fps else None,
                joulesPerMinute=energy*60/duration_ms if discharge else None,
                milliJoulesPerFrame=energy/frames if discharge and frames else None)


def endurance(seal, checked, indexed, root):
    cells={c["id"]:c for c in seal["inventory"] if c["kind"]=="ENDURANCE"}
    observations, missing, valid=[],Counter(),defaultdict(list)
    dimensions=("joulesPerMinute","milliJoulesPerFrame","batteryRiseC","meanFps","slowestIntervalFps","peakThermal")
    for pair in checked["pairs"]:
        cell=pair["cell"]
        if cell not in cells:
            continue
        arms=[indexed.get((cell,pair["pair"],name)) for name in ("CONTROL","CANDIDATE")]
        if not any(arms):
            missing[pair["status"]]+=1
            continue
        item=dict(pair)
        observations.append(item)
        windows=[]
        for arm in arms:
            if not arm:
                continue
            try:
                paths=[root/name for name in arm["artifacts"] if name.endswith("-a31-metrics.json")]
                if len(paths)!=1:
                    raise ValueError("Missing capture")
                record=json.loads(paths[0].read_text())
                if any(record[k]!=arm[k] for k in ("cell","pair","arm","scopeSha256","apkSha256","appSourceSha",
                        "startMonotonicNs","endMonotonicNs","physicalDeviceTag","bootEpochTag")):
                    raise ValueError("Unmatched capture")
                measured=endurance_window(record,(arm["endMonotonicNs"]-arm["startMonotonicNs"])/1e6,
                                          meter_window(record,arm,root))
                item[arm["arm"]]=measured
                windows.append((record,measured))
            except (ValueError,KeyError,TypeError,OSError):
                item[arm["arm"]]=dict(reason="MISSING_OR_INVALID_ENDURANCE_METRICS")
        unrestricted=len(windows)==2 and all(not m["adjusts"] for _,m in windows)
        if not unrestricted and any(m["firstSevereSampleMs"] is not None for _,m in windows):
            item["comparison"]="THERMAL_STRESS_ONLY"
        elif pair["status"]!="RAW_CAPTURE_PAIR_READY_FOR_INDEPENDENT_REVIEW" or len(windows)!=2:
            item["comparison"]="PARTIAL_OR_FAILED"
        elif len({m["adjusts"] for _,m in windows}) != 1:
            item["comparison"]="THERMAL_POLICY_MISMATCH"
        elif not all((unrestricted or m["thermalCoverage"]) and m["frames"] and r.get("actualOwnerVerified") is True
                     for r,m in windows):
            item["comparison"]="THERMAL_CADENCE_OR_OWNER_UNVERIFIED"
        elif (paired_sampling(windows[0][0], windows[1][0]) is None
              or any(windows[0][1][k]!=windows[1][1][k] for k in (("meterCalibration","meterClock") if unrestricted else ("initialThermal","initialBatteryC","meterCalibration","meterClock")))):
            item["comparison"]="UNMATCHED_START_OR_SAMPLING"
        else:
            a,b=[m for _,m in windows]
            delta={k:None if a[k] is None or b[k] is None else b[k]-a[k] for k in dimensions}
            delta["order"]="AB" if arms[0]["captureOrdinal"]<arms[1]["captureOrdinal"] else "BA"
            item.update(comparison="PAIRED_OBSERVATIONS_ONLY",candidateMinusControl=delta)
            valid[cell].append(delta)
    return dict(attempts=observations, absentPairs=missing,
                statistics={cell:{k:estimate(rows,k) for k in dimensions} for cell,rows in valid.items()})


def analyze(seal, receipts, root, processor=None):
    checked = review(seal, receipts, root)
    indexed = {(r["cell"], r["pair"], r["arm"]): r for r in receipts}
    cells = {cell["id"]: cell for cell in seal["inventory"] if cell["kind"] == "STEADY"}
    rejected = Counter()
    valid = defaultdict(list)
    for pair in checked["pairs"]:
        cell, index = pair["cell"], pair["pair"]
        if cell not in cells:
            continue
        if pair["status"] != "RAW_CAPTURE_PAIR_READY_FOR_INDEPENDENT_REVIEW":
            rejected[pair["status"]] += 1
            continue
        arms = [indexed[cell, index, name] for name in ("CONTROL", "CANDIDATE")]
        metrics = []
        calibration = []
        timelines = []
        meters = []
        failure = "MISSING_OR_MISMATCHED_METRIC_ARTIFACT"
        for arm in arms:
            paths = [root / path for path in arm["artifacts"] if path.endswith("-a31-metrics.json")]
            if len(paths) != 1:
                break
            record = json.loads(paths[0].read_text())
            if any(record.get(key) != arm[key] for key in ("cell", "pair", "arm", "scopeSha256", "apkSha256", "appSourceSha",
                    "startMonotonicNs", "endMonotonicNs", "physicalDeviceTag", "bootEpochTag")):
                break
            duration = (arm["endMonotonicNs"] - arm["startMonotonicNs"]) / 1e6
            series = record.get("samples") or []
            if not series or series[-1].get("elapsedMs") != duration:
                break
            try:
                measured = calibrate(record, arm, cells[cell], root)
            except (OSError, ValueError, KeyError, TypeError, IndexError):
                failure = "OBSERVER_CALIBRATION_INVALID"
                break
            if measured:
                # Keep any larger independently measured A/A noise floor.
                declared = record.get("observerNoisePoints")
                record["observerNoisePoints"] = max(measured["maxPoints"], declared if number(declared) else 0)
            calibration.append(measured)
            try:
                meters.append(meter_window(record,arm,root))
            except (OSError,ValueError,KeyError,TypeError,IndexError,OverflowError):
                failure="INVALID_EXTERNAL_POWER"
                break
            if processor is not None:
                try:
                    timelines.append(scheduling.capture(root,arm,record,processor))
                except (ValueError,KeyError,TypeError,OSError,subprocess.SubprocessError):
                    failure = "INCOMPLETE_SCHEDULER_TRACE"
                    break
            metrics.append(record)
        if len(metrics) != 2:
            rejected[failure] += 1
            continue
        pair_result = paired_metrics(*metrics,meters=meters)
        if "reason" in pair_result:
            rejected[pair_result["reason"]] += 1
            continue
        if timelines:
            pair_result.update(scheduling=timelines,cpuLimitComparison=scheduling.comparable_limits(timelines),
                allAppCpuPoints=timelines[1]["appCpuPct"]-timelines[0]["appCpuPct"],
                allAppCpuRelativePct=100*(timelines[1]["appCpuPct"]/timelines[0]["appCpuPct"]-1))
        workload = metrics[0].get("overlayBaseSha256")
        if (not isinstance(workload, str) or len(workload) != 64 or
                any(c not in "0123456789abcdef" for c in workload) or workload != metrics[1].get("overlayBaseSha256")):
            workload = None
        pair_result.update(observerCalibration=calibration, workload=workload, boot=arms[0]["bootEpochTag"], pair=index, order="AB" if arms[0]["captureOrdinal"] < arms[1]["captureOrdinal"] else "BA")
        valid[cell].append(pair_result)
    rows = {}
    for cell, trials in valid.items():
        stats = {key: estimate(trials, key) for key in
                 ("cpuPoints", "cpuRelativePct", "peakPssRelativePct", "powerDeltaMw",
                  "powerDeltaUpperMw", "batteryRiseDeltaC")}
        noise = max(max(r["control"]["noise"], r["candidate"]["noise"]) for r in trials)
        required = ("cpuPoints", "cpuRelativePct", "peakPssRelativePct", "powerDeltaUpperMw")
        cpu_clear = all("bootstrap95" in stats[k] for k in required) and (
            stats["cpuPoints"]["bootstrap95"][1] < -noise and
            stats["cpuRelativePct"]["bootstrap95"][1] <= -10 and
            stats["peakPssRelativePct"]["bootstrap95"][1] <= 5 and
            stats["powerDeltaUpperMw"]["bootstrap95"][1] <= 0)
        all_app_clear=False
        if processor is not None:
            stats["allAppCpuPoints"]=estimate(trials,"allAppCpuPoints")
            stats["allAppCpuRelativePct"]=estimate(trials,"allAppCpuRelativePct")
            all_app_clear=("bootstrap95" in stats["allAppCpuPoints"] and
                           "bootstrap95" in stats["allAppCpuRelativePct"] and
                           stats["allAppCpuPoints"]["bootstrap95"][1] < -noise and
                           stats["allAppCpuRelativePct"]["bootstrap95"][1] <= -10)
        calibrated = all(all(r["observerCalibration"]) for r in trials)
        stable_limits=all(r.get("cpuLimitComparison")=="MATCHED_STABLE_CEILINGS" for r in trials)
        rows[cell] = {"pairs": trials, "statistics": stats,"matchedStableCpuLimits":stable_limits, "observerNoisePoints": noise,
                      "observerCalibrationVerified": calibrated,
                      "allAppCalibratedResourceThresholds": calibrated and cpu_clear and all_app_clear and stable_limits,
                      "calibratedResourceThresholds": calibrated and cpu_clear,
                      "cpuResourceThresholds": cpu_clear}
        if cells[cell]["overlays"] == "BOTH":
            cpu, pss = {1: (110,400), 4: (130,475), 8: (130,575)}[cells[cell]["feeds"]]
            rows[cell]["absoluteTargets"] = dict(cpuPct=cpu, pssMiB=pss,
                medianCpuWithin=median(t["candidate"]["cpuPct"] for t in trials) <= cpu,
                medianAllAppCpuWithin=median(t["scheduling"][1]["appCpuPct"] for t in trials) <= cpu
                    if all(t.get("scheduling") for t in trials) else None,
                allPeaksWithin=all(t["candidate"]["peakPssMiB"] <= pss for t in trials))
    return {"endurance":endurance(seal,checked,indexed,root), "steadyCells": rows, "overlayIncrement": overlay_contrasts(valid, cells), "excludedPairs": dict(rejected), "physicalAcceptance": "PENDING",
            "promotion": "NONE", "scope": "STEADY_PAIRED_RESOURCES_ONLY"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("campaign", "receipts", "root"):
        parser.add_argument(name, type=Path)
    parser.add_argument("--trace-processor", type=Path,
                        help="Require sealed BOOTTIME scheduling traces for both arms")
    args = parser.parse_args()
    print(json.dumps(analyze(json.loads(args.campaign.read_text()), json.loads(args.receipts.read_text()),
                             args.root,args.trace_processor), indent=2, allow_nan=False))
