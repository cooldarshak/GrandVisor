#!/usr/bin/env python3
"""BufferQueue ownership / nonblocking-pressure analysis of real Pitwall log exports.

These are *platform diagnostic strings*, not physical frame-loss measurements.
A BufferQueueProducer [MediaCodec.release] queue is not automatically the scene
SurfaceTexture queue. mDequeueTimeout=0 means immediate/nonblocking refusal.
Correlate with independent GL/callback/SurfaceFlinger evidence before a stall claim.
"""
import argparse
import json
import re
from collections import defaultdict
from datetime import datetime
from pathlib import Path

STAMP = re.compile(r"(?<!\d)(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d)\.(\d\d\d)")
THREADTIME = re.compile(r"\s+(\d+)\s+\d+\s+[VDIWEFAS]\s+")
QUEUE = re.compile(r"BufferQueueProducer:\s*\[([^\]]*)\](?:\(id:([^,)]*))?")
CODEC_MAX_DELAY = re.compile(
    r"CCodecBufferChannel:\s*\[([^\]]+)\]\s*(?:start:|updating)\s*max output delay\s*(\d+)")
DEQUEUED = re.compile(r"\bdequeuedCount:\s*(\d+)")
ACQUIRED = re.compile(r"\bacquiredCount:\s*(\d+)")
OWNERSHIP = ("SCENE_CODEC_INPUT_ATTACH", "SCENE_CODEC_INPUT_DETACH", "SCENE_CODEC_INPUT_RELEASE")
ISSUES = ("dequeueBuffer: waitForFreeSlotThenRelock: timeout",
          "detachBuffer: slot", "cancelBuffer: slot")
CLIENT_CODEC = re.compile(r"\bCODEC_OWNER_(STARTED|RELEASING|RETIRED|CALLBACK_DRAIN|INVALID_RETURN)\b")
FIELD = re.compile(r"\b(\w+)=([^\s]+)")


def at_ms(line):
    match = STAMP.search(line)
    if not match:
        return None
    month, day, hour, minute, second, ms = map(int, match.groups())
    try:
        return int(datetime(2026, month, day, hour, minute, second, ms * 1000).timestamp() * 1000)
    except ValueError:
        return None


