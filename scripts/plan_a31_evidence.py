#!/usr/bin/env python3
"""Read private campaign exports without extracting logs or publishing identifiers."""
import argparse
from collections import Counter
import hashlib
import json
from itertools import product
import math
import re
import statistics
from plan_a31_taps import retained_motion, motion_time, queue_times, picker_publication, picker_delivery, input_stages
import zipfile
from pathlib import Path

METADATA_PAIR = "A3_METADATA_PAYLOAD_4"
PAIRS = {
    "A2_1_SOURCE_TIMELINE_4", "DESCRIPTOR_ONLY_4", "DESCRIPTOR_ONLY_8",
    "ATLAS_4", "INSTANCING_4", "ROW_OFFSCREEN_4", "SELECTION_SHADOW_1",
    "MAP_POSE_1", "SCHEDULER_SHADOW_8", "SELECTION_CANDIDATE_4",
    METADATA_PAIR, "NATIVE_LANE_4", "A3_FUSED_MAP_POSE_4",
    "A3_RUST_RETAINED_HUD_4", "A3_RUST_RETAINED_TOWER_4",
}
HUD = {"AA_FIRST", "AA_SECOND", "HUD_OFF", "MAP_ONLY", "TOWER_ONLY", "HUD_BOTH"}
MATCH = {"MATCHED_SCREENING_ONLY", "MATCHED_TRANSITION_SCREEN_ONLY"}


def read(path):
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as archive:
            if archive.namelist().count("summary.json") != 1:
                raise ValueError("Expected exactly one summary.json")
            if archive.getinfo("summary.json").file_size > 64 * 1024 * 1024:
                raise ValueError("Unexpected report size")
            return json.loads(archive.read("summary.json"))
    return json.loads(Path(path).read_bytes())


def number(x):
    return type(x) in (int, float) and math.isfinite(x) and x >= 0


def intervals(values):
    if not values:
        return {"n": 0}
    ordered = sorted(values)
    return {"n": len(values), "median": statistics.median(values),
            "p95": ordered[math.ceil(.95 * len(values)) - 1],
            "exploratory": len(values) < 20, "max": ordered[-1]}


def process_inventory(samples):
    """Visible processes at sample times. No inference about workers between samples."""
    if len(samples) < 2:
        return {"status": "INSUFFICIENT_SAMPLES"}
    start = previous = None
    first_time = previous_time = rate = None
    peak = 0
    costs = []
    for s in samples:
        details = s.get("deviceEvidence") or {}
        if number(details.get("inventoryCollectionMs")):
            costs.append(details["inventoryCollectionMs"])
        data = details.get("processInventory") or {}
        rows = data.get("processes") or []
        hz = data.get("ticksPerSecond")
        now = s.get("elapsedMs")
        if not rows or type(hz) is not int or hz <= 0 or not number(now):
            return {"status": "UNAVAILABLE"}
        if rate is not None and (rate != hz or now <= previous_time):
            return {"status": "CLOCK_MISMATCH"}
        if (sum(r.get("self") is True for r in rows) != 1 or
                any(type(r.get("self")) is not bool or type(r.get("cpuTicks")) is not int or r["cpuTicks"] < 0
                    or any(type(r.get(k)) is not int or r[k] <= 0 for k in ("pid","startTicks")) for r in rows)
                or len({r["pid"] for r in rows}) != len(rows)):
            return {"status": "INCOMPLETE_PROCESS_COUNTERS"}
        current = {(r["pid"], r["startTicks"], r["self"]): r["cpuTicks"] for r in rows}
        if start is None:
            first_time, start, rate = now, current, hz
        elif current.keys() != previous.keys():
            return {"status": "PROCESS_SET_CHANGED"}
        elif any(t < previous[k] for k,t in current.items()):
            return {"status": "COUNTER_RESET"}
        previous_time, previous = now, current
        if peak is not None and all(number(r.get("pssKiB")) and r["pssKiB"] for r in rows):
            peak = max(peak, sum(r["pssKiB"] for r in rows)/1024)
        else:
            peak = None
    ticks = sum(previous[k] - start[k] for k in start)
    wall = previous_time - first_time
    return {"status": "SAMPLED_VISIBLE_UID_ONLY", "sampledProcesses": len(start),
            "cpuTicks": ticks, "ticksPerSecond": rate, "elapsedMs": wall,
            "cpuPct": 100_000*ticks/(wall*rate), "sampledPeakPssMiB": peak,
            "collectionMs": intervals(costs)}


def battery_state(row):
    """Read the app sample shape and the flat receipt shape consistently."""
    device = row.get("deviceEvidence")
    readings = [value for value in (row.get("batteryPlugged"),
                device.get("batteryPlugged") if isinstance(device,dict) else None) if value is not None]
    if not readings or any(type(value) is not int or value != readings[0] for value in readings):
        return None
    return readings[0]


def battery_temperature(row):
    readings = [row[k] for k in ("batteryTemperatureTenthsC","batteryTemperatureDeciC")
                if row.get(k) is not None]
    if not readings or any(not number(value) or value != readings[0] for value in readings):
        return None
    return readings[0]


def sample_fault(samples):
    """Reject contradictions in an observed window, independent of the producer verdict.
    Legacy exports may omit whole columns. A changing population of peer processes
    invalidates the aggregate only. A different self invalidates the window itself.
    """
    if not samples:
        return None
    for field, reason in (("clockDomain","CLOCK_DOMAIN_CHANGED"), ("bootEpochTag","BOOT_CHANGED"),
                          ("actualOwner","OWNER_CHANGED"), ("workloadSha256","WORKLOAD_CHANGED"),
                          ("thermalPlaybackAdaptation","THERMAL_POLICY_MISMATCH"),
                          ("thermalPolicyGenerationNs","THERMAL_POLICY_MISMATCH")):
        if any(field in s for s in samples):
            first = samples[0].get(field)
            if (first is None or any(not identical(first, s.get(field)) for s in samples)
                    or field == "thermalPlaybackAdaptation" and type(first) is not bool
                    or field == "thermalPolicyGenerationNs" and (type(first) is not int or first < 0)):
                return reason
    previous = {}
    identity = None
    for sample in samples:
        if "pssKiB" in sample and (not number(sample["pssKiB"]) or not sample["pssKiB"]):
            return "INVALID_METRIC"
        for key in ("processCpuMs", "elapsedMs", "renderedFrames"):
            if key not in sample:
                continue
            value = sample[key]
            if not number(value) or key in previous and (
                    value < previous[key] or key == "elapsedMs" and value == previous[key]):
                return "COUNTER_RESET"
            previous[key] = value
        device = sample.get("deviceEvidence") or {}
        inventory = device.get("processInventory") or {}
        if not inventory:
            continue
        rows = inventory.get("processes") or []
        current = [r for r in rows if r.get("self") is True]
        if len(current) != 1:
            return "PROCESS_IDENTITY_UNKNOWN"
        own = current[0]
        key = (own.get("pid"), own.get("startTicks"), inventory.get("ticksPerSecond"))
        if any(type(v) is not int or v <= 0 for v in key):
            return "PROCESS_IDENTITY_UNKNOWN"
        if identity is not None and identity != key:
            return "PROCESS_OR_CLOCK_CHANGED"
        identity = key
        ticks = own.get("cpuTicks")
        if type(ticks) is not int or ticks < previous.get("ticks", 0):
            return "COUNTER_RESET"
        previous["ticks"] = ticks
        if own.get("pssKiB") is not None and sample.get("pssKiB") is not None and not identical(
                own["pssKiB"], sample["pssKiB"]):
            return "CONFLICTING_PSS"
    return None


def memory_samples(samples):
    """Component peaks can occur on different ticks. Never add to total or to each other."""
    peaks = {}
    for field in ("javaHeapPssKiB", "nativeHeapPssKiB", "graphicsPssKiB"):
        values = [(r.get("deviceEvidence") or {}).get(field) for r in samples]
        valid = bool(values) and all(
            type(v) is int and number(r.get("pssKiB")) and 0 <= v <= r["pssKiB"]
            for v, r in zip(values, samples))
        peaks[field.removesuffix("KiB")+"MiB"] = max(values)/1024 if valid else None
    return peaks


def retirement_memory(report):
    data = report.get("singleFeedRetirement") or {}
    rows = [data.get(k) for k in ("afterRestore","afterTenSecondObservation")]
    if not all(isinstance(r,dict) and number(r.get("elapsedMs")) and number(r.get("pssKiB"))
               and r["pssKiB"] for r in rows):
        return dict(status="MISSING")
    delay = rows[1]["elapsedMs"] - rows[0]["elapsedMs"]
    fault = sample_fault(rows)
    if fault or delay < 10_000:
        return dict(status=fault or "SHORT_OBSERVATION")
    if process_inventory(rows)["status"] != "SAMPLED_VISIBLE_UID_ONLY":
        return dict(status="UNVERIFIED_PROCESS_LIFETIME")
    before, after = (r["pssKiB"]/1024 for r in rows)
    return dict(status="PROCESS_SAMPLES_ONLY", elapsedMs=delay, beforeMiB=before, afterMiB=after,
                deltaMiB=after-before, beforeComponents=memory_samples(rows[:1]),
                afterComponents=memory_samples(rows[1:]))


