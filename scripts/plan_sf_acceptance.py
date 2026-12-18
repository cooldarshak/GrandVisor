#!/usr/bin/env python3
"""Conservative Plan SF focused-report gate. Internal observations are not physical pixels.

Exit 0 only for the internal correctness sweep; release acceptance is deliberately
separate and requires physical device/trace evidence which this JSON cannot prove.
"""
from __future__ import annotations

import argparse
import math
import json
import re
from pathlib import Path


def evaluate(report: dict) -> dict:
    failures: list[str] = []
    unverified: list[str] = []
    if report.get("kind") != "REAL_PROGRESSIVE_PLAYBACK_SUITE" or report.get("schema", 0) < 5:
        unverified.append("report lacks current focused-suite evidence schema")
    if report.get("result") != "COMPLETE":
        failures.append("suite did not complete")
    if report.get("restoredOriginalSelectionAndVisualMode") is not True:
        failures.append("original selection or visuals not restored")
    if not isinstance(report.get("sourceSha"), str) or not re.fullmatch(r"[0-9a-f]{40}", report["sourceSha"]):
        unverified.append("source identity unavailable")
    network = report.get("networkCumulative", {})
    native_fallbacks = network.get("nativeFallbacks")
    if native_fallbacks != 0:
        (failures if isinstance(native_fallbacks, int) and native_fallbacks > 0 else unverified).append(
            "native fallback absence not established")
    actions = report.get("actions", [])
    expected = {
        f"TRANSITION_{a}_TO_{b}"
        for a in range(1, 9) for b in range(1, 9) if a != b
    }
    completed = set()
    for action in actions:
        name = action.get("action", "UNKNOWN")
        if action.get("actionReadinessVerdict") == "FAIL" or action.get("geometryVerdict") == "FAIL" or action.get("programmeVerdict") == "FAIL":
            failures.append(f"{name}: readiness or geometry failed")
        if name in expected:
            if name in completed:
                failures.append(f"{name}: duplicate directed transition")
            if action.get("actionReadinessVerdict") == "PASS" and action.get("geometryVerdict") == "PASS" and action.get("programmeVerdict") == "PASS":
                completed.add(name)
            else:
                unverified.append(f"{name}: missing readiness or geometry proof")
    if expected - completed:
        unverified.append(f"{len(expected-completed)}/56 directed transitions lack internal proof")
    required_equal = ({f"EQUAL_COUNT_{kind}_{n}" for n in range(2, 9) for kind in ("REPLACE", "RESTORE")}
                      | {f"QUALITY_{kind}_{n}" for n in range(1, 9) for kind in ("CHANGE", "RESTORE")})
    equal_passed = set()
    for name in sorted(required_equal):
        matches = [a for a in actions if a.get("action") == name]
        if len(matches) == 1 and matches[0].get("actionReadinessVerdict") == "PASS" and matches[0].get("geometryVerdict") == "PASS" and matches[0].get("programmeVerdict") == "PASS":
            equal_passed.add(name)
        elif len(matches) > 1:
            failures.append(f"{name}: duplicate equal-count action")
        else:
            unverified.append(f"{name}: missing equal-count readiness or geometry proof")
    cells = report.get("cells", [])
    for count in (1,4,8):
        relevant = [c for c in cells if c.get("feeds") == count]
        if len(relevant) != 1 or relevant[0].get("result") != "OBSERVED" or relevant[0].get("geometryVerdict") != "PASS":
            unverified.append(f"{count}-feed steady window missing or unqualified")
    evidence = report.get("progressiveEvidence", {})
    if evidence.get("renderBeforeParent", 0) <= 0:
        unverified.append("no qualified Media3 render callback before upstream parent receipt")
    fault = evidence.get("fault", {})
    if not all(fault.get(key) is True for key in ("thrown", "earlyRead", "retryVerified")):
        unverified.append("controlled interruption with exact early-read retry not established")
    if report.get("networkRouteStable") is not True:
        (failures if report.get("networkRouteStable") is False else unverified).append(
            "exact default-network continuity not established")
    if report.get("networkAtStart") != report.get("networkAtEnd"):
        failures.append("network transport or validation changed")
    if (report.get("networkAtStart") or {}).get("validated") is not True:
        unverified.append("network validation unavailable")
    return {
        "internalCorrectness": "FAIL" if failures else "UNVERIFIED" if unverified else "PASS",
        "directedTransitionsWithInternalProof": len(completed),
        "directedTransitionsRequired": len(expected),
        "equalCountActionsWithInternalProof": len(equal_passed),
        "equalCountActionsRequired": len(required_equal),
        "failures": failures,
        "unverified": unverified,
        "physicalAcceptance": "UNVERIFIED_REQUIRES_DEVICE_TRACE_AND_VISUAL_EVIDENCE",
        "releaseQualified": False,
    }


