"""Offline A4-01 timing audit. Read local summaries or a device ZIP without extraction."""
import argparse
import json
import math
from pathlib import Path
import statistics
from collections import Counter
import re
import zipfile


def summaries(path):
    if path.suffix.lower() != ".zip":
        yield json.loads(path.read_bytes())
        return
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if entry.filename.endswith("-a401-summary.json"):
                if entry.file_size > 32 * 1024 * 1024:
                    raise ValueError("Oversized benchmark summary")
                yield json.loads(archive.read(entry))


def runtime_evidence(path):
    """Count direct logcat records once across overlapping exports in one ZIP."""
    events = Counter()
    pattern = re.compile(r"^\d\d-\d\d \d\d:\d\d:\d\d\.\d+ +\d+ +\d+ [A-Z] "
                         r"(BufferQueueProducer|GrandVisorSingleDecoder|PitwallPlayback): ")
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if not entry.filename.endswith(".log.txt"):
                continue
            if entry.file_size > 128 * 1024 * 1024:
                raise ValueError("Oversized device log")
            part = Counter()
            with archive.open(entry) as stream:
                for raw in stream:
                    if len(raw) > 4096:
                        continue
                    line = raw.decode("utf-8", "replace").rstrip()
                    match = pattern.match(line)
                    if match and any(marker in line for marker in (
                        "BufferQueueProducer:", "SCENE_CODEC_INPUT_DETACH ", "CAMERA_TRANSFER ",
                        "CAMERA_SOURCE_CUT_REJECT ", "SCENE_CODEC_RELEASE ", "phase=REBUFFER ")):
                        part[line] += 1
            events |= part
    counts = Counter()
    transfer_ms = {}
    for line in events.elements():
        fields = dict(re.findall(r"(\w+)=([\w.-]+)", line))
        if "BufferQueueProducer:" in line:
            for marker in ("dequeueBuffer: waitForFreeSlot", "detachBuffer: slot", "cancelBuffer: slot"):
                if marker in line:
                    counts[marker.split(":")[0]] += 1
        elif "SCENE_CODEC_INPUT_DETACH " in line:
            counts["surfaceDetach"] += 1
        elif "SCENE_CODEC_RELEASE " in line:
            counts["lateReleaseCallbacks"] += int(fields.get("callbacksAfterReleaseTime", "0"))
        elif "phase=REBUFFER " in line:
            counts["rebuffer"] += 1
            counts["rebufferMs"] += int(fields.get("durationMs", "0"))
        elif "CAMERA_SOURCE_CUT_REJECT " in line:
            counts["cutRejected_" + fields.get("reason", "unknown")] += 1
        elif "CAMERA_TRANSFER " in line:
            lane = ("camera" if fields.get("candidate") == "true" else
                    "lookahead" if fields.get("optional") == "true" else "programme")
            if fields.get("result") != "COMPLETE":
                counts[lane + "Incomplete"] += 1
                continue
            overlap = int(fields.get("activeAtOpen", "1")) - int(fields.get("camerasAtOpen", "0"))
            if lane == "camera" and overlap > 0:
                lane = "cameraWithOtherReadsAtOpen"
            transfer_ms.setdefault(lane, []).append(int(fields["elapsedUs"]) / 1000)
    return counts, transfer_ms


