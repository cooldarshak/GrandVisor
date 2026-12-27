"""Summarise A6 app submissions and receiver receipts without exporting log content."""
import argparse
from collections import Counter, defaultdict
from datetime import datetime
import json
import math
from pathlib import Path
import re
import zipfile

MOTION = re.compile(r"A6_CAST_MOTION route=(PAIRED|GOOGLE_BAKED|GOOGLE) revision=\d+ elapsedMs=(\d+)\b")
RESULT = "SELECTION_RESULT "


def log_lines(path):
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as archive:
            for entry in archive.infolist():
                if not entry.is_dir() and entry.filename.lower().endswith((".txt", ".log")):
                    with archive.open(entry) as stream:
                        for line in stream:
                            yield line.decode("utf8", "replace")
    else:
        with path.open(encoding="utf8", errors="replace") as stream:
            yield from stream


def value(x):
    return type(x) in (float, int) and math.isfinite(x) and x >= 0


def latency(values, count):
    times = sorted(v for v in values if value(v))
    rank = math.ceil(count * .95)
    def at(n):
        return round(times[n - 1], 2) if 0 < n <= len(times) else None
    return dict(measured=len(times), missing=count - len(times),
                within100Ms=sum(t <= 100 for t in times),
                completedMedianMs=at(math.ceil(.5 * len(times))),
                completedP95Ms=at(math.ceil(.95 * len(times))),
                completedWorstMs=at(len(times)), allAttemptsP95Ms=at(rank))


def category(obj, name, allowed):
    v = obj.get(name)
    return v if v in allowed.split() else "UNKNOWN"


# Log files in an export can be in reverse order. Match identity before
# calculating delay. Preparation and scheduling alone never establish display.
DIRECTOR = re.compile(r"\b(DIRECTOR_VIEW_DETECTED|DIRECTOR_VIEW_SUBMITTED|DIRECTOR_CAMERA_SUBMITTED|"
                      r"DIRECTOR_PIT_REQUEST|DIRECTOR_PIT_SUBMITTED|CAMERA_PARALLEL) ")
STAMP = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)\s")


class DirectorEvidence:
    def __init__(self):
        self.detected = {}
        self.complete = {}
        self.cameras = {}
        self.pit_requests = {}
        self.pit_submitted = {}
        self.preparation = Counter()

    def record(self, line):
        match = DIRECTOR.search(line)
        if not match:
            return
        marker = match[1]
        fields = dict(re.findall(r"\b([A-Za-z]+)=([A-Za-z_0-9,]+)", line[match.end():]))
        if marker == "CAMERA_PARALLEL":
            self.preparation[category(fields, "result", "START FINISHED DECLINED")] += 1
            if fields.get("result") == "FINISHED" and fields.get("resident") == "true":
                self.preparation["exactResidentAtFinish"] += 1
            return
        try:
            stamp = STAMP.match(line)
            if not stamp:
                return
            instant = datetime.strptime("2000-" + stamp[1], "%Y-%m-%d %H:%M:%S.%f")
            epoch = int(fields["epoch"])
            if marker.startswith("DIRECTOR_PIT_"):
                key = (epoch, int(fields["enteredUtc"]), int(fields["driver"]))
                entries = self.pit_requests if marker == "DIRECTOR_PIT_REQUEST" else self.pit_submitted
            else:
                event = (epoch, int(fields["eventUtc"]), fields["view"])
                if marker == "DIRECTOR_CAMERA_SUBMITTED":
                    key = (*event, int(fields["driver"]))
                    entries = self.cameras
                else:
                    key = (*event, tuple(map(int, fields["drivers"].split(","))))
                    entries = self.detected if marker == "DIRECTOR_VIEW_DETECTED" else self.complete
        except (KeyError, ValueError):
            return
        entries[key] = min(instant, entries.get(key, instant))

    def summary(self):
        counts = Counter()
        first, full, pits = [], [], []
        for key, at in self.detected.items():
            submitted = [self.cameras[(*key[:3], driver)] for driver in key[3]
                         if self.cameras.get((*key[:3], driver), datetime.min) >= at]
            receipt = self.complete.get(key)
            if receipt is not None and receipt >= at:
                counts["full"] += 1
                full.append((receipt - at).total_seconds() * 1000)
                submitted.append(receipt)
            elif submitted:
                counts["cameraOnly"] += 1
            else:
                counts["noMatchingSubmission"] += 1
            if submitted:
                first.append((min(submitted) - at).total_seconds() * 1000)
        for key, at in self.pit_requests.items():
            received = self.pit_submitted.get(key)
            if received is not None and received >= at:
                pits.append((received - at).total_seconds() * 1000)
        return dict(detections=len(self.detected), receipts=counts,
                    detectionToFirstSubmission=latency(first, len(self.detected)),
                    detectionToFullSubmission=latency(full, len(self.detected)),
                    pitRequestToSubmission=latency(pits, len(self.pit_requests)),
                    parallelPreparation=self.preparation)


