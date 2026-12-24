#!/usr/bin/env python3
"""Summarize app-side TV key dispatch and focus observations from a diagnostic export."""
import argparse
from collections import Counter, defaultdict
from io import TextIOWrapper
import json
import math
from pathlib import Path
import re
from statistics import median
from zipfile import ZipFile, is_zipfile


TRACE = re.compile(r"^\S+\s+\S+\s+(\d+)\s+\d+\s+I\s+GrandVisorTvInput\s*:\s+(TV_KEY|TV_FOCUS) (.*)$")
KEY = re.compile(
    r"id=(\d+) route=(browse|picker|player|layout|race-data) code=(\d+) queuedMs=(\d+) "
    r"dispatchUs=(\d+) handled=(true|false)(?: repeat=(\d+))?"
)
FOCUS = re.compile(r"owner=(.+?) nearbyKey=(\d+|none) sinceKeyUs=(-?\d+)")
NAMES = {4: "Back", 19: "Up", 20: "Down", 21: "Left", 22: "Right", 23: "Select", 66: "Enter", 82: "Menu", 160: "Numpad enter"}


def lines(path):
    if not is_zipfile(path):
        with Path(path).open(encoding="utf-8", errors="replace") as source:
            yield from source
        return
    with ZipFile(path) as archive:
        for entry in archive.infolist():
            if entry.is_dir() or Path(entry.filename).suffix.lower() not in {".log", ".txt"}:
                continue
            with archive.open(entry) as source, TextIOWrapper(source, encoding="utf-8", errors="replace") as stream:
                yield from stream


def timing(values):
    ordered = sorted(values)
    return {"samples": len(ordered), "p50": median(ordered) if ordered else None,
            "p95": ordered[math.ceil(0.95 * len(ordered)) - 1] if ordered else None,
            "p99": ordered[math.ceil(0.99 * len(ordered)) - 1] if ordered else None}


def summarize(source):
    keys = {}
    focus = defaultdict(list)
    reused_ids = set()
    standalone = Counter()
    seen = set()
    for line in source:
        match = TRACE.fullmatch(line.rstrip())
        if not match or match[0] in seen:
            continue
        seen.add(match[0])
        pid, kind, message = match.groups()
        if kind == "TV_KEY":
            key = KEY.fullmatch(message)
            if not key:
                continue
            identifier, route, code, queued, dispatch, handled, repeat = key.groups()
            identity = pid, int(identifier)
            if identity in keys:
                reused_ids.add(identity)
            keys[identity] = (route, int(code), int(queued), int(dispatch), handled == "true", int(repeat or 0) > 0)
        else:
            row = FOCUS.fullmatch(message)
            if not row:
                continue
            owner, identifier, offset = row.groups()
            if identifier == "none":
                standalone[owner] += 1
            elif int(offset) >= 0:
                focus[pid, int(identifier)].append((int(offset), owner))

    groups = defaultdict(list)
    for identity, (route, code, queued, dispatch, handled, repeat) in keys.items():
        if identity not in reused_ids:
            earliest = min(focus.get(identity, []), default=None)
            groups[route, code, repeat].append((queued, dispatch, handled, earliest))

    rows = []
    for (route, code, repeat), observations in sorted(groups.items()):
        first = [entry[3] for entry in observations if entry[3] is not None]
        dispatch_return = timing(queued + dispatch / 1000 for queued, dispatch, _, _ in observations)
        rows.append({"route": route, "key": NAMES.get(code, str(code)), "keyCode": code,
                     "input": "SAMPLED_HELD_REPEAT" if repeat else "INITIAL_PRESS",
                     "handled": sum(entry[2] for entry in observations),
                     "queuedMs": timing(entry[0] for entry in observations),
                     "dispatchUs": timing(entry[1] for entry in observations),
                     "keyEventToDispatchReturnMs": dispatch_return,
                     "nearbyFocusUs": timing(entry[0] for entry in first),
                     "keyEventToNearbyFocusMs": timing(entry[0] + entry[3][0] / 1000
                                                        for entry in observations if entry[3] is not None),
                     "keysWithoutNearbyFocus": len(observations) - len(first),
                     "nearbyFocusTargets": dict(Counter(entry[1] for entry in first))})
    return {"scope": "APP_CALLBACKS_AND_NEARBY_FOCUS_ONLY", "physicalPresentation": "UNVERIFIED",
            "reusedProcessKeyIdsExcluded": len(reused_ids), "focusWithoutNearbyKey": dict(standalone),
            "focusWithoutKeyRecord": sum(len(events) for identity, events in focus.items() if identity not in keys),
            "keys": rows}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("export", type=Path)
    args = parser.parse_args()
    print(json.dumps(summarize(lines(args.export)), indent=2))