def next_cut_ms(position_ms, cadence_ms, lead_ms):
    """Ideal 1x grid anchored at zero. Match the player's strictly-future condition."""
    if position_ms < 0 or cadence_ms <= 0 or lead_ms < 0:
        raise ValueError("Invalid replay position, cadence or lead")
    return ((position_ms + lead_ms) // cadence_ms + 1) * cadence_ms - position_ms


def stats(values):
    data = sorted(v for v in values if v is not None)
    if not data:
        return "unknown"
    return (f"n={len(data)} median={statistics.median(data):.1f} "
            f"p95={data[math.ceil(.95 * len(data)) - 1]:.1f} worst={data[-1]:.1f} ms")


def analyze(reports, cadence_ms=None, lead_ms=350):
    unique = {}
    for report in reports:
        if report.get("kind") != "A4_01_SWITCHING":
            continue
        key = report["sourceSha"], report["run"]
        if unique.setdefault(key,report) != report:
            raise ValueError("Conflicting summaries for the same run")
    if not unique:
        raise ValueError("No A4-01 summary")
    # Never pool different versions, playback rates or devices into one estimate.
    if len({(d["sourceSha"], d["device"], d["playbackSpeed"]) for d in unique.values()}) > 1:
        raise ValueError("Analyze each build, device and speed separately")
    rows = [row for d in unique.values() for row in d["switches"]]
    planned = sum(d["plannedSwitches"] for d in unique.values())
    met = sum(row.get("verdict") == "WITHIN_INTERNAL_LIMIT" for row in rows)
    print(f"{len(unique)} runs, {len(rows)}/{planned} recorded, {met}/{planned} within app limits")
    print("Exploratory pooled timings. No physical presentation or release verdict.")
    for operation in ("ADD", "REPLACE", "READD", "REMOVE"):
        print(operation, stats(r.get("handlerToMovingLayoutSubmissionMs") for r in rows
                               if r.get("operation") == operation))
    singles = [r for r in rows if r.get("targetFeeds") == 1]
    print("Single-source observations within 650 ms", sum(
        r.get("singleObservedWithin650ms") is True for r in singles), "of", len(singles))
    changes = [r for r in rows if r.get("cameraQueue")]
    print("Handler to arm", stats(r.get("handlerToArmMs") for r in changes))
    print("Arm to callback", stats(r.get("armToCodecCallbackMs") for r in changes))
    timing = [r["switchTiming"] for r in rows if r.get("switchTiming")]
    print("Rows with client read instrumentation", len(timing), "dropped events",
          sum(t.get("dropped", 0) for t in timing))
    reads = [item for t in timing for item in t["reads"]]
    for role in sorted({item["role"] for item in reads}):
        lane = [v for v in reads if v["role"] == role]
        print(role, "reads", len(lane), "failed", sum(not v["completed"] for v in lane),
              "cache or joined", sum(v.get("source") in ("CACHE","JOINED") for v in lane))
        for field in ("requestToResponseHeadersMs","upstreamToFirstByteMs"):
            print(" ", field, stats(v.get(field) for v in lane if v["completed"]))
    if cadence_ms is None:
        return
    if next(iter(unique.values()))["playbackSpeed"] != 1:
        raise ValueError("The cadence model requires 1x replay")
    # Deliberately separate observed handoffs from this optimistic thought
    # experiment. No delivery, composition or render cost. No synthetic passes.
    print(f"Model only, instantly ready, zero-aligned {cadence_ms} ms cuts, {lead_ms} ms lead")
    for size in sorted({v["targetFeeds"] for v in changes}):
        waits = [(next_cut_ms(v["selectionPositionMs"],cadence_ms,lead_ms),v["internalLimitMs"])
                 for v in changes if v["targetFeeds"] == size and v.get("selectionPositionMs") is not None]
        print(size,"feeds",sum(wait < limit for wait,limit in waits),"of",len(waits),
              "could fit before display overhead,", stats(wait for wait,_ in waits))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports",type=Path,nargs="+")
    parser.add_argument("--cadence-ms",type=int,help="Optional hypothetical uniform IDR spacing at 1x")
    parser.add_argument("--lead-ms",type=int,default=350)
    args = parser.parse_args()
    analyze((d for path in args.reports for d in summaries(path)),args.cadence_ms,args.lead_ms)

    for path in args.reports:
        if path.suffix.lower() == ".zip":
            counts, times = runtime_evidence(path)
            if counts:
                print("Device log events (entire export)", dict(sorted(counts.items())))
            for lane, values in sorted(times.items()):
                print("Completed source reads", lane, stats(values))