def arm(row):
    samples = row.get("systemSamples") or []
    cpu, wall = row.get("cpuMs"), row.get("cpuObservationMs")
    pss = [s.get("pssKiB") for s in samples]
    states = [s.get("thermalStatus") for s in samples]
    energy = [s.get("energyNwh") for s in samples]
    power = len(samples) >= 2 and all(number(v) for v in energy) and all(
        battery_state(s) == 0 for s in samples
    ) and all(before >= after for before, after in zip(energy, energy[1:])) and energy[0] > energy[-1]
    times = [s.get("elapsedMs") for s in samples]
    valid_time = len(times) >= 2 and all(number(t) for t in times) and all(a < b for a,b in zip(times,times[1:]))
    duration = times[-1] - times[0] if valid_time else None
    thermals = [battery_temperature(s) for s in samples]
    rise = (thermals[-1] - thermals[0])/10 if len(thermals) >= 2 and all(number(t) for t in thermals) else None
    activation = row.get("nativeActivation") or {}
    events = {k: v for k, v in (activation.get("counts") or {}).items() if number(v) and v}
    metrics = activation.get("boundaryMetrics") or {}
    return {
        "componentPeaks": memory_samples(samples),
        "sampleFault": sample_fault(samples), "result": row.get("result"), "cpuMs": cpu, "wallMs": wall,
        "cpuPct": round(100 * cpu / wall, 3) if number(cpu) and number(wall) and wall else None,
        "peakPssMiB": max(pss) / 1024 if pss and all(number(v) and v for v in pss) else None,
        "thermal": states, "adjusts": not samples or any(s.get("thermalPlaybackAdaptation") is not False for s in samples),
        "deviceDischargeMWh": (energy[0] - energy[-1]) / 1e6 if power else None,
        "processInventory": process_inventory(samples),
        "inventoryMs": duration, "batteryRiseC": rise,
        # 1 nWh = 3.6 microjoules. The sample interval is in milliseconds.
        "inventoryDeviceJoulesPerMinute": (energy[0]-energy[-1])*3.6e-6*60_000/duration if power and duration else None,
        "inventoryStartBeforeWindowMs": row.get("inventoryStartBeforeWindowMs"),
        "inventoryEndAfterWindowMs": row.get("inventoryEndAfterWindowMs"),
        "events": events, "activation": row.get("activationEvidence"),
        "fallback": sorted(k for k in events if "FALLBACK" in k or "REJECTED" in k),
        "boundary": {k: v for k, v in metrics.items() if number(v) and v},
        "windowEvents": {k: v for k, v in ((row.get("nativeActivationWindow") or {}).get("counts") or {}).items()
                         if number(v) and v},
    }


def same_pair_workload(rows, name):
    """Rebuild the tested rendition, playback clock and active display from both arms."""
    count = int(name.rsplit("_", 1)[1])
    reference = display = None
    target = None
    for row in rows:
        if (row.get("feeds") != count or row.get("geometryVerdict") != "PASS" or
                row.get("cell") != name + ("_CANDIDATE" if row["candidate"] else "_CONTROL")):
            return False
        start, actual = row.get("targetMeasurementStartMs"), row.get("windowStartMediaMs")
        duration, advanced = row.get("durationMs"), row.get("advancedMs")
        if (not all(number(t) for t in (start, actual, duration, advanced)) or
                duration < 11750 or abs(advanced-duration) > max(500, duration/20) or
                abs(start-actual) > 500 or (target is not None and target != start)):
            return False
        target = start
        if not isinstance(row.get("samples"), list):
            return False
        frames = [row.get("start"), row.get("end")] + [f for f in row["samples"] if "sourceRenditions" in f]
        for frame in frames:
            if not isinstance(frame, dict):
                return False
            sizes = frame.get("sourceRenditions")
            if (not isinstance(sizes, dict) or len(sizes) != count or any(x is None for x in sizes.values())
                    or not frame.get("presentationPath") or frame["presentationPath"] == "UNATTACHED"
                    or not number(frame.get("outputDisplayId"))):
                return False
            route = [frame.get(k) for k in ("route", "presentationPath", "outputDisplayId", "map", "tower", "sourceRenditions")]
            if reference is not None and not identical(reference, route):
                return False
            reference = route
        if len(row.get("systemSamples") or []) < 2:
            return False
        for sample in row["systemSamples"]:
            device = sample.get("deviceEvidence") or {}
            observed = [device.get(k) for k in ("displayId", "displayModeId", "displayRefreshHz")]
            if (device.get("displayEvidenceScope") != "ATTACHED_VIDEO_OUTPUT" or
                    not all(number(x) for x in observed) or observed[2] <= 0 or observed[0] != reference[2] or
                    (display is not None and observed != display)):
                return False
            display = observed
    return True


def protection_matches(report, rows):
    """Check sampled decoder format against the campaign, including inherited arms."""
    scope = report.get("resumeScope", {})
    if not isinstance(scope, dict):
        return False
    if "videoProtection" not in scope:
        # Old exports did not measure protection. Never infer a matched DRM
        # campaign from a modern window with a missing scope field.
        for row in rows:
            samples = row.get("samples", [])
            if not isinstance(samples, list) or any(
                    isinstance(point, dict) and "videoProtection" in point
                    for point in [row.get("start"), row.get("end")] + samples):
                return False
        return True
    expected = scope["videoProtection"]
    if expected not in ("CLEAR", "DRM"):
        return False
    for row in rows:
        samples = row.get("samples")
        if not isinstance(samples, list) or not samples:
            return False
        if any(not isinstance(point, dict) or point.get("videoProtection") != expected
               for point in [row.get("start"), row.get("end")] + samples):
            return False
    return True


def metadata_reuse(report, control, candidate):
    """Check the cold and warm action receipts in the installed campaign export."""
    parse_mode = any((row.get("metadataAdmissionDeltas") or {}).get("PARSE_BODY_REUSED", 0)
                     for row in (control, candidate))
    steps = ("A2_SELECT_", "A3_METADATA_WARM_RELEASE_", "A3_METADATA_WARM_REUSE_", "A3_METADATA_WARM_SEEK_")
    actions = report.get("actions")
    store, read, hit = "NATIVE_METADATA_PAYLOAD_STORED", "NATIVE_METADATA_PAYLOAD_READ", "INDEX_CANDIDATE_HIT"

    def changes(action, counters):
        endpoints = []
        for key in ("before", "after"):
            snapshot = action.get(key)
            totals = snapshot.get("finiteReplayCacheLifetimeTotals") if isinstance(snapshot, dict) else None
            if not isinstance(totals, dict):
                return None
            endpoints.append([totals.get(counter) for counter in counters])
        if any(type(n) is not int or n < 0 for endpoint in endpoints for n in endpoint):
            return None
        deltas = {counter: end - start for counter, start, end in zip(counters, *endpoints)}
        return deltas if all(n >= 0 for n in deltas.values()) else None

    result = {"verified": False, "reason": "WARM_RESELECTION_UNVERIFIED"}
    if not isinstance(actions, list) or not identical(control.get("replayAnchorMs"), candidate.get("replayAnchorMs")):
        return result
    for row in (control, candidate):
        start, end = row.get("actionIndexStartInclusive"), row.get("actionIndexEndExclusive")
        anchor = row.get("replayAnchorMs")
        if (row.get("warmReplayCycle") != "EXACT_SOURCE_RESELECTION" or not number(anchor) or
                type(start) is not int or type(end) is not int or not 0 <= start < end <= len(actions) or
                not identical(actions[start:end], row.get("actions"))):
            return result
        expected = [prefix + row["cell"] for prefix in steps]
        cycle = [a for a in actions[start:end] if isinstance(a, dict) and a.get("action") in expected]
        if ([a["action"] for a in cycle] != expected or any(a.get("result") != "READY" for a in cycle) or
                not identical(cycle[-1].get("seekTargetMs"), anchor)):
            return result

        feeds = set(row["start"]["sourceRenditions"])
        for action, count in zip(cycle, (4, 1, 4, 4)):
            after = action.get("after")
            sources = after.get("sourceRenditions") if isinstance(after, dict) else None
            if (not isinstance(sources, dict) or len(sources) != count or
                    not set(sources) <= feeds or any(rendition is None for rendition in sources.values())):
                return result

        cold = changes(cycle[0], (store,))
        warm = changes(cycle[2], (read, hit))
        if cold is None or warm is None:
            return dict(result, reason="METADATA_COUNTERS_UNVERIFIED")
        if parse_mode:
            parsed = changes(cycle[0], ("PARSE_BODY_STORED",))
            reused = changes(cycle[2], ("PARSE_BODY_REUSED", "PARSE_BODY_NATIVE_REUSED"))
            if (not parsed or not reused or parsed["PARSE_BODY_STORED"] <= 0 or
                    reused["PARSE_BODY_REUSED"] <= 0 or
                    (reused["PARSE_BODY_NATIVE_REUSED"] > 0) != row["candidate"]):
                return dict(result, reason="REFETCHED_PARSE_REUSE_UNVERIFIED")
            result["mode"] = "REFETCHED_IDENTICAL_BODY"
        result["candidate" if row["candidate"] else "control"] = {**cold, **warm}

    events = (hit, "INDEX_CANDIDATE_MISS", "METADATA_NATIVE_PAYLOAD_READ", "METADATA_NATIVE_MUTATION_APPLIED")
    control_evidence = control.get("nativeActivation") or {}
    counts = control_evidence.get("counts") if isinstance(control_evidence, dict) else None
    if (control.get("activationEvidence") != "CONTROL_REQUEST_ONLY" or any(result["control"].values()) or
            not isinstance(counts, dict) or any(type(counts.get(k)) is not int or counts[k] != 0 for k in events)):
        return dict(result, reason="METADATA_CONTROL_CONTAMINATION")
    evidence = candidate.get("nativeActivation") or {}
    counts = evidence.get("counts") if isinstance(evidence, dict) else None
    if (candidate.get("activationEvidence") != "ACTUAL_PROCESS_EVENT_OBSERVED" or not isinstance(counts, dict) or
            any(type(counts.get(k)) is not int or counts[k] <= 0 for k in events if k != "INDEX_CANDIDATE_MISS") or
            not all(result["candidate"].values())):
        return dict(result, reason="PROVIDER_NATIVE_WARM_REUSE_UNVERIFIED")
    return dict(result, verified=True, reason=None)


