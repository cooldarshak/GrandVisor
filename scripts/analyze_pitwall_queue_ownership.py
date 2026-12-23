#!/usr/bin/env python3
"""M51/M52: summarize actual queue refusals and graphics ownership, not inferred allocation bytes."""
import argparse
from collections import Counter
from datetime import datetime
from io import TextIOWrapper
import zipfile
import json
import math
import re
from pathlib import Path

# SurfaceView names include a nested [package/activity] before the BLAST
# suffix. The queue identity begins at the outer closing bracket.
QUEUE = re.compile(r"BufferQueueProducer:\s*\[(.+?)\]\(id:([^,]+),[^)]*\)")
COUNTS = re.compile(r"dequeuedCount:\s*(\d+),\s*acquiredCount:\s*(\d+),\s*mDequeueTimeout[:=]\s*(-?\d+)")
SLOT = re.compile(r"(detachBuffer|cancelBuffer): slot \d+ is not owned by the producer")
REPEAT = re.compile(
    r"^BUFFER_QUEUE_TIMEOUT repeats=(\d+) "
    r"(?:kind=(?:NONBLOCKING_REFUSAL|TIMED_DEQUEUE) physicalPresentation=NOT_MEASURED )?last="
)
THREADTIME = re.compile(r"(?:^|last=)\s*(?:\d{4}-)?\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}\.\d+\s+(\d+)\s+\d+\s+")
ENDPOINTS = re.compile(r"\bp:\s*(-?\d+),\s*c:\s*(-?\d+)")
FIELDS = re.compile(r"(\w+)=([^\s]+)")
LIFECYCLE_HEADER = re.compile(
    r"^(?P<date>(?:\d{4}-)?\d{2}-\d{2})\s+(?P<time>\d{2}:\d{2}:\d{2}\.\d+)"
    r"\s+(?P<pid>\d+)\s+(?P<thread>\d+)\s+"
)
DEAD_POST = re.compile(r"Handler \(([^)]+)\) \{([^}]+)\} sending message to a Handler on a dead thread")
NATIVE_OVERLAP_COUNTERS = ("terminalOverlap", "playbackOverlap", "unclassified", "releasePlaceholder",
                           "nativeFree", "nativeAcquired", "nativeStale", "terminalStale", "clientInvalidReturns")


def _parts(paths):
    for path in paths:
        if zipfile.is_zipfile(path):
            with zipfile.ZipFile(path) as archive:
                logs = [info for info in archive.infolist() if info.filename.endswith((".log", ".log.txt"))]
                if not logs:
                    raise ValueError("No device logs in archive")
                for part in sorted(logs, key=lambda item: Path(item.filename).name):
                    with archive.open(part) as raw, TextIOWrapper(raw, encoding="utf-8", errors="replace") as lines:
                        yield lines
        else:
            with path.open(encoding="utf-8", errors="replace") as lines:
                yield lines


def capture_lines(paths):
    """Read one capture in order, preserving repeats within each rotation."""
    seen = Counter()
    for lines in _parts(paths):
        current = Counter()
        for raw in lines:
            if not any(marker in raw for marker in ("BufferQueueProducer:", "GRAPHICS_OWNER_EVENT ",
                       "codecBackwardPts=", "SCENE_ASYNC_FENCE_WAIT ", "SCENE_DECODER_INGRESS ",
                       "platformGraphicsKiB=", "CODEC_OWNER_RETIRED ", "SCENE_NATIVE_QUEUE ",
                       "sending message to a Handler on a dead thread")):
                continue
            line = raw.rstrip("\r\n")
            # A timestamp, PID and thread identify replayed logcat records.
            # Untimestamped counters can legitimately repeat in later files.
            if THREADTIME.search(line):
                current[line] += 1
                if current[line] <= seen[line]:
                    continue
            yield line
        seen |= current