def analyze(lines):
    director = DirectorEvidence()
    groups = defaultdict(list)
    receipts = defaultdict(list)
    counts = Counter()
    for line in lines:
        director.record(line)
        motion = MOTION.search(line)
        if motion:
            receipts[motion[1]].append(int(motion[2]))
        if RESULT not in line:
            continue
        try:
            event, _ = json.JSONDecoder().raw_decode(line.partition(RESULT)[2].lstrip())
        except (ValueError, RecursionError):
            counts["malformed"] += 1
            continue
        if not isinstance(event, dict) or not isinstance(event.get("a6"), dict):
            counts["unclassified"] += 1
            continue
        a = event["a6"]
        key = (category(a,"device","TV TV_CONSTRAINED PHONE"),
               category(a,"route","SECURE LOCAL_ATLAS LOCAL_OTHER"),
               category(a,"controller","PICKER DIRECTOR OTHER"),
               category(a,"ceiling","OFF METADATA COMPRESSED MOVING"),
               "LIVE" if a.get("live") is True else "REPLAY" if a.get("live") is False else "UNKNOWN",
               str(a["speed"]) if value(a.get("speed")) else "UNKNOWN",
               "FRESH" if a.get("fresh") is True else "INSTALLED" if a.get("fresh") is False else "UNKNOWN")
        groups[key].append((a,event))
    out = []
    for key, rows in sorted(groups.items()):
        def matched(row, result):
            return (row.get("decoders") == 1 and result.get("outcome") == "MOVING_REQUESTED_ATLAS"
                    and result.get("eglMotionEvidence") == "MATCHED_ATLAS_MOTION"
                    and result.get("hasMovingRequestedEglEdge") is True)
        def times(field):
            return latency([a.get(field) for a,e in rows if matched(a,e)],len(rows))
        out.append(dict(group=key, attempts=len(rows),
                        readyAtApply=sum(a.get("ready")=="ADVANCING" for a,_ in rows),
                        multiDecoder=sum(value(a.get("decoders")) and a["decoders"]>1 for a,_ in rows),
                        videoGapOver100Ms=sum(value(e.get("longestObservedEglGapWithinInteractionMs")) and
                            e["longestObservedEglGapWithinInteractionMs"]>100 for _,e in rows),
                        choice=times("choiceToMotionMs"),apply=times("applyToMotionMs")))
    return dict(scope="App EGL estimates and matched receiver receipts only. Physical sound and display unverified.",
                groupOrder="device route controller ceiling timeline speed readiness",
                selections=out, excluded=counts, director=director.summary(),
                receivedOnly={k:latency(v,len(v)) for k,v in receipts.items()})


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file",type=Path,help="One recording or its exported ZIP")
    print(json.dumps(analyze(log_lines(parser.parse_args().file)),indent=2))