def analyze(text, pid=None, start_ms=None, end_ms=None):
    owners = []
    events = []
    client_codecs = defaultdict(dict)
    codec_delays = defaultdict(set)
    drm_unbind = 0
    for line in text.splitlines():
        moment = at_ms(line)
        stamp = STAMP.search(line)
        threadtime = THREADTIME.match(line, stamp.end()) if stamp else None
        event_pid = int(threadtime.group(1)) if threadtime else None
        if pid is not None and event_pid != pid:
            continue
        if start_ms is not None and (moment is None or moment < start_ms):
            continue
        if end_ms is not None and (moment is None or moment >= end_ms):
            continue
        if "MediaDrm: Object Already unbinded" in line:
            drm_unbind += 1
        codec = CODEC_MAX_DELAY.search(line)
        if codec:
            codec_delays[codec.group(1).split("#", 1)[0]].add(int(codec.group(2)))
        for marker in OWNERSHIP:
            if marker in line:
                owners.append((moment, event_pid, marker))
                break
        client_codec = CLIENT_CODEC.search(line)
        if client_codec:
            fields = dict(FIELD.findall(line[client_codec.end():]))
            generation = fields.get("generation", "")
            role = fields.get("role", "")
            if event_pid is not None and generation.isdecimal() and role in ("audio", "video"):
                identity = (event_pid, role, int(generation))
                receipts = client_codecs[identity]
                kind = client_codec.group(1)
                if kind == "INVALID_RETURN":
                    receipts[kind] = receipts.get(kind, 0) + 1
                else:
                    receipts[kind] = (moment, fields)
        if "BufferQueueProducer:" not in line or not any(issue in line for issue in ISSUES):
            continue
        match = QUEUE.search(line)
        if not match:
            continue
        name, identity = match.groups()
        if "dequeueBuffer:" in line:
            issue = "dequeue_timeout"
        elif "detachBuffer:" in line:
            issue = "detach_not_owned"
        else:
            issue = "cancel_not_owned"
        repeats = re.search(r"BUFFER_QUEUE_TIMEOUT repeats=(\d+)", line)
        count = int(repeats.group(1)) if repeats and issue == "dequeue_timeout" else 1
        if not count:
            continue
        nonblocking = "mDequeueTimeout: 0" in line
        dq = DEQUEUED.search(line)
        aq = ACQUIRED.search(line)
        events.append((moment, event_pid, name, identity or "unknown", issue, count, nonblocking,
                       int(dq.group(1)) if dq else None,
                       int(aq.group(1)) if aq else None))
    rows = defaultdict(lambda: {
        "dequeue_timeout": 0, "nonblocking_dequeue_timeout": 0,
        "blocking_or_unknown_dequeue_timeout": 0,
        "detach_not_owned": 0, "cancel_not_owned": 0,
        "near_app_detach_or_release": 0,
        "inside_observed_client_release": 0,
        "observed_dequeued_counts": set(),
        "observed_acquired_counts": set(),
    })
    release_stamps = defaultdict(list)
    for moment, event_pid, kind in owners:
        if moment is not None and kind != "SCENE_CODEC_INPUT_ATTACH":
            release_stamps[event_pid].append(moment)
    client_releases = defaultdict(list)
    codec_receipts = []
    for (event_pid, role, generation), receipts in sorted(client_codecs.items()):
        release_start = receipts.get("RELEASING", (None, {}))[0]
        release_end, released_fields = receipts.get("RETIRED", (None, {}))
        drain_fields = receipts.get("CALLBACK_DRAIN", (None, {}))[1]
        if release_start is not None and release_end is not None and release_start <= release_end:
            client_releases[event_pid].append((release_start, release_end))
        codec_receipts.append({
            "pid": event_pid, "role": role, "generation": generation,
            "started": "STARTED" in receipts,
            "released": (released_fields["released"] == "true") if "released" in released_fields else None,
            "invalid_output_returns": receipts.get("INVALID_RETURN", 0),
            "lease_violations": int(released_fields["leaseViolations"])
                if released_fields.get("leaseViolations", "").isdecimal() else None,
            "callback_window_ran": (drain_fields["windowRan"] == "true") if "windowRan" in drain_fields else None,
            "buffer_callbacks_after_release": int(drain_fields["bufferCallbacksAfterRelease"])
                if drain_fields.get("bufferCallbacksAfterRelease", "").isdecimal() else None,
            "frame_callbacks_after_release": int(drain_fields["frameCallbacksAfterRelease"])
                if drain_fields.get("frameCallbacksAfterRelease", "").isdecimal() else None,
        })
    for moment, event_pid, name, identity, issue, count, nonblocking, dequeued, acquired in events:
        # Name and queue id are essential. Never group unrelated 'SurfaceTexture'
        # producers into one assumed codec output.
        key = name + "#" + identity
        row = rows[key]
        row[issue] += count
        if dequeued is not None: row["observed_dequeued_counts"].add(dequeued)
        if acquired is not None: row["observed_acquired_counts"].add(acquired)
        if issue == "dequeue_timeout":
            row["nonblocking_dequeue_timeout" if nonblocking
                else "blocking_or_unknown_dequeue_timeout"] += count
        if moment is not None and any(abs(moment - stamp) <= 3000 for stamp in release_stamps[event_pid]):
            row["near_app_detach_or_release"] += count
        # Native slots and their queues do not report the wrapper generation.
        # A time match gives context, even when several decoders are releasing.
        # Aggregated timeout repeats have only their last timestamp.
        if count == 1 and moment is not None and any(
                start <= moment <= end for start, end in client_releases[event_pid]):
            row["inside_observed_client_release"] += 1
    reported = {k: {name: sorted(value) if isinstance(value, set) else value
                    for name, value in row.items()} for k, row in sorted(rows.items())}
    codec_delay_values = {name: sorted(values) for name, values in sorted(codec_delays.items())}
    # A matching number is a correlation, not proof the queue belongs to
    # that specific decoder, nor permission to reduce HEVC DPB/reordering.
    possible_pool_match = any(
        abs(dequeued - delay) <= 1 for row in reported.values()
        for dequeued in row["observed_dequeued_counts"]
        for values in codec_delay_values.values() for delay in values)
    return {
        "queue_events": sum(row["dequeue_timeout"] + row["detach_not_owned"] +
                            row["cancel_not_owned"] for row in rows.values()),
        "nonblocking_timeouts": sum(row["nonblocking_dequeue_timeout"] for row in rows.values()),
        "blocking_or_unknown_timeouts": sum(row["blocking_or_unknown_dequeue_timeout"] for row in rows.values()),
        "app_attach_events": sum(kind == "SCENE_CODEC_INPUT_ATTACH" for _, _, kind in owners),
        "app_detach_events": sum(kind == "SCENE_CODEC_INPUT_DETACH" for _, _, kind in owners),
        "app_release_events": sum(kind == "SCENE_CODEC_INPUT_RELEASE" for _, _, kind in owners),
        "queue_by_identity": reported,
        "client_codec_receipts": codec_receipts,
        "client_release_window_is_correlation_not_slot_ownership": True,
        "codec_max_output_delay_by_name": codec_delay_values,
        "codec_output_delay_near_occupied_slots": possible_pool_match,
        "codec_output_delay_match_does_not_prove_causation": True,
        "media_drm_double_unbind_warnings": drm_unbind,
        "physical_queue_depth": "NOT_MEASURED",
        "physical_video_frames_dropped": "NOT_MEASURED",
        "teardown_nearby_is_correlation_not_proof": True,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    parser.add_argument("--pid", type=int, help="Select one logcat process")
    parser.add_argument("--from", dest="start", help="First logcat timestamp, inclusive (MM-DD HH:MM:SS.mmm)")
    parser.add_argument("--until", dest="end", help="Last logcat timestamp, exclusive (MM-DD HH:MM:SS.mmm)")
    args = parser.parse_args()
    start_ms = at_ms(args.start) if args.start else None
    end_ms = at_ms(args.end) if args.end else None
    if (args.start and start_ms is None) or (args.end and end_ms is None):
        parser.error("Timestamps must use MM-DD HH:MM:SS.mmm")
    if start_ms is not None and end_ms is not None and end_ms <= start_ms:
        parser.error("--until needs to be later than --from")
    print(json.dumps(analyze(args.log.read_text(encoding="utf-8", errors="replace"), args.pid, start_ms, end_ms),
                     indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