def metric_comparison(baseline: dict, candidate: dict) -> dict:
    """Report paired deltas, not a physical-performance or release verdict."""
    keys = ("device", "tv", "profile", "contentId", "matchedConfiguration",
            "layout", "mapMode", "tower", "windowMs", "networkAtStart")
    mismatch = [key for key in keys if key not in baseline or key not in candidate
                or baseline[key] is None or baseline[key] != candidate[key]]
    if mismatch:
        return {"status": "UNVERIFIED_WORKLOAD_MISMATCH", "fields": mismatch}
    if baseline.get("result") != "COMPLETE" or candidate.get("result") != "COMPLETE":
        return {"status": "UNVERIFIED_INCOMPLETE_RUN"}
    # A matched declaration cannot establish unchanged Wi-Fi/cellular conditions,
    # thermal state, rendition, or actual screen presentation.
    metrics = []
    def valid(value):
        return isinstance(value, (int, float)) and not isinstance(value, bool) and value >= 0

    def delta(first, last):
        return last-first if valid(first) and valid(last) and last >= first else None

    def compare(name, old, new, **identity):
        if valid(old) and valid(new):
            metrics.append({**identity, "metric": name, "baseline": old, "candidate": new,
                            "delta": new-old, "deltaPercent": 100*(new-old)/old if old else None})

    def cell_stats(cell):
        samples = cell.get("systemSamples", [])
        pss = [s["pssKiB"] for s in samples if valid(s.get("pssKiB")) and s["pssKiB"] > 0]
        graphics = [s["deviceEvidence"]["graphicsPssKiB"] for s in samples
                    if valid(s.get("deviceEvidence", {}).get("graphicsPssKiB"))]
        thermal = [s["thermalStatus"] for s in samples if valid(s.get("thermalStatus"))]
        temperature = [s["batteryTemperatureTenthsC"] for s in samples if valid(s.get("batteryTemperatureTenthsC"))]
        result = {"cpuMs": cell.get("cpuMs"), "peakPssKiB": max(pss, default=None),
                  "peakGraphicsPssKiB": max(graphics, default=None),
                  "peakThermalStatus": max(thermal, default=None),
                  "peakBatteryTemperatureTenthsC": max(temperature, default=None),
                  "deviceDischargeEnergyMwh": cell.get("energyMwh") if cell.get("energyStatus") == "DEVICE_DISCHARGE_NOT_APP_ATTRIBUTION" else None,
                  "advancedMs": cell.get("advancedMs"), "renderedBuffers": cell.get("renderedBuffers")}
        if len(samples) >= 2:
            first = samples[0].get("deviceEvidence", {}).get("artCumulative", {})
            last = samples[-1].get("deviceEvidence", {}).get("artCumulative", {})
            for key in ("gc-count", "gc-time", "bytes-allocated", "bytes-freed",
                        "blocking-gc-count", "blocking-gc-time"):
                result["artDelta."+key] = delta(first.get(key),last.get(key))
            result["pssEndMinusStartKiB"] = (samples[-1]["pssKiB"]-samples[0]["pssKiB"]
                if valid(samples[-1].get("pssKiB")) and valid(samples[0].get("pssKiB")) else None)
        start, end = cell.get("start", {}), cell.get("end", {})
        result["codecDroppedBuffers"] = delta(start.get("localDroppedBuffers"),end.get("localDroppedBuffers"))
        overlay = cell.get("overlayWork", {})
        windows = overlay.get("windowFrameMetrics", [])
        if windows and overlay.get("omittedFrameReports", 0) == 0:
            result["appWindowFrozen700ms"] = sum(w.get("frozen700ms",0) for w in windows)
            maximum = [w["frameDuration"]["maxMs"] for w in windows
                       if valid(w.get("frameDuration",{}).get("maxMs"))]
            result["appWindowMaxFrameMs"] = max(maximum,default=None)
        return result

    for count in (1,4,8):
        a = next((c for c in baseline.get("cells", []) if c.get("feeds") == count), None)
        b = next((c for c in candidate.get("cells", []) if c.get("feeds") == count), None)
        if not a or not b or a.get("result") != "OBSERVED" or b.get("result") != "OBSERVED":
            continue
        sa, sb = cell_stats(a), cell_stats(b)
        for name, old in sa.items():
            compare(name,old,sb.get(name),feeds=count)
    def action_map(report):
        all_actions = report.get("actions", [])
        return {a["action"]: a for a in all_actions if a.get("action") and
                a.get("actionReadinessVerdict") == "PASS" and
                sum(b.get("action")==a["action"] for b in all_actions) == 1}
    old_actions,new_actions=action_map(baseline),action_map(candidate)
    for name in sorted(old_actions.keys() & new_actions.keys()):
        for key in ("elapsedMs", "newCodecCallbackLatencyMs", "seekDispatchToObservationMs",
                    "intentToObservedEglPresentationMs"):
            compare(key,old_actions[name].get(key),new_actions[name].get(key),action=name)
    return {"status": "DECLARED_WORKLOAD_MATCH_NOT_PHYSICAL_QUALIFICATION", "metrics": metrics}