def pair_report(report, name):
    rows = [r for r in report.get("cells", []) if r.get("pair") == name]
    comparisons = [c for c in report.get("comparisons", []) if c.get("pair") == name]
    result = {"pair": name, "arms": [arm(row) for row in rows], "screen": "UNVERIFIED"}
    if len(rows) != 2 or sorted(str(r.get("candidate")) for r in rows) != ["False", "True"] or any(
            type(r.get("candidate")) is not bool for r in rows):
        result["reason"] = "MISSING_OR_DUPLICATE_ARMS"
        return result
    result["order"] = "BA" if rows[0]["candidate"] else "AB"
    a, b = sorted(zip(rows, result["arms"]), key=lambda item: item[0]["candidate"])
    control, candidate = a[1], b[1]
    metadata = name == METADATA_PAIR and report.get("resumeSchema") == 31
    if not protection_matches(report, rows):
        result["reason"] = "VIDEO_PROTECTION_UNVERIFIED"
    elif len(comparisons) != 1 or comparisons[0].get("status") not in MATCH:
        result["reason"] = comparisons[0].get("qualificationReason") if len(comparisons) == 1 else "MISSING_COMPARISON"
    elif report.get("networkRouteStable") is not True or report.get("artifactIdentityVerified") is not True:
        result["reason"] = "IDENTITY_OR_NETWORK"
    elif any(v["result"] != "OBSERVED" or not v["cpuPct"] or v["wallMs"] < 12000
             for v in (control, candidate)):
        result["reason"] = "WINDOW_INCOMPLETE"
    elif report.get("resumeSchema") == 31 and not same_pair_workload(rows, name):
        result["reason"] = "RAW_WORKLOAD_OR_DISPLAY_MISMATCH"
    elif any(v["fallback"] for v in (control, candidate)):
        result["reason"] = "FALLBACK_OBSERVED"
    elif metadata and not (reuse := metadata_reuse(report, a[0], b[0]))["verified"]:
        result.update(reason=reuse["reason"], metadataReuse=reuse)
    elif control["sampleFault"] or candidate["sampleFault"]:
        result["reason"] = control["sampleFault"] or candidate["sampleFault"]
    elif control["adjusts"] != candidate["adjusts"]:
        result["reason"] = "THERMAL_POLICY_MISMATCH"
    elif control["adjusts"] and (any(len(v["thermal"]) < 2 for v in (control, candidate)) or
          any(type(t) is not int for t in control["thermal"] + candidate["thermal"]) or
          len(set(control["thermal"] + candidate["thermal"])) != 1 or
          control["thermal"][0] not in (0, 1, 2)):
        result["reason"] = "THERMAL_STRESS_DRIFT_OR_UNKNOWN"
    elif comparisons[0]["status"] == "MATCHED_TRANSITION_SCREEN_ONLY":
        # The timeline test measures a change, never steady-state CPU.
        deltas = [comparisons[0].get(k) for k in ("selectionTransitionElapsedDeltaMs",
                                                 "selectionTransitionCpuDeltaMs")]
        if name == "A2_1_SOURCE_TIMELINE_4" and all(type(v) is int for v in deltas):
            result.update(screen="TRANSITION_ONLY", transitionElapsedDeltaMs=deltas[0],
                          transitionCpuDeltaMs=deltas[1])
        else:
            result["reason"] = "INVALID_TRANSITION"
    elif name == "A2_1_SOURCE_TIMELINE_4":
        result["reason"] = "TIMELINE_REQUIRES_TRANSITION"
    else:
        result["screen"] = "PAIRED_SCREEN_ONLY"
        if metadata:
            result["metadataReuse"] = reuse
        for key, label in (("cpuPct", "cpuDeltaPoints"), ("peakPssMiB", "peakPssDeltaMiB"),
                           ("deviceDischargeMWh", "deviceDischargeDeltaMWh")):
            if all(v[key] is not None for v in (control, candidate)):
                result[label] = round(candidate[key] - control[key], 4)
    return result


def latency_groups(report):
    """Keep unknown cache state and failed requests in the appropriate denominator."""
    groups = {}
    seen = set()
    for row in report.get("actions", []):
        name = row.get("action") or ""
        change = re.fullmatch(r"A22_CONTINUITY_[0-5]_TO_([1-8])", name)
        replacement = name.startswith(("A22_REPLACE_", "A22_RESTORE_AFTER_REPLACE_"))
        if not change and not replacement:
            continue
        before, after = row.get("before") or {}, row.get("after") or {}
        old = before.get("feedCount")
        new = int(change[1]) if change else 4
        trace = after.get("latestFeedSelection") or {}
        serial = trace.get("id")
        if (serial is None or serial in seen or
                serial == (before.get("latestFeedSelection") or {}).get("id")):
            trace = {}
        seen.add(serial)
        attempts = trace.get("cameraPreparation") or []
        startup_probes = trace.get("cameraStartupPreparation") or []
        last = attempts[-1] if attempts else {}
        cache = "UNKNOWN"
        if last.get("outcome") == "READY":
            if last.get("retainedCacheHit") is True:
                cache = ("HIT_AFTER_RETRY" if len(attempts) > 1 else
                         "HIT_AFTER_PROBE" if startup_probes else "EXACT_CACHE_HIT")
            elif last.get("retainedCacheHit") is False:
                cache = "LOAD_REQUIRED"
        kind = "REPLACE" if replacement else "CHANGE"
        key = f"{kind}_{old}_TO_{new}_{cache}"
        entry = groups.setdefault(key,dict(attempts=0,ready=0,feedback=[],appearance=[],gaps=[],
            pickerDeliveryStates=Counter(),pickerCompletedReads=0,pickerReadBytes=0,pickerReusedInputBytes=0,
            pickerFragmentConsumers=0,pickerNativeInputBytes=0,pickerReferenceInputBytes=0,pickerStates=Counter(),
            over100ms=0,missingMotion=0,rearms=0,missedBoundaries=0,
            retainedStates=Counter(),retainedLongestMs=[],retainedOver100ms=0,
            startupMissedBoundaries=0,startupProbeMs=[],handoffPreparationMs=[],
            queueArmToClaimMs=[],queueClaimToOpenMs=[],queueOpenToSubmissionMs=[],invalidQueueReceipts=0,
            appearanceTargetMs=500 if cache == "EXACT_CACHE_HIT" else
                1500 if replacement else {(1,4):2000,(1,8):2500,(4,8):2500}.get((old,new))))
        entry["attempts"] += 1
        entry["ready"] += row.get("result") == "READY"
        entry["rearms"] += sum(a.get("unclaimedRearm") is True for a in attempts)
        entry["missedBoundaries"] += sum(a.get("outcome") == "BOUNDARY_MOVED" for a in attempts)
        entry["startupMissedBoundaries"] += sum(a.get("outcome") == "BOUNDARY_MOVED" for a in startup_probes)
        for name, phases in (("startupProbeMs", startup_probes), ("handoffPreparationMs", attempts)):
            if phases and all(number(a.get("elapsedUs")) for a in phases):
                entry[name].append(sum(a["elapsedUs"] for a in phases) / 1000.0)
        delivery = picker_delivery(trace)
        entry["pickerDeliveryStates"][delivery["state"]] += 1
        if delivery["state"] == "COMPLETE_LOCAL_MEDIA3_READ":
            entry["pickerCompletedReads"] += 1
            entry["pickerReadBytes"] += delivery["composedReadBytes"]
            entry["pickerReusedInputBytes"] += delivery["warmedInputBytes"]
        publication = picker_publication(trace)
        entry["pickerStates"][publication["state"]] += 1
        if "inputBytes" in publication:
            entry["pickerFragmentConsumers"] += 1
            field = "pickerNativeInputBytes" if publication["state"]=="VERIFIED_NATIVE_GROUP" else "pickerReferenceInputBytes"
            entry[field] += publication["inputBytes"]
        callback, gap = trace.get("nextUiFrameCallbackMs"), trace.get("longestObservedEglGapWithinInteractionMs")
        if number(callback):
            entry["feedback"].append(callback)
        if number(gap):
            entry["gaps"].append(gap)
            entry["over100ms"] += gap > 100
        requested = trace.get("requestedSources") or []
        if trace.get("cameraQueue"):
            start, elapsed = last.get("beginFromIntentUs"),last.get("elapsedUs")
            receipt = {}
            stages = trace.get("actionStages") or {}
            codec = [s for s in stages.get("spans",[]) if s.get("stage")=="CODEC" and s.get("result")=="COMPLETE"]
            if (number(start) and number(elapsed) and last.get("outcome")=="READY" and
                    type(serial) is int and stages.get("action")==serial and
                    type(trace.get("tapMonotonicNs")) is int and
                    stages.get("startMonotonicNs")==trace["tapMonotonicNs"] and
                    len(codec)==1 and number(codec[0].get("beginNs")) and number(codec[0].get("endNs")) and
                    codec[0]["beginNs"]<=codec[0]["endNs"]):
                receipt.update(boundaryGroup=last.get("group"),readyMs=(start+elapsed)/1000,
                               codecMs=codec[0]["endNs"]/1e6)
                queue_times(trace,receipt)
            if "queueMs" in receipt:
                for field,value in receipt["queueMs"].items():
                    entry["queue"+field[0].upper()+field[1:]+"Ms"].append(value)
            else:
                entry["invalidQueueReceipts"] += 1
        retained = retained_motion(trace,requested)
        entry["retainedStates"][retained["state"]] += 1
        if retained["state"] == "OBSERVED":
            entry["retainedLongestMs"].append(retained["longestMs"])
        if retained.get("over100ms",0):
            entry["retainedOver100ms"] += 1
        moving = motion_time(trace,requested) if (isinstance(requested,list) and len(requested)==new and
                 all(isinstance(k,str) and k for k in requested)) else None
        if row.get("result") == "READY" and after.get("feedCount") == new and number(moving):
            entry["appearance"].append(moving)
        else:
            entry["missingMotion"] += 1
    for entry in groups.values():
        for metric in ("feedback","appearance","gaps","retainedLongestMs","startupProbeMs","handoffPreparationMs",
                       "queueArmToClaimMs","queueClaimToOpenMs","queueOpenToSubmissionMs"):
            entry[metric] = intervals(entry[metric])
            entry[metric]["missing"] = entry["attempts"] - entry[metric]["n"]
    return {"network":(report.get("networkAtStart") or {}).get("transport"),
            "networkStable":report.get("networkRouteStable"),"speed":(report.get("resumeScope") or {}).get("speed"),
            "feedbackTargetMs":100, "units":"ms", "scope":"PER_RUN_INTERNAL_EGL_ONLY", "groups":groups}


