#!/usr/bin/env python3
"""Score a campaign ZIP locally. Never combine historical or unmatched arms with this run."""

import argparse
import json
import math
import statistics
import zipfile


def number(x):
    return type(x) in (int, float) and math.isfinite(x) and x >= 0


def percentile(rows, target):
    values = sorted(v for v in rows if number(v))
    p95 = values[math.ceil(len(values) * .95) - 1] if values else None
    return dict(measured=len(values), missing=len(rows) - len(values), p95Ms=p95, targetMs=target,
                result="NO_SAMPLES" if not rows else "INCOMPLETE" if len(rows) != len(values)
                else "OVER_TARGET" if p95 > target else "WITHIN_TARGET_INTERNAL_ONLY")


def arm(row):
    snapshots = row.get("systemSamples", [])
    memory = [s["pssKiB"] for s in snapshots if number(s.get("pssKiB")) and s["pssKiB"] > 0]
    cpu, duration = row.get("cpuMs"), row.get("cpuObservationMs")
    return dict(cpuPercentOneCore=round(100 * cpu / duration, 3) if number(cpu) and number(duration) and duration else None,
                medianPssKiB=statistics.median(memory) if memory else None,
                thermalStatus=sorted({s["thermalStatus"] for s in snapshots if number(s.get("thermalStatus"))}),
                activation=row.get("activationEvidence"), result=row.get("result"))


def pair_result(report, comparison):
    pair = comparison["pair"]
    rows = [r for r in report.get("cells", []) if r.get("pair") == pair]
    result = dict(pair=pair, result=comparison.get("status"), reason=comparison.get("qualificationReason"))
    for value, label in [(False, "control"), (True, "candidate")]:
        selected = [r for r in rows if r.get("candidate") is value]
        if len(selected) != 1:
            return dict(result, result="MISSING_OR_DUPLICATE_ARM")
        result[label] = arm(selected[0])
    # A transition-only comparison does not qualify a steady-state CPU saving.
    if (result["result"] != "MATCHED_SCREENING_ONLY" or not report.get("artifactIdentityVerified")
            or not report.get("networkRouteStable")):
        return result
    for key, out in [("cpuPercentOneCore", "cpuRelativePercent"), ("medianPssKiB", "pssRelativePercent")]:
        old, new = result["control"][key], result["candidate"][key]
        if old and new is not None:
            result[out] = round(100 * (new - old) / old, 2)
    if "cpuRelativePercent" in result and "pssRelativePercent" in result:
        result["cpuAndMemoryTargetsMet"] = result["cpuRelativePercent"] <= -10 and result["pssRelativePercent"] <= 5
    return result


def score(report):
    ui, warm, cold14, cold48, unknown, misses, seen = [], [], [], [], [], [], set()
    transitions = []
    for action in report.get("actions", []):
        name = action.get("action", "")
        if not name.startswith(("A22_CONTINUITY_", "A22_REPLACE_", "A22_RESTORE_AFTER_REPLACE_")):
            continue
        before, after = action.get("before") or {}, action.get("after") or {}
        trace = after.get("latestFeedSelection") or {}
        identity = trace.get("id")
        reasons = []
        if identity is None or identity in seen or identity == (before.get("latestFeedSelection") or {}).get("id"):
            reasons.append("MISSING_OR_STALE_SELECTION_TRACE")
            trace = {}
        seen.add(identity)
        if action.get("result") != "READY":
            reasons.append(action.get("result") or "NO_RESULT")
        ui.append(trace.get("nextUiFrameCallbackMs"))
        requested = trace.get("requestedSources") or []
        per_feed = trace.get("firstMovingFrameByFeed") or {}
        moving = trace.get("firstMovingRequestedAtlasEglMs")
        if not requested or len(requested) != after.get("feedCount") or any(
                not number((per_feed.get(s) or {}).get("tapToEglMs")) for s in requested):
            reasons.append("PER_FEED_MOTION_UNVERIFIED")
        if not number(moving) or not trace.get("hasMovingRequestedEglEdge"):
            reasons.append("MISSING_REQUESTED_PICTURE")
        if not trace.get("hasTapEglEdge"):
            reasons.append("OUTGOING_FRAME_UNVERIFIED")
        interval = trace.get("longestObservedEglGapWithinInteractionMs")
        if not number(interval):
            reasons.append("PICTURE_GAP_UNVERIFIED")
        visibility = action.get("uiVisibilityDurationMs")
        if not isinstance(visibility, dict) or any(not number(v) or v > 0 for v in visibility.values()):
            reasons.append("OVERLAY_VISIBLE_OR_UNVERIFIED")
        motion = action.get("motionEvidence") or {}
        if motion.get("ownerChanges") != 0 or motion.get("peakActiveVideoDecoders") != 1:
            reasons.append("DECODER_CONTINUITY_UNVERIFIED")
        if motion.get("samplesWithoutAudioDecoder") != 0 or motion.get("samplesUnknownAudioDecoder") != 0:
            reasons.append("AUDIO_OWNER_UNVERIFIED")
        if (action.get("programmeAudioContinuity") or {}).get("result") != "NO_AUDIO_DISRUPTION_EVENT_OBSERVED":
            reasons.append("AUDIO_CONTINUITY_UNVERIFIED")
        arrival = moving if action.get("result") == "READY" and trace.get("hasMovingRequestedEglEdge") else None
        direction = before.get("feedCount"), len(requested)
        if (trace.get("warmedMetadataConsumption") or {}).get("fragments", 0) > 0:
            warm.append(arrival)
        elif direction == (1, 4):
            cold14.append(arrival)
        elif direction == (4, 8):
            cold48.append(arrival)
        else:
            unknown.append(action.get("actionId"))
        transitions.append(dict(actionId=action.get("actionId"), action=name,
                                observedPictureGapMs=interval, requestedMovingMs=arrival,
                                perFeedMovingMs=[(per_feed.get(s) or {}).get("tapToEglMs") for s in requested],
                                visibleOverlaysMs=visibility, decodedSources=after.get("decodedAtlasSourceCount"),
                                requestedSources=len(requested), output=[after.get("outputWidth"), after.get("outputHeight")]))
        if reasons:
            misses.append(dict(actionId=action.get("actionId"), action=name, reasons=reasons))
    return dict(result=report.get("result"), run=report.get("run"), coverage=report.get("coverage"),
                nextUiFrame=percentile(ui, 100), preparedMedia=percentile(warm, 500),
                noPreparedReceipt1to4=percentile(cold14, 2000), noPreparedReceipt4to8=percentile(cold48, 2500),
                otherOrUnknownActions=unknown, issues=misses, transitions=transitions,
                pairs=[pair_result(report, c) for c in report.get("comparisons", [])],
                physical="UNVERIFIED", promotion="NONE")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("campaign_zip")
    args = parser.parse_args()
    with zipfile.ZipFile(args.campaign_zip) as z:
        data = json.loads(z.read("summary.json"))
    print(json.dumps(score(data), indent=2))