def matched_device_windows(baseline: dict, candidate: dict, axis: str) -> dict:
    """Qualify only sampled matched workload, never actual physical scanout.

    Axis is explicit: same-build renderer/refresh experiments vary exactly
    one declared setting. Unsupported or changed conditions remain unverified.
    """
    reasons = []
    def valid_number(value):
        return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value) and value >= 0
    def reject(message):
        reasons.append(message)
    if axis not in ("renderer", "refresh", "same"):
        raise ValueError("unknown comparison axis")
    for name, report in (("baseline", baseline), ("candidate", candidate)):
        if report.get("kind") != "REAL_MATCHED_DEVICE_WINDOWS" or report.get("result") != "COMPLETE":
            reject(name + ": incomplete or wrong suite")
        if report.get("restoredOriginalSelectionAndVisualMode") is not True:
            reject(name + ": selection not restored")
        if report.get("networkRouteStable") is not True or report.get("networkAtStart") != report.get("networkAtEnd"):
            reject(name + ": network continuity not established")
        if (report.get("networkAtStart") or {}).get("validated") is not True:
            reject(name + ": unvalidated network")
    for key in ("device", "tv", "profile", "contentId", "matchedConfiguration",
                "layout", "mapMode", "tower", "windowMs", "networkAtStart"):
        if baseline.get(key) is None or baseline.get(key) != candidate.get(key):
            reject("workload differs: " + key)
    if axis != "same" and (not baseline.get("sourceSha") or baseline.get("sourceSha") != candidate.get("sourceSha")):
        reject("renderer/refresh comparison requires same source build")
    anchors = [r.get("anchorMs") for r in (baseline, candidate)]
    if not all(valid_number(a) for a in anchors) or abs(anchors[0]-anchors[1]) > 1000:
        reject("replay anchors differ by more than one second or unavailable")
    requested = [r.get("clearSurfaceRequested") for r in (baseline, candidate)]
    if not all(isinstance(v, bool) for v in requested) or (requested[0] != requested[1]) != (axis == "renderer"):
        reject("requested clear renderer not matched to axis")

    summaries = []
    def cell(report, count, name):
        items = [c for c in report.get("cells", []) if c.get("feeds") == count]
        if len(items) != 1 or items[0].get("result") != "OBSERVED" or items[0].get("geometryVerdict") != "PASS":
            reject(f"{name} {count}: steady geometry/readiness unverified")
            return None
        c = items[0]
        if not valid_number(c.get("durationMs")) or c["durationMs"] < 60_000:
            reject(f"{name} {count}: short measurement")
        frames = [c.get("start", {}), *c.get("samples", []), c.get("end", {})]
        paths = {f.get("presentationPath") for f in frames}
        ids = {f.get("outputDisplayId") for f in frames}
        if len(frames) < 3 or len(paths) != 1 or None in paths or "UNATTACHED" in paths or len(ids) != 1 or None in ids:
            reject(f"{name} {count}: unstable/missing output owner")
        if any(f.get("localActiveVideoDecoders") != 1 for f in frames):
            reject(f"{name} {count}: one decoder not continuously observed")
        dimensions = [f["sourceRenditions"] for f in frames if "sourceRenditions" in f]
        def known_sizes(d):
            return isinstance(d, dict) and len(d) == count and all(
                isinstance(v, list) and len(v) == 2 and all(valid_number(x) and x > 0 for x in v)
                for v in d.values())
        if len(dimensions) < 3 or not all(known_sizes(d) and d == dimensions[0] for d in dimensions):
            reject(f"{name} {count}: actual source renditions unknown or changed")
        observations = c.get("systemSamples", [])
        ev = [o.get("deviceEvidence", {}) for o in observations]
        hz = [e.get("displayRefreshHz") for e in ev]
        if len(ev) < 3 or not all(e.get("displayEvidenceScope") == "ATTACHED_VIDEO_OUTPUT" and e.get("displayId") in ids
                                  for e in ev) or not all(valid_number(h) and h > 0 for h in hz):
            reject(f"{name} {count}: attached display refresh unavailable")
            hz = []
        fixed = {}
        for key in ("brightnessSetting", "brightnessMode", "batteryPlugged", "powerSaveMode"):
            values = [e.get(key) for e in ev]
            if not values or any(v is None or v == -1 for v in values) or any(v != values[0] for v in values):
                reject(f"{name} {count}: unstable/unknown {key}")
            else:
                fixed[key] = values[0]
        temperatures = [o.get("batteryTemperatureTenthsC") for o in observations]
        thermals = [o.get("thermalStatus") for o in observations]
        adjusts = not observations or any(o.get("thermalPlaybackAdaptation") is not False for o in observations)
        if not adjusts:
            temperatures = [t for t in temperatures if valid_number(t)]
            thermals = [t for t in thermals if valid_number(t) and 0 <= t <= 6]
        if adjusts and (not temperatures or not all(valid_number(t) for t in temperatures)):
            reject(f"{name} {count}: temperature unavailable")
            temperatures = []
        if adjusts and (not thermals or not all(valid_number(t) and 0 <= t < 4 for t in thermals)):
            reject(f"{name} {count}: thermal unavailable or critical")
            thermals = []
        return {"path": next(iter(paths)) if len(paths) == 1 else None,
                "displayId": next(iter(ids)) if len(ids) == 1 else None,
                "sizes": dimensions[0] if dimensions else None, "hz": hz, "fixed": fixed,
                "temperature": temperatures, "thermal": thermals, "adjusts": adjusts}

    for count in (1, 4, 8):
        a, b = cell(baseline, count, "baseline"), cell(candidate, count, "candidate")
        if a is None or b is None:
            continue
        if a["sizes"] != b["sizes"] or a["fixed"] != b["fixed"] or a["displayId"] != b["displayId"]:
            reject(f"{count}: actual source quality/display/device settings differ")
        if a["adjusts"] != b["adjusts"]:
            reject(f"{count}: temperature policies differ")
        if a["adjusts"] and a["thermal"] and b["thermal"] and a["thermal"][0] != b["thermal"][0]:
            reject(f"{count}: starting thermal status differs")
        if a["adjusts"] and a["temperature"] and b["temperature"] and abs(a["temperature"][0]-b["temperature"][0]) > 20:
            reject(f"{count}: starting battery temperature differs by over 2 C")
        if axis == "renderer" and count > 1:
            expect = ["COMPOSED_SURFACE_VIEW" if v else "COMPOSED_TEXTURE_VIEW" for v in requested]
            if [a["path"], b["path"]] != expect:
                reject(f"{count}: requested clear renderer was not actually attached")
        elif a["path"] != b["path"]:
            reject(f"{count}: output path changed outside comparison axis")
        if a["hz"] and b["hz"]:
            if axis == "refresh":
                bands = []
                for h in (a["hz"], b["hz"]):
                    bands.append(60 if all(57 <= v <= 63 for v in h) else
                                 120 if all(114 <= v <= 126 for v in h) else None)
                if set(bands) != {60,120}:
                    reject(f"{count}: sampled refresh is not stable 60 vs 120 Hz")
            elif max(a["hz"]+b["hz"])-min(a["hz"]+b["hz"]) > 3:
                reject(f"{count}: sampled refresh varies outside comparison axis")
        summaries.append({"feeds":count, "baselinePath":a["path"], "candidatePath":b["path"],
                          "baselineRefreshRange": [min(a["hz"]),max(a["hz"])] if a["hz"] else None,
                          "candidateRefreshRange": [min(b["hz"]),max(b["hz"])] if b["hz"] else None,
                          "baselineThermalPeak":max(a["thermal"],default=None),
                          "candidateThermalPeak":max(b["thermal"],default=None)})
    result = {"status":"UNVERIFIED_DEVICE_CONDITIONS" if reasons else "SAMPLED_MATCH_NOT_PHYSICAL_QUALIFICATION",
              "axis":axis, "reasons":reasons, "windows":summaries, "releaseQualified":False}
    if not reasons:
        result["metrics"] = metric_comparison(baseline,candidate)["metrics"]
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("candidate", type=Path)
    parser.add_argument("--baseline", type=Path)
    parser.add_argument("--device-axis", choices=("same","renderer","refresh"),
                        help="Compare matched 1/4/8 device windows with explicit single-variable axis")
    args = parser.parse_args()
    candidate = json.loads(args.candidate.read_text())
    if args.device_axis:
        if not args.baseline:
            parser.error("--device-axis requires --baseline")
        result = matched_device_windows(json.loads(args.baseline.read_text()),candidate,args.device_axis)
        print(json.dumps(result, indent=2))
        return 0 if result["status"] == "SAMPLED_MATCH_NOT_PHYSICAL_QUALIFICATION" else 1
    result = evaluate(candidate)
    if args.baseline:
        result["comparison"] = metric_comparison(json.loads(args.baseline.read_text()), candidate)
    print(json.dumps(result, indent=2))
    return 0 if result["internalCorrectness"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