def hud_costs(report):
    """One campaign, one overlay workload. Check eligibility before comparing costs."""
    raw = report.get("baselineWindows") or []
    rows = {x.get("name"):x for x in raw}
    results = {"scope":"WITHIN_CAMPAIGN_PROCESS_SCREEN", "qualified":False,
               "arms":{k:arm(v) for k,v in rows.items() if k in HUD}}
    def reject(reason):
        return dict(results, reason=reason)
    if len(raw) != len(HUD) or set(rows) != HUD:
        return reject("MISSING_OR_DUPLICATE_WINDOW")
    if report.get("networkRouteStable") is not True or report.get("artifactIdentityVerified") is not True:
        return reject("IDENTITY_OR_NETWORK")
    if not protection_matches(report, raw):
        return reject("VIDEO_PROTECTION_UNVERIFIED")
    reference = rows["HUD_OFF"]
    feeds = reference.get("feeds")
    if feeds not in (1,4):
        return reject("UNEXPECTED_FEED_COUNT")
    workload = ("feeds","targetMeasurementStartMs","playbackSpeed","detailedObserver")
    route = ("route","decoderMode","codedWidth","codedHeight","displayWidth","displayHeight","activeSourceHeights")
    route_ref = reference.get("start") or {}
    observed_thermal = set()
    for key,row in rows.items():
        metrics = results["arms"][key]
        if (metrics["result"] != "OBSERVED" or not metrics["cpuPct"] or metrics["wallMs"] < 12000
                or not number(row.get("renderedBuffers")) or row["renderedBuffers"] <= 0):
            return reject("WINDOW_INCOMPLETE")
        if (row.get("map") is not (key not in ("HUD_OFF","TOWER_ONLY")) or
                row.get("tower") is not (key not in ("HUD_OFF","MAP_ONLY")) or
                any(row.get(k) is None or row[k] != reference.get(k) for k in workload)):
            return reject("WORKLOAD_MISMATCH")
        if metrics["sampleFault"]:
            return reject(metrics["sampleFault"])
        if metrics["adjusts"] and (len(metrics["thermal"]) < 2 or not all(type(t) is int and 0 <= t < 3 for t in metrics["thermal"])):
            return reject("THERMAL_STRESS_OR_UNKNOWN")
        observed_thermal.update(metrics["thermal"] if metrics["adjusts"] else ["OFF"])
        for endpoint in ("start","end"):
            actual = row.get(endpoint) or {}
            if (actual.get("localActiveVideoDecoders") != 1 or
                    any(actual.get(k) is None or actual[k] != route_ref.get(k) for k in route)):
                return reject("OUTPUT_CHANGED_OR_UNKNOWN")
        metrics["cpuMsPerBuffer"] = metrics["cpuMs"]/row["renderedBuffers"]
    if len(observed_thermal) != 1:
        return reject("THERMAL_DRIFT")
    deltas = {}
    for key in ("AA_DRIFT","MAP_ONLY","TOWER_ONLY","HUD_BOTH"):
        a,b = ("AA_FIRST","AA_SECOND") if key == "AA_DRIFT" else ("HUD_OFF",key)
        app = (report.get("hudCpuEffects") or {}).get(key) or {}
        left,right = results["arms"][a], results["arms"][b]
        points = 100*(right["cpuMs"]/right["wallMs"] - left["cpuMs"]/left["wallMs"])
        claimed = app.get("cpuPercentagePointDelta")
        if (app.get("matched") is not True or type(claimed) not in (int,float)
                or not math.isclose(claimed,points,abs_tol=.001)):
            return reject("APP_EVIDENCE_MISMATCH")
        deltas[key] = dict(cpuPoints=points, cpuMsPerBuffer=right["cpuMsPerBuffer"]-left["cpuMsPerBuffer"],
            sampledPeakPssDeltaMiB=right["peakPssMiB"]-left["peakPssMiB"]
            if None not in (left["peakPssMiB"],right["peakPssMiB"]) else None)
    return dict(results,qualified=True,feeds=feeds,thermal=next(iter(observed_thermal)),deltas=deltas,
                rawAaDriftPoints=abs(deltas["AA_DRIFT"]["cpuPoints"]),
                scope="EXPLORATORY_OVERLAY_SCREEN_NOT_OBSERVER_CALIBRATION")


def geometry_complete(report):
    rows = report.get("positions") or []
    if (report.get("result") != "PASS_INTERNAL_GEOMETRY" or report.get("lockPreserved") is not True
            or report.get("snapshotRoundTrip") is not True or len(rows) != 108):
        return False
    expected = set(product((0,.5,1), (0,.5,1), (.5,1,1.5), (0,45,90,180)))
    for row in rows:
        position = tuple(row.get(k) for k in ("x","y","scale","turn"))
        if (not all(number(v) for v in position) or position not in expected
                or row.get("result") != "GEOMETRY_PASS" or row.get("inside") is not True
                or row.get("edgeReached") is not True):
            return False
        expected.remove(position)
    return not expected


def restored_canvases_complete(report):
    section=report.get("referenceCanvases") or {}
    short,long_side=section.get("shortPx"),section.get("longPx")
    rows=section.get("positions") or []
    if (section.get("scope")!="SIMULATED_CANVAS_AND_LAYOUT_RESTORE" or
            not number(short) or not number(long_side) or not 0<short<long_side or len(rows)!=108):
        return False
    expected=product(("PORTRAIT","LANDSCAPE"),(.5,1,1.5),(0,90),(0,.5,1),(0,.5,1))
    for row,pose in zip(rows,expected):
        if not isinstance(row,dict):
            return False
        values=tuple(row.get(k) for k in ("orientation","scale","turn","y","x"))
        if (values!=pose or not all(number(n) for n in values[1:]) or
                row.get("inside") is not True or row.get("restored") is not True or
                any(type(row.get(k)) not in (int,float) or not -1<=row[k]<=1
                    for k in ("errorXPx","errorYPx"))):
            return False
    return True


def adaptive_canvas_complete(report):
    counts=[2,1,2,3,4,3,4,8,1,8]
    rows=report.get("actions") or []
    if (report.get("result")!="OBSERVED_INTERNAL_ONLY" or report.get("plannedCounts")!=[1]+counts
            or len(rows)!=len(counts)):
        return False
    for i,(row,n) in enumerate(zip(rows,counts)):
        heights=row.get("activeSourceHeights") or []
        if (row.get("graphAndOutputsRetained") is not True or row.get("failure") is not None
                or row.get("feeds")!=n or row.get("decodedSources")!=n
                or row.get("exact1080And540Requested") is not (i<3)
                or any(type(row.get(k)) is not int or row[k]<=0 for k in ("codedWidth","codedHeight"))
                or len(heights)!=n or any(type(h) is not int or h<=0 for h in heights)
                or i<3 and heights!=[1080]+[540]*(n-1)):
            return False
    return True


