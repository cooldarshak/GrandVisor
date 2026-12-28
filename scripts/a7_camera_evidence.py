"""Report camera cohorts and independent continuity evidence from local Pitwall exports.

Run with one or more plain text or ZIP logs from one test. No extraction,
authentication material, URLs or raw log lines are written to the report.
"""
import argparse
from collections import Counter, defaultdict
import json
from math import ceil, isfinite
from pathlib import Path
import re
from statistics import median
from zipfile import ZipFile, is_zipfile


def lines(paths):
    for path in paths:
        if is_zipfile(path):
            with ZipFile(path) as archive:
                for item in sorted(archive.infolist(), key=lambda it: it.filename):
                    if not item.is_dir() and item.filename.lower().endswith((".log", ".txt")):
                        with archive.open(item) as stream:
                            for row in stream:
                                yield row.decode("utf-8", errors="replace")
        else:
            with path.open(errors="replace") as stream:
                yield from stream


def ms(value):
    return type(value) in (int, float) and isfinite(value) and value >= 0


def cohort(rows):
    times = sorted(elapsed for elapsed, _, _ in rows if ms(elapsed))

    def percentile(q):
        return round(times[ceil(q * len(times))-1], 1) if times else None

    return dict(attempts=len(rows), moving=len(times), unconfirmed=len(rows)-len(times),
                medianMs=round(median(times), 1) if times else None,
                p50Ms=percentile(0.5), p95Ms=percentile(0.95), worstMs=percentile(1.0),
                under700=sum(t < 700 for t in times), under1000=sum(t < 1000 for t in times),
                under700Continuous=sum(ms(t) and t < 700 and ok for t, ok, _ in rows),
                under1000Continuous=sum(ms(t) and t < 1000 and ok for t, ok, _ in rows),
                firstUnreadAtOrAfter700=sum(ms(w) and w >= 700 for _, _, w in rows),
                unknownFirstUnread=sum(not ms(w) for _, _, w in rows))


def report(source):
    groups = defaultdict(list)
    counts = Counter()
    trials = Counter()
    flags = set()
    span_fields = ("drops", "outputBreaks", "underruns", "audioErrors", "videoEvents",
                   "audioEvents", "betweenDrops", "betweenBreaks", "betweenUnderruns",
                   "unknown", "bufferingSamples", "decoderMismatchSamples", "notPlayingSamples",
                   "inaudibleSamples")
    for line in source:
        if "A7_SESSION reason=" in line:
            counts["sessionSamples"] += 1
            values = dict(re.findall(r"(\w+)=(\d+)", line))
            flags.update(k for k in span_fields if int(values.get(k, 0)) > 0)
            if not all(k in values for k in span_fields):
                flags.add("missingFields")
        elif "A7_TRIALS planned=" in line:
            fields = dict(re.findall(r"(\w+)=(\d+)",line))
            for key in ("planned","attempted","confirmed","fresh","under700Continuous","under1000Continuous"):
                if key in fields:
                    trials[key] += int(fields[key])
        if not line.startswith("SELECTION_RESULT "):
            continue
        try:
            result = json.loads(line[len("SELECTION_RESULT "):])
            timing = result.get("switchTiming") or {}
            intent = timing.get("atIntent") or {}
            n = intent.get("incomingCount")
            if n != 1:
                counts["batch" if isinstance(n, int) and n > 1 else "zeroOrUnknownIncoming"] += 1
                continue
            a7 = result.get("a7") or {}
            elapsed = a7.get("confirmedMs") if result.get("outcome") == "MOVING_REQUESTED_ATLAS" else None
            continuity = a7.get("continuityObserved") is True
            boundary = next((b for b in timing.get("boundaries",[]) if b.get("stage") == "INTENT"), {})
            entry = (elapsed, continuity, boundary.get("minimumWaitMs"))
            installed = intent.get("incomingAlreadyInstalled")
            if installed == 1:
                # Visibility-only changes need no additional coded entry.
                groups["installed"].append((elapsed, continuity, None))
            elif installed == 0:
                groups["absent"].append(entry)
                if a7.get("category") == "FRESH_NETWORK":
                    groups["verifiedNetwork"].append(entry)
            else:
                counts["unknownMembership"] += 1
            origin = (result.get("input") or {}).get("source") or ""
            if origin.startswith("DIRECTOR_"):
                groups["director"].append(entry)
                if origin == "DIRECTOR_PIT_OPEN":
                    groups["pit"].append(entry)
            elif origin == "ANDROID_POINTER_DISPATCH":
                groups["manualTouch"].append(entry)
        except (ValueError, AttributeError, TypeError):
            counts["malformed"] += 1
    return {"groups": {k: cohort(v) for k, v in sorted(groups.items())},
            "otherRecords": dict(counts), "phoneCheck": dict(trials) or None,
            "observedSessionFlags": sorted(flags) if counts["sessionSamples"] else None}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", nargs="+", type=Path)
    print(json.dumps(report(lines(parser.parse_args().files)),indent=2))