def analyze(lines, active_seconds=None):
    if active_seconds is not None and (not math.isfinite(active_seconds) or active_seconds <= 0):
        raise ValueError("Active duration must be positive and finite")
    queues = {}
    slot_events = {}
    owners = {}
    released = 0
    created = 0
    owner_peak = 0
    max_contexts = 0
    max_textures = 0
    fence_max = 0
    fence_count = 0
    ingress = 0
    coalesced = 0
    samples = []
    duplicates = unmatched = missing_creates = 0
    timestamps = []
    retired_on_thread = {}
    dead_posts = {}
    native_overlap = Counter()
    classified_windows = invalid_windows = 0
    for line in lines:
        header = LIFECYCLE_HEADER.match(line)
        post = DEAD_POST.search(line) if header and "dead thread" in line else None
        if header and (post or "CODEC_OWNER_RETIRED " in line):
            date, time = header.group("date", "time")
            stamp = datetime.fromisoformat(f"{'2000-' if len(date) == 5 else ''}{date}T{time}")
            origin = (int(header["pid"]), int(header["thread"]))
            if post:
                kind, handler = post.groups()
                key = (date, time, *origin, handler)
                row = dead_posts.get(key)
                if row is None:
                    row = {"timestamp": f"{date} {time}", "posting_pid": origin[0], "posting_thread": origin[1],
                           "handler_class": kind, "lines": 0, "nearby_retirement_on_posting_thread": None}
                    previous = retired_on_thread.get(origin)
                    if previous:
                        retired_at, generation, role = previous
                        delay_ms = int((stamp - retired_at).total_seconds() * 1000)
                        if 0 <= delay_ms <= 250:
                            row["nearby_retirement_on_posting_thread"] = {
                                "generation": generation, "role": role, "elapsed_ms": delay_ms}
                    dead_posts[key] = row
                row["lines"] += 1
            else:
                fields = dict(FIELDS.findall(line))
                retired_on_thread[origin] = (stamp, fields.get("generation"), fields.get("role"))

        thread = THREADTIME.search(line)
        pid = int(thread[1]) if thread else None
        q = QUEUE.search(line)
        if q:
            name, identity = q.groups()
            endpoints = ENDPOINTS.search(q.group())
            producer, consumer = map(int, endpoints.groups()) if endpoints else (None, None)
            key = (pid, producer, consumer, name, identity)
            slot = SLOT.search(line, q.end())
            if slot:
                violation = slot_events.setdefault(key, {"name": name, "id": identity, "pid": pid,
                    "producer": producer, "consumer": consumer, "detachBuffer": 0, "cancelBuffer": 0})
                violation[slot[1]] += 1
            if "waitForFreeSlotThenRelock" not in line:
                continue
            counts = COUNTS.search(line, q.end())
            if not counts:
                continue
            dequeued, acquired, timeout = counts.groups()
            repeat = REPEAT.match(line)
            count = int(repeat.group(1)) if repeat else 1
            row = queues.setdefault(key, {"name": name, "id": identity, "pid": pid,
                "producer": producer, "consumer": consumer, "events": 0,
                "nonblocking": 0, "max_dequeued": 0, "max_acquired": 0})
            row["events"] += count
            row["nonblocking"] += count if int(timeout) == 0 else 0
            row["max_dequeued"] = max(row["max_dequeued"], int(dequeued))
            row["max_acquired"] = max(row["max_acquired"], int(acquired))
        f = dict(FIELDS.findall(line))
        if line.startswith("SCENE_NATIVE_QUEUE "):
            if f.get("scope") != "PROCESS_LOG_ORDER" or any(
                    not f.get(key, "").isdecimal() for key in NATIVE_OVERLAP_COUNTERS):
                invalid_windows += 1
                continue
            classified_windows += 1
            native_overlap.update({key: int(f[key]) for key in NATIVE_OVERLAP_COUNTERS})
        elif "GRAPHICS_OWNER_EVENT " in line and "owner" in f:
            owner = (pid, f["owner"])
            event = f.get("event")
            if event == "RELEASE":
                unmatched += owner not in owners
                released += 1
                owners.pop(owner, None)
            elif event in ("CREATE", "CHANGE"):
                duplicates += event == "CREATE" and owner in owners
                missing_creates += event == "CHANGE" and owner not in owners
                created += event == "CREATE"
                owners[owner] = (int(f.get("contexts", 0)), int(f.get("decoderTextures", 0)))
                owner_peak = max(owner_peak, len(owners))
                max_contexts = max(max_contexts, sum(v[0] for v in owners.values()))
                max_textures = max(max_textures, sum(v[1] for v in owners.values()))
        elif "codecBackwardPts" in f:
            try:
                row = {key: int(f[key]) for key in ("codecEpoch", "codecBackwardPts", "codecReorderedMatches")}
            except (ValueError, KeyError):
                row = {"status": "UNVERIFIED"}
            timestamps.append(dict(row, pid=pid))
        elif "SCENE_ASYNC_FENCE_WAIT " in line:
            fence_max = max(fence_max, int(f.get("maxNs", 0)))
            fence_count += int(f.get("waits", 0))
        elif "SCENE_DECODER_INGRESS " in line:
            ingress += int(f.get("notifications", 0))
            coalesced += int(f.get("coalesced", 0))
        elif "platformGraphicsKiB" in f:
            try:
                samples.append((int(f["platformGraphicsKiB"]), int(f.get("sceneGraphicsOwners", -1))))
            except ValueError:
                pass
    for row in queues.values():
        row["configured_wait_events"] = row["events"] - row["nonblocking"]
        row["events_per_active_second"] = (row["events"] / active_seconds
                                           if active_seconds is not None else None)
        row["nonblocking_per_active_second"] = (row["nonblocking"] / active_seconds
                                                if active_seconds is not None else None)
        # mDequeueTimeout is a configured wait limit, not measured blocked time.
        row["actual_stall_duration_ns"] = "NOT_MEASURED"
    return {"active_seconds": active_seconds,
        "slot_ownership_messages": list(slot_events.values()),
        "native_queue_log_overlap": {"valid_windows": classified_windows, "invalid_windows": invalid_windows,
            "counts": dict(native_overlap) if classified_windows else None,
            "scope": "PROCESS_LOG_ORDER", "native_slot_to_client_index": "UNKNOWN"},
        "dead_handler_posts": list(dead_posts.values()),
        "queues": sorted(queues.values(), key=lambda q: -q["events"]),
        "duplicate_creates": duplicates, "unmatched_releases": unmatched,
        "changes_without_create": missing_creates, "timestamp_windows": timestamps,
        "owner_creates": created, "owner_releases": released, "owners_at_end": len(owners),
        "owner_peak": owner_peak, "egl_context_peak": max_contexts,
        "decoder_texture_peak": max_textures, "fence_waits": fence_count,
        "max_fence_wait_ns": fence_max, "notifications": ingress, "coalesced": coalesced,
        "graphics_samples": len(samples),
        "peak_graphics_kb": max((v[0] for v in samples), default=None),
        "peak_graphics_with_no_scene_kb": max((v[0] for v in samples if v[1] == 0), default=None),
        "vendor_allocation_bytes": "NOT_MEASURED",
        "physical_video_presentation": "NOT_MEASURED"}

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path, nargs="+", help="One benchmark ZIP or rotated logs in capture order")
    parser.add_argument("--active-seconds", type=float,
                        help="Duration of the pre-isolated active-playback log interval; omit if unknown")
    args = parser.parse_args()
    print(json.dumps(analyze(capture_lines(args.log), args.active_seconds), indent=2))