def changes(index):
    """The complete eight-feed campaign includes an adaptive first round."""
    counts = ([2,1,2,3,4,3,4,8,1,8,4,2,4,5,1] if index == 0 else [4,2,4,8,4,1,2,4,5,1])
    for i, count in enumerate(counts):
        yield f"A22_CONTINUITY_{index}_TO_{count}", count
        if i == (10 if index == 0 else 0):
            yield f"A22_REPLACE_{index}", 4
            yield f"A22_RESTORE_AFTER_REPLACE_{index}", 4


def continuity_round_count(mode):
    return 2 if mode in ("QUALIFICATION", "QUICK") else 6


TRANSIENT_FLAGS = {"selectionShadow","selectionCandidate","schedulerShadow","metadataIndex",
                   "nativeLane","descriptorOnly","mapPose","sourceTimeline"}


def observed_retirement(report):
    snapshot=report.get("afterStop")
    frame=report.get("catalogueFrameMs")
    if not isinstance(snapshot,dict) or type(frame) is not int or frame<0:
        return False
    fence=snapshot.get("ownerFence")
    if fence is not None and (not isinstance(fence,dict) or type(fence.get("hostGeneration")) is not int
            or fence["hostGeneration"]<0 or any(type(fence.get(k)) is not int or fence[k]!=0
                for k in ("audioDecoders","audioTracks","localPlayers"))
            or any(fence.get(k) is not False for k in ("radio","cast","externalDisplay","selection"))):
        return False
    registries=snapshot.get("playbackRegistries")
    if registries is not None and (not isinstance(registries,dict) or type(registries.get("schema")) is not int
            or registries["schema"]!=1 or any(type(registries.get(k)) is not int or registries[k]!=0
                for k in ("cronet","selection","scheduler","metadataIndex","archiveLane","httpClient",
                          "httpResponses","progressiveDownload","replayIndices"))):
        return False
    return (snapshot.get("scope")=="PROCESS_MEDIA_AND_HUD_AFTER_OWNED_STOP" and
            snapshot.get("result")=="ZERO_OBSERVED" and
            report.get("terminalDisposition")=="OWNED_REPLAY_STOPPED" and
            report.get("terminalViewerSelectionCleared") is True and
            type(snapshot.get("observedAtMs")) is int and snapshot["observedAtMs"]>=frame and
            type(snapshot.get("attempts")) is int and snapshot["attempts"]>0 and
            number(snapshot.get("fragmentIdleBytes")) and
            all(snapshot.get(key) is False for key in ("engineActive","engineLiveExtents","hudLiveExtents")) and
            all(type(snapshot.get(key)) is int and snapshot[key]==0 for key in
                ("videoDecoders","fragmentLiveBytes","hudOwners","media3Allocators","media3InUseBytes")))


def rollback(report):
    original = report.get("originalTransientFlags")
    final = report.get("finalTransientFlags")
    valid = all(isinstance(f,dict) and set(f)==TRANSIENT_FLAGS and all(
        type(x) is bool for x in f.values()) and not (f["selectionShadow"] and f["selectionCandidate"])
        for f in (original,final))
    stopped = (report.get("terminalDisposition")=="OWNED_REPLAY_STOPPED" and
               report.get("terminalViewerSelectionCleared") is True)
    retirement_reported = "selectionAuthorityDetached" in report
    retired = (valid and stopped and report.get("selectionAuthorityDetached") is True
               and not final["selectionCandidate"] and not final["selectionShadow"])
    expected = dict(original, selectionCandidate=False, selectionShadow=False) if retired else original
    # Terminal session handles are retired. Other temporary choices still
    # need to match the original request state, including after teardown.
    after_stop=report.get("afterStop")
    quiet=observed_retirement(report)
    return dict(flags=valid and expected==final and report.get("transientFlagsRestored") is True and
                    (not retirement_reported or retired),
                changed=sorted(k for k in TRANSIENT_FLAGS if original[k]!=final[k]) if valid else None,
                selectionSessionDetached=retired if retirement_reported else None,
                renderer=report.get("rendererRequestRestored") is True and
                    report.get("rendererLeaseRetired") is True,
                terminalStop=stopped,
                observedZeroAfterStop=quiet,
                ownerFenceObserved=quiet and isinstance(after_stop.get("ownerFence"),dict),
                playbackRegistriesRetired=quiet and isinstance(after_stop.get("playbackRegistries"),dict),
                activation="UNVERIFIED")


def campaign_clock(report):
    """Bind action timestamps to the current tap and cleanup window."""
    if "stageSession" not in report:
        return True  # Older reports did not record start dispatch latency.
    run = report.get("run")
    delay, journal, cleanup = [report.get(k) for k in ("dispatchDelayMs","stageJournalMs","cleanupStartedMs")]
    if (not all(type(t) is int and t >= 0 for t in (run,delay,journal,cleanup)) or delay+journal > cleanup
            or type(report.get("stageJournalFailures")) is not int or report["stageJournalFailures"] != 0):
        return False
    events = [a for a in report.get("actions", []) if "actionId" in a]
    if not events:
        return False
    finish = run+delay
    ids = set()
    for event in events:
        ident = event.get("actionId")
        start, end = event.get("intentAtElapsedMs"), event.get("readinessObservedAtElapsedMs")
        if (not isinstance(ident,str) or not re.fullmatch(rf"{run}:[1-9][0-9]*",ident) or ident in ids
                or any(type(t) is not int for t in (start,end))
                or not finish <= start <= end <= run+cleanup or event.get("actionTotalMs") != end-start):
            return False
        ids.add(ident)
        finish = end
    return True


def terminal_actions(report, receipt):
    """A published ZIP cannot contain proof of its own later notification."""
    stages = ("cleanupStartedMs","cleanupFinishedMs","catalogueFrameMs",
              "elapsedThroughZipPublicationMs","elapsedThroughReceiptAttemptMs","elapsedThroughNotificationMs")
    times = [receipt.get(k) for k in stages]
    budget = 600_000 if report.get("campaignMode") == "QUALIFICATION" else 1_200_000
    return (campaign_clock(report)
            and isinstance(report.get("terminalAttempt"),str) and bool(report["terminalAttempt"]) and
            report["terminalAttempt"] == receipt.get("terminalAttempt") and
            report.get("terminalProtocol") == 1 and report.get("terminalViewerSelectionCleared") is True and
            all(report.get(k) == receipt.get(k) for k in stages[:3]) and
            all(type(t) is int and 0 <= t <= budget for t in times) and
            all(a <= b for a,b in zip(times,times[1:])) and
            receipt.get("terminalPhase") == "FINISHED" and receipt.get("budgetMs") == budget and
            all(receipt.get(k) is True for k in ("notificationDispatched","terminalWithinBudget","publicReceiptSaved")))


def bind_completion(source, completion):
    final = completion.get("terminalArchiveReceipt",completion)
    public = source.get("terminalArchiveReceipt") or {}
    if (not isinstance(final,dict) or final.get("terminalPhase")!="FINISHED" or
            any(public.get(k) is None or public[k] != final.get(k)
                for k in ("terminalAttempt","apkSha256","archiveSha256","sourceSha","run","elapsedThroughZipPublicationMs",
                          "budgetMs","checkpointSaved","terminalReceiptSaved","archiveReadbackVerified","zipPublished",
                          "withinBudget","measurementResult"))):
        raise ValueError("Completion does not match the original publication")
    source["terminalArchiveReceipt"] = final


WAIT_ROLES = {"BUFFERING_RING", "PREPARING_COMPOSED_VIDEO", "PREPARING_SINGLE_DECODER_SCENE",
              "UPDATING_SELECTED_FEEDS_CENTER", "LOCAL_VIDEO_WAIT_BADGE"}


def retained_proof(rows, expected):
    if any(type(row.get("retained")) is not bool or
           (not row["retained"] and "retainedSwitchGapUs" in row) for row in rows):
        return False
    kept = [row for row in rows if row["retained"]]
    keys = ("previousTile", "previousSource", "preCommandSwapUs", "previousSwapUs", "previousPtsUs",
            "firstPtsUs", "firstSwapUs", "retainedSwitchGapUs", "maxAdvancingGapUs")
    if len(kept) != expected or not all(type(row.get(key)) is int for row in kept for key in keys):
        return False
    return (len({row["previousTile"] for row in kept}) == expected and
            len({row["previousSource"] for row in kept}) == expected and all(
                row["previousSource"] >= 0 and row["preCommandSwapUs"] <= min(0, row["previousSwapUs"]) and
                row.get("retainedPtsAdvanced") is True and 0 <= row["previousPtsUs"] < row["firstPtsUs"] and
                0 < row["retainedSwitchGapUs"] <= row["maxAdvancingGapUs"] <= 100_000 and
                abs(row["firstSwapUs"] - row["previousSwapUs"] - row["retainedSwitchGapUs"]) <= 1
                for row in kept))


def programme_audio_screen(action):
    """Check the exported lifecycle and sink endpoints independently of the verdict."""
    receipt = action.get("programmeAudioContinuity") or {}
    before, after = (action.get(key) or {} for key in ("before", "after"))
    states = [point.get("decoderLifecycle") or {} for point in (before, after)]
    counters = ("audioEvents", "audioTrackEvents", "audioUnderruns", "audioSinkErrors", "audioPositionStarts")
    if any(type(state.get(key)) is not int or state[key] < 0 for state in states for key in counters):
        return "MISSING_LIFECYCLE_COUNTERS"
    if any(type(state.get("activeAudioTracks")) is not int or state["activeAudioTracks"] != 1
           for state in states) or states[0]["audioPositionStarts"] < 1:
        return "ACTIVE_TRACK_UNVERIFIED"
    for key in counters:
        if states[0][key] != states[1][key]:
            return ("POSITION_START_CALLBACK_CHANGED" if key == "audioPositionStarts" else "LIFECYCLE_COUNTER_CHANGED")
    first, last = (state.get("sink") or {} for state in states)
    stable = ("pauses", "flushes", "discontinuities", "regressions")
    advancing = ("acceptedBytes", "sampledNs", "positionUs")
    for sink in (first, last):
        if sink.get("scope") != "MEDIA3_SINK_NOT_ACOUSTIC" or any(
                type(sink.get(key)) is not int or sink[key] < 0 for key in ("owner", *stable, *advancing)):
            return "MISSING_SINK_COUNTERS"
    if first["owner"] <= 0 or first["owner"] != last["owner"]:
        return "SINK_OWNER_CHANGED_OR_UNVERIFIED"
    if any(first[key] != last[key] for key in stable):
        return "SINK_INTERRUPTION_COUNTER_CHANGED"
    if any(first[key] >= last[key] for key in advancing):
        return "SINK_PROGRESS_UNVERIFIED"
    if (receipt.get("result") != "NO_AUDIO_DISRUPTION_EVENT_OBSERVED" or
            receipt.get("sinkProgress") != "ADVANCING" or
            not identical(receipt.get("deltas"), dict.fromkeys(counters, 0))):
        return "AUDIO_RECEIPT_MISMATCH"
    return "VERIFIED_INTERNAL_ONLY"


def switch_screen(action, expected, count, kept):
    """Diagnose one scheduled change without conflating an absent measurement with zero."""
    probe=action.get("motionEvidence") or {}
    evidence=probe.get("eglWindowEvidence") or {}
    rows=evidence.get("windows") or []
    ui=action.get("uiVisibilityDurationMs")
    issues=[]
    if action.get("action")!=expected:
        issues.append("OUT_OF_ORDER_OR_MISSING")
    if action.get("result")!="READY":
        issues.append("SELECTION_NOT_READY")
    if probe.get("peakActiveVideoDecoders")!=1 or probe.get("ownerChanges")!=0:
        issues.append("OWNER_OR_DECODER_UNVERIFIED")
    if "postSeekContinuityBaseline" in probe:
        baseline = probe["postSeekContinuityBaseline"]
        if (not isinstance(baseline, dict) or baseline.get("programmeReady") is not True or
                baseline.get("preCommandFrame") is not True):
            issues.append("POST_SEEK_CONTINUITY_BASELINE_UNVERIFIED")
    audio = programme_audio_screen(action)
    if audio != "VERIFIED_INTERNAL_ONLY":
        issues.append("AUDIO_CHANGED_OR_UNVERIFIED")
    if not isinstance(ui,dict) or not WAIT_ROLES.issubset(ui) or any(not number(v) for v in ui.values()):
        issues.append("MISSING_WAIT_TIMINGS")
    waits={k:ui[k] for k in WAIT_ROLES if isinstance(ui,dict) and number(ui.get(k)) and ui[k]>0}
    if waits:
        issues.append("VISIBLE_WAIT")
    if not retained_proof(rows,kept):
        issues.append("RETAINED_CAMERAS_UNVERIFIED")
    matched=(evidence.get("result")=="ADVANCING_SUBMISSIONS" and
             type(evidence.get("sourceRevision")) is int and evidence["sourceRevision"]>0 and
             evidence["sourceRevision"]==evidence.get("expectedRevision") and len(rows)==count and
             all(type(r.get("tile")) is int and type(r.get("source")) is int and
                 r["source"]>=0 and r["source"]==r.get("expectedSource") and
                 type(r.get("submittedFrames")) is int and r["submittedFrames"]>=2 and
                 number(r.get("firstPtsUs")) and number(r.get("secondPtsUs")) and
                 r["secondPtsUs"]>r["firstPtsUs"] and
                 number(r.get("firstSwapUs")) and number(r.get("secondSwapUs")) and
                 r["secondSwapUs"]>r["firstSwapUs"] and number(r.get("maxAdvancingGapUs")) and
                 r["secondSwapUs"]-r["firstSwapUs"]<=r["maxAdvancingGapUs"]+1 for r in rows) and
             len({r["tile"] for r in rows})==len({r["source"] for r in rows})==count)
    if not matched:
        issues.append("SOURCE_OR_MOTION_UNVERIFIED")
    gaps=[r["maxAdvancingGapUs"] for r in rows if number(r.get("maxAdvancingGapUs"))]
    if any(gap>100_000 for gap in gaps):
        issues.append("VIDEO_GAP_OVER_100_MS")
    new=[r for r in rows if r.get("retained") is False]
    timely=(matched and action.get("action")==expected and action.get("result")=="READY" and
            len(new)==count-kept)
    motion=max((r["secondSwapUs"] for r in new),default=None) if timely else None
    return dict(expected=expected,actual=action.get("action"),actionId=action.get("actionId"),
                programmeAudioScreen=audio,issues=issues,waitMs=waits,
                expectedRetained=kept,expectedAdded=count-kept,
                addedFirstSwapsUs=[r["firstSwapUs"] for r in new] if timely else [],
                lastAddedSecondSwapMs=None if motion is None else motion/1000,
                peakObservedGapMs=max(gaps)/1000 if gaps else None)


def switch_audit(report):
    """Keep missing actions in their own round. Only an exact global order can pass."""
    actions = [a for a in report.get("actions", []) if (a.get("action") or "").startswith(
        ("A22_CONTINUITY_", "A22_REPLACE_", "A22_RESTORE_AFTER_REPLACE_"))]
    schedule = [list(changes(i)) for i in range(continuity_round_count(report.get("campaignMode")))]
    expected = [name for group in schedule for name, _ in group]
    names = [a["action"] for a in actions]
    screens, rounds = [], []
    for index, group in enumerate(schedule):
        lookup = {name for name, _ in group}
        observed = [a for a in actions if a["action"] in lookup]
        previous = 1
        rows = []
        for slot, (name, count) in enumerate(group):
            kept = min(previous, count) if name.startswith("A22_CONTINUITY_") else 3
            previous = count
            action = observed[slot] if slot < len(observed) else {}
            row = switch_screen(action, name, count, kept)
            scope = report.get("resumeScope") or {}
            if "videoProtection" in scope:
                expected_route = scope["videoProtection"]
                if (expected_route not in ("CLEAR", "DRM") or action.get("videoBefore") != expected_route or
                        action.get("videoAfter") != expected_route):
                    row["issues"].append("VIDEO_PROTECTION_CHANGED_OR_UNKNOWN")
            rows.append(row)
        screens.extend(rows)
        verified = sum(not r["issues"] for r in rows)
        ordered = [r["action"] for r in observed] == [name for name, _ in group]
        rounds.append(dict(index=index, planned=len(group), observed=len(observed),
                           verified=verified, ordered=ordered,
                           internalProofVerified=ordered and verified == len(group) and valid_round(report, index)))
    return dict(scope="SELECTION_DISPATCH_TO_MATCHED_EGL_ONLY", planned=len(expected),
                observed=len(names), verified=sum(r["verified"] for r in rounds),
                ordered=names == expected, rounds=rounds, rows=screens,
                unscheduled=sum((Counter(names) - Counter(expected)).values()))


def identical(a, b):
    """Persisted whole numbers may lose a decimal. True is never the number one."""
    if type(a) in (int, float) and type(b) in (int, float):
        return a == b
    if type(a) is not type(b):
        return False
    if isinstance(a, list):
        return len(a) == len(b) and all(identical(x, y) for x, y in zip(a, b))
    if isinstance(a, dict):
        return a.keys() == b.keys() and all(identical(v, b[k]) for k, v in a.items())
    return a == b


def valid_scope(report):
    scope = report.get("resumeScope") or {}
    fields = ("sourceSha", "apkSha256", "device", "content", "configuration", "mode", "anchor",
              "networkKey", "channels", "layout", "speed", "qualityOverrides")
    return (report.get("resumeSchema") == 31 and report.get("campaignMode") == "COMPLETE" and
            type(report.get("run")) is int and report["run"] > 0 and
            all(scope.get(k) is not None for k in fields) and scope["mode"] == "COMPLETE" and
            ("videoProtection" not in scope or scope["videoProtection"] in ("CLEAR", "DRM")) and
            isinstance(scope["networkKey"], str) and scope["networkKey"].strip() != "" and
            isinstance(scope["channels"], list) and len(scope["channels"]) >= 8 and
            all(isinstance(scope[k], str) and re.fullmatch("[a-f0-9]{%d}" % n, scope[k]) and
                scope[k] == report.get(k) for k, n in (("sourceSha", 40), ("apkSha256", 64))) and
            report.get("artifactIdentityVerified") is True and report.get("networkRouteStable") is True)


def resume_review(report, prior, current, switch_summary):
    """Credit only exact same-build sealed pairs with their source evidence.
    Never combine wall time, CPU or acceptance across separate runs."""
    pending = PAIRS - current
    reused = report.get("resumedPairIds") or []
    receipts = report.get("sealedPairReceipts") or []
    requested = report.get("currentRequestedPairs") or []
    skipped = report.get("previouslyObservedContinuity") or []
    earlier = report.get("historicalPairIds") or []
    issues, verified = [], {}
    if not report.get("originalRun") and not (reused or skipped or earlier):
        return dict(mode="FRESH", pendingPairs=sorted(pending))
    complete = (valid_scope(report) and type(report.get("originalRun")) is int and
                report["originalRun"] > 0 and report["originalRun"] != report["run"])
    if not complete:
        issues.append("INCOMPLETE_RESUME_IDENTITY")
    def known_ids(ids):
        return isinstance(ids, list) and all(isinstance(x, str) and x in PAIRS for x in ids)
    inventory = (known_ids(reused) and known_ids(requested) and len(reused + requested) == len(PAIRS)
                 and set(reused + requested) == PAIRS and type(report.get("resumedPairCount")) is int
                 and report["resumedPairCount"] == len(reused))
    if not inventory:
        issues.append("RESUME_INVENTORY_INVALID")
    if not known_ids(earlier):
        issues.append("UNKNOWN_HISTORICAL_PAIR")
    # A chain may span more than one interruption. A matching score from
    # another independent run cannot substitute for a missing predecessor.
    chain = {}
    child = report
    seen = {report.get("run")}
    while complete and child.get("originalRun"):
        parent_id = child["originalRun"]
        found = [p for p in prior if type(parent_id) is int and p.get("run") == parent_id]
        if len(found) != 1 or parent_id in seen:
            issues.append("PRIOR_REPORT_MISSING_AMBIGUOUS_OR_CYCLIC")
            break
        parent = found[0]
        if not valid_scope(parent) or not identical(report["resumeScope"], parent["resumeScope"]):
            issues.append("PRIOR_WORKLOAD_OR_BUILD_CHANGED")
            break
        chain[parent_id] = parent
        seen.add(parent_id)
        child = parent
    if inventory:
        for name in reused:
            claimed = [r for r in receipts if r.get("pair") == name]
            if len(claimed) != 1 or any(r.get("pair") == name for r in report.get("cells", [])):
                issues.append(name + ":REPEATED_OR_MISSING_RECEIPT")
                continue
            receipt = claimed[0]
            source_id = receipt.get("run")
            original = chain.get(source_id) if type(source_id) is int else None
            if not original:
                issues.append(name + ":PRIOR_RUN_REQUIRED")
                continue
            # Every link from this run back to the original must still carry the exact seal.
            broken = False
            for run, link in chain.items():
                if run == source_id:
                    break
                held = [r for r in link.get("sealedPairReceipts", []) if r.get("pair") == name]
                if not identical(held, [receipt]) or name not in (link.get("resumedPairIds") or []):
                    broken = True
                    break
            if broken:
                issues.append(name + ":INTERMEDIATE_RECEIPT_CHANGED")
                continue
            sealed = [r for r in original.get("sealedPairReceipts", []) if r.get("pair") == name]
            arms = [r for r in original.get("cells", []) if r.get("pair") == name]
            cells = {name + "_CONTROL", name + "_CANDIDATE"}
            if (receipt.get("networkStable") is not True or receipt.get("artifactVerified") is not True or
                    not identical(sealed, [receipt]) or not identical(arms, receipt.get("arms")) or
                    {r.get("cell") for r in arms} != cells or any(
                        r.get("cell") != name + ("_CANDIDATE" if r.get("candidate") else "_CONTROL") for r in arms)):
                issues.append(name + ":CHANGED_OR_UNSEALED_ARMS")
                continue
            result = pair_report(dict(original, comparisons=[receipt.get("comparison") or {}]), name)
            if result["screen"] not in ("PAIRED_SCREEN_ONLY", "TRANSITION_ONLY"):
                issues.append(name + ":PRIOR_PAIR_UNVERIFIED")
                continue
            verified[name] = source_id
    # A previous-round marker alone cannot prove that any frame moved.
    earlier_rounds = {}
    if (not isinstance(skipped, list) or
            any(type(i) is not int or not 0 <= i < len(switch_summary["rounds"]) for i in skipped)
            or len(set(skipped)) != len(skipped)):
        issues.append("INVALID_EARLIER_ROUNDS")
        skipped = []
    checks = {run: switch_audit(r) for run, r in chain.items()} if skipped else {}
    for i in skipped:
        if switch_summary["rounds"][i]["observed"]:
            issues.append(f"ROUND_{i}_REPEATED")
            continue
        for run, original in chain.items():
            if i in (original.get("previouslyObservedContinuity") or []):
                continue
            stats = checks[run]["rounds"][i]
            if stats["internalProofVerified"]:
                earlier_rounds[i] = run
            break
        if i not in earlier_rounds:
            issues.append(f"ROUND_{i}_ORIGINAL_EVIDENCE_REQUIRED")
    return dict(mode="RESUMED", scope="SEPARATE_RUNS_NO_COMBINED_DURATION_OR_RESOURCE_SCORE",
                currentPairs=sorted(current), priorPairsByRun=verified, priorRoundsByRun=earlier_rounds,
                earlierBuildPairsExcluded=sorted(earlier) if known_ids(earlier) else [],
                pendingPairs=sorted(pending - verified.keys()), issues=issues)


def quality_complete(report):
    receipt = report.get("exactRenditionTransition") or {}
    return (receipt.get("result") == "READY" and receipt.get("restored") is True and
            receipt.get("sourceHeight") == 1080 and receipt.get("requestedHeight") == 540 and
            receipt.get("feedCount") == 4)


def rapid_verified(proof, protection):
    if not isinstance(proof, dict) or proof.get("seekDispatchObserved") is not True:
        return False
    if protection is None:
        return True  # historical reports without a route
    if protection not in ("CLEAR", "DRM") or proof.get("videoProtection") != protection or not all(
            proof.get(k) is True for k in ("admitted", "seekIssued", "compositionPreparationObserved")):
        return False
    values = [proof.get(k) for k in ("seekTargetMs", "firstPositionMs", "lastPositionMs",
                                     "firstElapsedMs", "lastElapsedMs", "renderedDelta")]
    if not all(type(v) is int and 0 <= v < 2**63 for v in values):
        return False
    target, first, last, start, end, frames = values
    return (end > start and last > first and frames > 0 and
            -250 <= first-target <= start+250 and -250 <= last-target <= end+250)


def rapid_recovery(report):
    """Current-run seek observations only. No extrapolation from a dispatch or inherited label."""
    route = (report.get("resumeScope") or {}).get("videoProtection")
    rows, times = [], []
    for arm in report.get("continuity", []):
        proof = arm.get("rapidSupersession")
        if not isinstance(proof, dict):
            continue
        if route not in ("CLEAR", "DRM") or arm.get("videoProtection") != route:
            reason = "ROUTE_UNVERIFIED"
        elif proof.get("compositionPreparationObserved") is not True:
            reason = "PREPARATION_OVERLAP_UNVERIFIED"
        elif proof.get("seekIssued") is not True or proof.get("seekDispatchObserved") is not True:
            reason = "DISPATCH_UNVERIFIED"
        elif not rapid_verified(proof, route):
            reason = "TARGET_OR_MOTION_UNVERIFIED"
        else:
            reason = "OBSERVED_INTERNAL_ONLY"
            times.append(proof["lastElapsedMs"])
        rows.append({"round": arm.get("index"), "result": reason})
    return {"scope": "CURRENT_RUN_PLAYER_CLOCK_AND_RENDERER_ONLY", "rows": rows,
            "dispatchToObservedMotionMs": intervals(times)}


def valid_round(report, i):
    protection = (report.get("resumeScope") or {}).get("videoProtection")
    if i == 0 and protection != "DRM" and not adaptive_canvas_complete(report.get("adaptiveCanvasSelection") or {}):
        return False
    rows = [r for r in report.get("continuity", []) if type(r.get("index")) is int and r["index"] == i]
    if len(rows) != 1:
        return False
    row = rows[0]
    start, end = row.get("actionStart"), row.get("actionEnd")
    actions = report.get("actions", [])
    if not (type(start) is int and type(end) is int and 0 <= start < end <= len(actions)):
        return False
    labels = [a["action"] for a in actions[start:end] if (a.get("action") or "").startswith(
        ("A22_CONTINUITY_", "A22_REPLACE_", "A22_RESTORE_AFTER_REPLACE_"))]
    if protection is not None:
        if protection not in ("CLEAR", "DRM") or row.get("videoProtection") != protection:
            return False
        if any(a.get("videoBefore") != protection or a.get("videoAfter") != protection
               for a in actions[start:end] if a.get("action") in labels):
            return False
    readiness = "drmStartReady" if protection == "DRM" else "adaptiveStartReady"
    return (row.get("candidate") is (False,True,True,False,False,True)[i]
            and row.get("result") == "OBSERVED_INTERNAL_ONLY" and row.get("unsupportedCounts") == []
            and row.get(readiness) is True and rapid_verified(row.get("rapidSupersession"), protection)
            and labels == [name for name, _ in changes(i)])


def short_qualification(report):
    if report.get("campaignMode") != "QUALIFICATION":
        return None
    qualification = report.get("qualification")
    if not isinstance(qualification, dict):
        return None
    # The oldest exports predate the capture. Preserve their recorded verdicts.
    if "operationEvidence" not in report and "operationReconciliationStatus" not in qualification:
        return qualification
    evidence = report.get("operationEvidence")
    if evidence is None:
        status = "NOT_RECORDED"
    elif not isinstance(evidence, dict) or evidence.get("scope") != "SAMPLED_CALLER_RECEIPTS":
        status = "INVALID"
    else:
        recorded, discarded, findings = (evidence.get(key) for key in ("recorded", "discarded", "findings"))
        unmatched = evidence.get("unmatchedArchiveClaims", 0)
        permissions = evidence.get("unmatchedPermissions", 0)
        if any(type(count) is not int or not 0 <= count <= 2**31 - 1
               for count in (recorded, discarded, findings, unmatched, permissions)) or findings + unmatched + permissions > recorded:
            status = "INVALID"
        elif findings:
            status = "CONFLICT"
        elif discarded:
            status = "TRUNCATED"
        elif unmatched:
            status = "UNMATCHED_ARCHIVE_CLAIMS"
        elif permissions:
            status = "UNMATCHED_PERMISSIONS"
        elif not recorded:
            status = "EMPTY"
        else:
            status = "RECONCILED"
    reviewed = dict(qualification, operationReconciliationStatus=status)
    if status != "RECONCILED" and qualification.get("screenResult") in (
            "SCREEN_COMPLETE", "FOCUSED_CASES_COMPLETE", "METADATA_PAIR_VERIFIED"):
        reviewed.update(reportedScreenResult=qualification["screenResult"], screenResult="PARTIAL")
    return reviewed


def audit(report, *, archive_sha256=None, prior=()):
    budget = 600_000 if report.get("campaignMode") == "QUALIFICATION" else 1_200_000
    pairs = [pair_report(report, name) for name in sorted(PAIRS)]
    continuity = report.get("continuity", [])
    hud = hud_costs(report)
    geometry = report.get("mapGeometry") or {}
    receipt = report.get("terminalArchiveReceipt") or {}
    successful = [r["pair"] for r in pairs if r["screen"] == "PAIRED_SCREEN_ONLY"]
    transitions = [r["pair"] for r in pairs if r["screen"] == "TRANSITION_ONLY"]
    switch_summary = switch_audit(report)
    screens = switch_summary["rows"]
    focused = report.get("campaignMode") == "QUALIFICATION" and report.get("focusedFollowUp") is True
    pending_pairs = ({METADATA_PAIR} if focused else PAIRS) - set(successful + transitions)
    resume = ({"mode": "FOCUSED_FOLLOW_UP", "pendingPairs": sorted(pending_pairs),
               "earlierPairEvidence": report.get("focusedBaseline")}
              if focused else resume_review(report, prior, set(successful + transitions), switch_summary))
    gates = {
        "fullCurrentCampaign": report.get("campaignMode") == "COMPLETE" and resume["mode"] == "FRESH",
        "allCurrentPairs": len(successful) + len(transitions) == 15 and len(report.get("cells", [])) == 30,
        "allRounds": len(continuity) == len(switch_summary["rounds"]) and switch_summary["ordered"] and
            all(row["internalProofVerified"] for row in switch_summary["rounds"]),
        "hud": hud["qualified"] and hud.get("feeds") == 4,
        "geometry": geometry_complete(geometry),
        "restoredCanvases": restored_canvases_complete(geometry),
        "canvas": (report.get("resumeScope") or {}).get("videoProtection", "CLEAR") == "CLEAR"
                  and adaptive_canvas_complete(report.get("adaptiveCanvasSelection") or {}),
        "quality": quality_complete(report),
        "advancingWindows": switch_summary["ordered"] and switch_summary["verified"] == switch_summary["planned"],
        "publication": bool(re.fullmatch("[0-9a-f]{64}", archive_sha256 or "")) and
            receipt.get("archiveSha256") == archive_sha256 and
            all(re.fullmatch("[0-9a-f]{%d}" % length, report.get(k) or "") and receipt.get(k) == report[k]
                for k,length in (("sourceSha",40),("apkSha256",64))) and
            number(report.get("run")) and receipt.get("run") == report.get("run") and
            all(receipt.get(k) is True for k in ("checkpointSaved", "terminalReceiptSaved", "zipPublished",
                                                 "archiveReadbackVerified", "withinBudget")) and
            number(receipt.get("elapsedThroughZipPublicationMs")) and receipt["elapsedThroughZipPublicationMs"] <= budget,
        "stopped": report.get("terminalViewerSelectionCleared") is True,
    }
    restored=rollback(report)
    gates["retirementSnapshot"] = restored["observedZeroAfterStop"]
    gates["rollbackRequests"] = all(restored[k] for k in ("flags","renderer","terminalStop"))
    gates["cleanupReturnAndNotification"] = gates["publication"] and terminal_actions(report,receipt)
    stage_rows = [input_stages(trace) for action in report.get("actions", [])
                  if isinstance(trace := (action.get("after") or {}).get("latestFeedSelection"),dict)
                  and isinstance(trace.get("input"),dict)
                  and trace.get("id") != ((action.get("before") or {}).get("latestFeedSelection") or {}).get("id")]
    pointer_rows = [row for row in stage_rows if row.get("source") == "ANDROID_POINTER_DISPATCH"]
    input_summary = {"scope": "INPUT_DISPATCH_AND_HWUI_SUBMISSION_WITH_INTERNAL_EGL",
                     "observations": Counter(row["state"] for row in stage_rows),
                     "source": Counter(row.get("source", "INVALID") for row in stage_rows),
                     "dispatchToHandlerMs": intervals([row["dispatchToHandlerMs"] for row in pointer_rows]),
                     "dispatchToSubmissionMs": intervals([row["dispatchToSubmissionMs"] for row in pointer_rows
                                                          if "dispatchToSubmissionMs" in row]),
                     "completedTapToSubmissionMs": intervals([row["completedTapToSubmissionMs"] for row in pointer_rows
                                                               if "completedTapToSubmissionMs" in row]),
                     "addedFeedEglMsFromHandler": intervals([value for row in stage_rows
                         for value in row.get("addedFeedEglMsFromHandler", {}).values()]),
                     "physicalPresentation": "UNVERIFIED"}
    qualification = short_qualification(report)
    metadata_pair = next(r for r in pairs if r["pair"] == METADATA_PAIR)
    if (qualification and report.get("resumeSchema") == 31 and metadata_pair["screen"] != "PAIRED_SCREEN_ONLY" and
            qualification.get("screenResult") in ("SCREEN_COMPLETE", "FOCUSED_CASES_COMPLETE") and
            (metadata_pair["arms"] or METADATA_PAIR in (qualification.get("scheduledPairs") or []) and
             METADATA_PAIR not in (report.get("resumedPairIds") or []))):
        qualification = dict(qualification, reportedScreenResult=qualification["screenResult"],
                             screenResult="PARTIAL", metadataReview=metadata_pair["reason"] or "METADATA_PAIR_UNVERIFIED")
    return {"videoProtection": (report.get("resumeScope") or {}).get("videoProtection", "UNRECORDED"),
            "run": report.get("run"), "resume":resume, "switches":switch_summary, "rollback":restored, "latency": latency_groups(report), "hud": hud, "gates": gates, "pairs": pairs, "pairedScreens": len(successful),
            "singleFeedRetirement": retirement_memory(report), "inputStages": input_summary,
            "shortQualification": qualification,
            "rapidRecovery": rapid_recovery(report),
            "steadyTargets": {key: {"cpuPct": cpu, "pssMiB": memory} for key, cpu, memory
                              in [(1, 110, 400), (4, 130, 475), (8, 130, 575)]},
            "transitionScreens": transitions,
            "openPairs": sorted(pending_pairs), "physical": "REQUIRES_INDEPENDENT_WITNESS",
            "promotion": "NONE", "addedWindowFirstSwapUs": intervals([
                stamp for row in screens if not row["issues"] for stamp in row["addedFirstSwapsUs"]])}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("campaign", help="GrandVisor campaign ZIP or summary JSON")
    parser.add_argument("--receipt", help="Independent publication receipt for the same run")
    parser.add_argument("--completion", help="Final receipt or later re-export of the same run")
    parser.add_argument("--prior", action="append", default=[], help="Earlier ZIP or summary for an interrupted campaign. Repeat for each ancestor.")
    args = parser.parse_args()
    source = read(args.campaign)
    digest = None
    if args.receipt:
        source["terminalArchiveReceipt"] = read(args.receipt)
        if zipfile.is_zipfile(args.campaign):
            with open(args.campaign, "rb") as stream:
                digest = hashlib.file_digest(stream, "sha256").hexdigest()
    if args.completion:
        bind_completion(source,read(args.completion))
    print(json.dumps(audit(source, archive_sha256=digest, prior=[read(path) for path in args.prior]), indent=2, allow_nan=False))
