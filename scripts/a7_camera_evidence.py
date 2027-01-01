"""Report camera cohorts and independent continuity evidence from local Pitwall exports.

Run with one or more plain text or ZIP logs from one test. No extraction,
authentication material, URLs or raw log lines are written to the report.
"""
import argparse
from collections import Counter, defaultdict, deque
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
                from700To999=sum(700 <= t < 1000 for t in times),
                atLeast1000=sum(t >= 1000 for t in times),
                under700=sum(t < 700 for t in times), under1000=sum(t < 1000 for t in times),
                under700Continuous=sum(ms(t) and t < 700 and ok for t, ok, _ in rows),
                under1000Continuous=sum(ms(t) and t < 1000 and ok for t, ok, _ in rows),
                firstUnreadAtOrAfter700=sum(ms(w) and w >= 700 for _, _, w in rows),
                unknownFirstUnread=sum(not ms(w) for _, _, w in rows))


class DirectorCoverage:
    """Count distinct playback events and verified sets of submitted windows.

    Individual pictures never prove simultaneous display. Match complete sets
    in one VIEW_SUBMITTED receipt, even for overlapping pairs at the same tick.
    """
    event = re.compile(r"\bDIRECTOR_(VIEW_DETECTED|VIEW_SUBMITTED|CAMERA_SUBMITTED|"
                       r"PIT_REQUEST|PIT_SUBMITTED|PIT_FIELD|RELEASE)\b")
    owner = re.compile(r"\b(\d+)\s+\d+\s+I\s+GrandVisorDirector:")
    paired = {"BATTLE_PAIR", "CLOSE_BATTLES", "OVERTAKES", "PIT_EXIT", "RESTART"}

    def __init__(self):
        self.detected = set()
        self.submitted = set()
        self.cameras = defaultdict(set)
        self.requested = Counter()
        self.pits = Counter()
        self.held = []
        self.fields = []
        self.open_actions = {}
        self.preflight = set()
        self.readiness = {}

    def observe(self, line):
        # The summary can be lost at log rotation. A raw rejection is
        # independent evidence. Keep it separate from the cohort counts.
        if "SELECTION_BEGIN " in line or "SELECTION_ERROR " in line:
            match = re.search(r"\b(\d+)\s+\d+\s+\w\s+PitwallPlanT:\s+SELECTION_(BEGIN|ERROR) id=(\d+)\s", line)
            if not match:
                return
            key = match[1], match[3]
            if match[2] == "BEGIN":
                origin = re.search(r"\borigin=(DIRECTOR_[A-Z_]+)\b", line)
                self.open_actions[key] = origin[1] if origin else None
            elif self.open_actions.get(key) and "stage=PREFLIGHT " in line:
                self.preflight.add(key)
            return
        if "DIRECTOR_READINESS " in line:
            fields = dict(re.findall(r"\b(\w+)=([\w,]+)",line.split("DIRECTOR_READINESS ",1)[1]))
            owner = self.owner.search(line)
            names = ("epoch","eventUtc","view","drivers","driver","route","protected","live","remote","state")
            if not all(name in fields for name in names):
                return
            if fields["state"] not in {"VISIBLE","PENDING","MOVING","COMPRESSED","NO_OFFER","NOT_MOVING","UNKNOWN"}:
                return
            drivers = frozenset(fields["drivers"].split(","))
            if fields["driver"] not in drivers:
                return
            route = "/".join(fields[name] for name in ("route","protected","live","remote"))
            key = (owner[1] if owner else None,fields["epoch"],fields["eventUtc"],fields["view"],
                   drivers,fields["driver"],route)
            self.readiness.setdefault(key, (fields["state"],fields.get("height")))
            return
        marker = self.event.search(line)
        if not marker:
            return
        kind = marker[1]
        fields = dict(re.findall(r"\b(\w+)=([A-Z_0-9,]+)\b", line[marker.end():]))
        owner = self.owner.search(line)
        epoch = fields.get("epoch")
        if not epoch:
            return
        scope = (owner[1] if owner else None, epoch)
        driver = fields.get("driver")
        if kind == "PIT_FIELD":
            if fields.get("count", "").isdigit():
                self.fields.append(int(fields["count"]))
        elif kind == "RELEASE":
            duration = fields.get("submittedMs", "")
            if duration.isdigit():
                self.held.append(int(duration))
        elif kind.startswith("PIT_"):
            if driver and fields.get("enteredUtc"):
                ledger = self.requested if kind == "PIT_REQUEST" else self.pits
                ledger[scope, driver, fields["enteredUtc"]] += 1
        elif fields.get("view") and fields.get("eventUtc"):
            key = (scope, fields["view"], fields["eventUtc"])
            drivers = frozenset(s for s in fields.get("drivers", "").split(",") if s.isdigit())
            if kind == "CAMERA_SUBMITTED" and driver:
                self.cameras[key, drivers].add(driver)
            elif drivers:
                ledger = self.detected if kind == "VIEW_DETECTED" else self.submitted
                ledger.add((key, drivers))

    def ready_summary(self):
        if not self.readiness:
            return None
        rows = defaultdict(Counter)
        for key, (state,height) in self.readiness.items():
            for group in ("all", key[-1]):
                row = rows[group]
                row[state] += 1
                if state == "MOVING" and height == "270":
                    row["moving270"] += 1
                if state != "VISIBLE":
                    row["requested"] += 1
        for row in rows.values():
            denominator = row["requested"]
            row["movingPercent"] = round(100*row["MOVING"]/denominator, 2) if denominator else None
        return {"groups": dict(rows), "groupOrder": "route/protected/live/remote",
                "unit": "driver per detected event, excluding already visible drivers"}

    def summary(self):
        by_view = defaultdict(Counter)
        for key, drivers in self.detected:
            view = key[1]
            row = by_view[view]
            row["detected"] += 1
            # Older logs only give one camera ID here. A shared driver can
            # supply partial evidence, never proof of a complete pair.
            if view in self.paired and len(drivers) < 2:
                row["missingOpponent"] += 1
            elif (key, drivers) in self.submitted:
                row["submittedTogether"] += 1
            elif drivers.intersection(self.cameras.get((key, drivers), ())) or (
                    drivers.intersection(self.cameras.get((key, frozenset()), ()))):
                row["individualOnly"] += 1
            else:
                row["noSubmissionEvidence"] += 1
        if not (by_view or self.requested or self.pits or self.fields or self.held or self.preflight):
            return None
        return {
            "views": {k: dict(v) for k, v in sorted(by_view.items())},
            "rawPreflightErrors": len(self.preflight),
            "rawPitPreflightErrors": sum(self.open_actions[key] == "DIRECTOR_PIT_OPEN" for key in self.preflight),
            "pitRequests": sum(self.requested.values()),
            "requestedVisits": len(self.requested),
            "visitsWithSubmission": len(self.requested.keys() & self.pits.keys()),
            "duplicatePitSubmissions": sum(self.pits.values()) - len(self.pits),
            "peakReportedPitField": max(self.fields, default=None),
            "releasedCameraSamples": len(self.held),
            "submittedUnderTwoSeconds": sum(t < 2000 for t in self.held) if self.held else None,
            "scope": "SUBMITTED_WINDOWS_ONLY"
        }


def camera_runs(snapshots):
    # Only emit bounded numeric observations and known labels. No raw fields.
    results = []
    for (mode, route, secure, live, sender, _), rows in sorted(snapshots.items()):
        clocks = defaultdict(list)
        cold = defaultdict(list)
        totals = []
        delivery = defaultdict(list)
        first_bytes = defaultdict(list)
        dispatch = defaultdict(list)
        sides = defaultdict(list)
        sizes = defaultdict(list)
        qualifications = Counter()
        prerequisites = Counter()
        for row in rows:
            if not isinstance(row, dict):
                continue
            operation = row.get("controller")
            source = row.get("category")
            if operation not in ("PICKER", "DIRECTOR"):
                operation = "OTHER"
            if source not in ("PREPARED", "FRESH_NETWORK", "INSTALLED", "MOVING", "MULTIPLE_OR_REMOVAL"):
                source = "UNVERIFIED"
            lanes = row.get("laneConfirmationMs")
            if (not sender and route in ("PHONE", "TV") and operation != "OTHER" and
                    isinstance(lanes, list) and 2 <= len(lanes) <= 9 and
                    all(t is None or ms(t) for t in lanes)):
                sides[operation].append(lanes)
            reason = row.get("qualification")
            if reason in ("UNCONFIRMED","RECEIVER_UNVERIFIED","NO_MOTION_CLOCK","CONTINUITY_UNVERIFIED",
                          "PREPARED_BODY_UNVERIFIED","METADATA_ONLY_UNVERIFIED","COLD_UNVERIFIED",
                          "NETWORK_BODY_UNVERIFIED","VERIFIED"):
                qualifications[reason] += 1
            prereqs = row.get("prerequisites")
            if prereqs in ("CACHE_BEFORE_CHOICE","CACHE_AFTER_CHOICE","CACHE_TIME_UNKNOWN",
                           "JOINED","READ_REQUIRED","UNVERIFIED"):
                prerequisites[prereqs] += 1
            history = row.get("history")
            if history not in ("REFETCH", "UNSEEN_IN_EPOCH"):
                history = "UNKNOWN"
            new_body = history == "UNSEEN_IN_EPOCH"
            cold_origin = (new_body and row.get("coldCamera") is True and row.get("missing") == "MASTER"
                           and type(row.get("prepMs")) is int and row["prepMs"] == 0)
            ok = (not sender and row.get("verified") is True and row.get("steady") is True and
                  (mode not in ("COLD", "METADATA") or new_body) and
                  (mode != "PREPARED" or source == "PREPARED") and
                  (mode != "METADATA" or (source == "FRESH_NETWORK" and
                                           prereqs == "CACHE_BEFORE_CHOICE")) and
                  (mode != "COLD" or (source == "FRESH_NETWORK" and cold_origin)))
            duration = row.get("motionMs") if ok else None
            total = row.get("withPreparationMs") if ms(duration) else None
            clocks[operation + "/" + source].append((duration, ok, None))
            count = row.get("feedCount")
            if type(count) is int and 1 <= count <= 10:
                sizes[f"{operation}/{source}/{count}"].append((duration, ok, None))
            # Build 183+ proves first use in this media epoch independently
            # of a post-Apply request. Preserve legacy reports separately.
            if source == "FRESH_NETWORK" and not sender:
                supply = row.get("missing")
                if supply not in ("MASTER", "PLAYLIST", "INIT", "VIDEO"):
                    supply = "UNKNOWN"
                kind = ("COLD" if cold_origin else supply)
                key = "/".join((operation, history, kind))
                delivery[key].append((duration, ok, None))
                first_bytes[key].append((row.get("firstByteMs"), False, None))
                dispatch[key].append((row.get("readMs"), False, None))
            if (source == "FRESH_NETWORK" and cold_origin and not sender and
                    operation in ("PICKER", "DIRECTOR")):
                cold[operation].append((duration, ok, None))
            totals.append((total if ms(total) and total >= duration else None, ok, None))
        results.append(dict(mode=mode, route=route, secure=secure, live=live, senderOnly=sender,
                            attempts=len(rows), qualifiedWithPreparation=cohort(totals),
                            qualifications=dict(qualifications), prerequisiteEvidence=dict(prerequisites),
                            firstUseByController={k: dict(choiceToMotion=cohort(v),
                                choiceToRead=cohort(dispatch[k]), choiceToFirstByte=cohort(first_bytes[k]))
                                for k, v in sorted(delivery.items())},
                            multiCameraObservations={k: dict(edits=len(groups),
                                requested=sum(map(len, groups)),
                                missing=sum(t is None for group in groups for t in group),
                                lastSideMs=[None if None in group else max(group) for group in groups])
                                for k, groups in sorted(sides.items())},
                            coldByController={k: cohort(v) for k, v in sorted(cold.items())},
                            byFeedCount={k: cohort(v) for k, v in sorted(sizes.items())},
                            qualifiedBySource={k: cohort(v) for k, v in sorted(clocks.items())}))
    return results


def natural_receiver_receipt(payload):
    row = json.loads(payload)
    if not isinstance(row, dict):
        raise ValueError("invalid receiver receipt")
    keys = ("request", "epoch", "revision", "detectedNs", "senderDispatchNs", "senderReceiptNs")
    if any(type(row.get(key)) is not int or not (0 if key == "epoch" else 1) <= row[key] <= 2**63 - 1
           for key in keys):
        raise ValueError("invalid receiver coordinates")
    if (row.get("route") not in ("GRANDVISOR_CAST", "GOOGLE_CAST")
            or row.get("evidence") != "RECEIVER_MOTION_UPPER_BOUND"
            or not row["detectedNs"] <= row["senderDispatchNs"] < row["senderReceiptNs"]):
        raise ValueError("invalid receiver route or clock")
    drivers = row.get("drivers")
    if not isinstance(drivers, str) or not re.fullmatch(r"[0-9]{1,3}(?:,[0-9]{1,3}){0,9}", drivers):
        raise ValueError("invalid receiver drivers")
    driver_list = drivers.split(",")
    if len(set(driver_list)) != len(driver_list):
        raise ValueError("duplicate receiver driver")
    result = {**{key: row[key] for key in keys}, "route": row["route"], "drivers": sorted(driver_list),
              "upperBoundNs": row["senderReceiptNs"] - row["detectedNs"],
              "evidence": "RECEIVER_MOTION_UPPER_BOUND"}
    reads, video = row.get("originReads"), row.get("videoRead")
    if row["route"] != "GRANDVISOR_CAST" or not isinstance(reads, list) or len(reads) != len(driver_list):
        return result
    video_fields = ("requestId", "bytes", "completedMs")
    if not isinstance(video, dict) or any(type(video.get(key)) is not int or not
            (0 if key == "completedMs" else 1) <= video[key] <= 2**63 - 1 for key in video_fields):
        return result
    fields = ("outputVersion", "lane", "requestId", "bytes", "beginNs", "endNs")
    for read in reads:
        if (not isinstance(read, dict) or any(type(read.get(key)) is not int or not
                (0 if key == "lane" else 1) <= read[key] <= 2**63 - 1 for key in fields)
                or read["lane"] >= 10 or read.get("protocol") not in ("DASH", "HLS")
                or not row["detectedNs"] <= read["beginNs"] <= read["endNs"] <= row["senderDispatchNs"]):
            return result
    if (len({read["lane"] for read in reads}) != len(reads)
            or len({read["requestId"] for read in reads}) != len(reads)
            or len({read["outputVersion"] for read in reads}) != 1):
        return result
    result["videoRead"] = {key: video[key] for key in video_fields}
    result["originReads"] = [{key: read[key] for key in (*fields, "protocol")} for read in reads]
    return result


def report(source):
    suites = {}
    snapshots = {}
    receiver = {}
    natural_receiver = {}
    conflicting_receiver = set()
    capture_id = None
    stages = Counter()
    read_failures = set()
    prebuild = Counter()
    prebuild_samples = deque(maxlen=32)
    director = DirectorCoverage()
    groups = defaultdict(list)
    counts = Counter()
    trials = Counter()
    modes = defaultdict(Counter)
    verified_choices = defaultdict(list)
    cold_exclusions = defaultdict(Counter)
    catch_up = Counter()
    recovery = defaultdict(Counter)
    prior = Counter()
    flags = set()
    span_fields = ("drops", "outputBreaks", "underruns", "audioErrors", "videoEvents",
                   "audioEvents", "betweenDrops", "betweenBreaks", "betweenUnderruns",
                   "unknown", "bufferingSamples", "decoderMismatchSamples", "notPlayingSamples",
                   "inaudibleSamples")
    context = False
    ended = defaultdict(list)
    interrupted = Counter()
    director_origins = defaultdict(lambda: defaultdict(Counter))
    for line in source:
        # Rotated files can repeat the previous file's observations.
        if line.startswith("=== PITWALL_CAPTURE "):
            context = False
            capture = re.match(r"=== PITWALL_CAPTURE id=([0-9]+-[0-9]+)\b", line)
            capture_id = capture[1] if capture else None
        elif line.startswith("=== END CONTEXT"):
            context = False
        elif line.startswith("=== CONTEXT FROM PRIOR SEGMENTS"):
            context = True
        if line.startswith("A7_SUITE "):
            try:
                data=json.loads(line.split(" ",1)[1])
                state=data["state"]
                route=data["route"]
                phases=("COLD","RANGE","METADATA","PREPARED","INDEXED","ORDINARY","GRID","MANUAL","DIRECTOR")
                if (route not in ("PHONE","TV","GOOGLE","GRANDVISOR") or type(data["id"]) is not int or
                        state not in ("RUNNING","FINISHED","CANCELLED","CLEANUP_PENDING","ERROR","STOPPED") or
                        any(type(data[k]) is not bool for k in ("secure","remote","live")) or
                        not isinstance(data["steps"],list) or len(data["steps"])!=len(phases) or
                        any(type(data[k]) is not int or data[k]<0 for k in ("interruptions","sampleWarnings"))):
                    raise ValueError
                statuses={}
                for expected, step in zip(phases,data["steps"]):
                    if step["step"]!=expected or step["status"] not in (
                            "RUNNING","NOT_RUN","OBSERVED","PARTIAL","NO_SAMPLE","INTERRUPTED","OFFER_ONLY","UNAVAILABLE"):
                        raise ValueError
                    statuses[expected]=step["status"]
                key=(data["id"],route,data["secure"],data["remote"],data["live"])
                done=sum(v not in ("NOT_RUN","RUNNING") for v in statuses.values())
                if key not in suites or (suites[key]["state"]=="RUNNING" and done>=suites[key]["ended"]):
                    stop_reason = data.get("stopReason")
                    if stop_reason not in (
                            "RECORDING_CHANGED","PLAYBACK_OWNER_CHANGED","PLAYBACK_CHANGED","NETWORK_CHANGED",
                            "ANOTHER_TEST_STARTED","EXTRA_VIDEO_DECODER","CONTINUITY_BREAK",
                            "PLAYBACK_DID_NOT_SETTLE","LAYOUT_CLEANUP","USER_CANCELLED","OBSERVATION_ENDED",
                            "DIAGNOSTIC_ERROR"):
                        stop_reason = None
                    missing = [phase for phase, status in statuses.items() if status not in ("OBSERVED", "OFFER_ONLY")]
                    surface = data.get("surface")
                    suites[key]=dict(state=state,ended=done,steps=statuses,route=route,
                        surface=surface if surface in ("MOBILE","TV") else "UNKNOWN", missing=missing,
                        complete=state=="FINISHED" and not missing,
                        secure=key[2],remote=key[3],live=key[4],interruptions=data["interruptions"],
                        sampleWarnings=data["sampleWarnings"],stopReason=stop_reason)
            except (KeyError, ValueError, TypeError):
                counts["malformedSuite"]+=1
            continue
        if line.startswith("A7_EXPERIMENT "):
            try:
                run = json.loads(line.split(" ", 1)[1])
                picks = run["picks"]
                mode, route = run["mode"], run["route"]
                if (mode not in ("PREPARED","METADATA","OBSERVE","INDEXED","PRODUCTION","COLD") or
                        route not in ("PHONE","TV","GRANDVISOR","GOOGLE") or type(run["run"]) is not int or
                        any(type(run[k]) is not bool for k in ("live","secure","remote")) or
                        not isinstance(picks,list) or len(picks)>30):
                    raise ValueError
                if run.get("ownerProbe") is not None:
                    if mode != "OBSERVE" or run["ownerProbe"] not in ("COLD","METADATA","ORDINARY"):
                        raise ValueError
                    mode = "OWNER_" + run["ownerProbe"]
                sender = run["remote"] or route in ("GRANDVISOR","GOOGLE")
                key = (mode, route, run["secure"], run["live"], sender, run["run"])
                if len(picks) >= len(snapshots.get(key,())):
                    snapshots[key] = picks
                    if sender and type(run.get("receiverLayouts")) is int and run["receiverLayouts"] >= 0:
                        last = run.get("lastReceiverMs")
                        receiver[key] = dict(mode=mode, route=route, live=run["live"], secure=run["secure"],
                                             layouts=run["receiverLayouts"], lastSendToMotionMs=last if ms(last) else None)
            except (KeyError, ValueError, TypeError):
                counts["malformedExperiment"] += 1
            continue
        if context:
            continue
        marker = "A12_NATURAL_RECEIVER "
        if marker in line:
            try:
                receipt = natural_receiver_receipt(line.partition(marker)[2])
                key = (capture_id, receipt["route"], receipt["epoch"], receipt["request"])
                if key not in conflicting_receiver:
                    previous = natural_receiver.get(key)
                    if previous is None:
                        natural_receiver[key] = receipt
                    elif previous != receipt:
                        del natural_receiver[key]
                        conflicting_receiver.add(key)
                        counts["conflictingNaturalReceiverReceipts"] += 1
            except (ValueError, RecursionError):
                counts["malformedNaturalReceiverReceipts"] += 1
            continue
        for name, marker in (
                ("dispatch", "A7_DISPATCH trace="), ("headers", "A7_HEADERS driver="),
                ("layoutPrepared", "A7_LAYOUT result=PREPARED"), ("layoutUsed", "A7_LAYOUT result=REUSED"),
                ("rangeAttempt", "A7_TRANSPORT arm=Range "), ("rangeVerified", "result=RANGE_VERIFIED "),
                ("controlAttempt", "A7_TRANSPORT arm=GET "), ("controlVerified", "result=FULL_VERIFIED ")):
            if marker in line:
                stages[name] += 1
        if "A7_PREBUILD " in line:
            fields = dict(re.findall(r"\b(\w+)=(\w+)",line.split("A7_PREBUILD ",1)[1]))
            result = fields.get("result")
            timing = "precomputeUs" if result == "STAGED" else "bindUs"
            if result in ("STAGED","ADOPTED","MISS"):
                try:
                    sequence = int(fields["sequence"])
                    feeds = int(fields["feeds"])
                    elapsed = int(fields[timing])
                    if not (0 < sequence <= 2_147_483_647 and 2 <= feeds <= 10 and 0 <= elapsed <= 100_000_000):
                        raise ValueError
                    sample = dict(result=result,sequence=sequence,feeds=feeds)
                    sample[timing] = elapsed
                    if result == "STAGED":
                        rows = int(fields["rows"])
                        if not 1 <= rows <= 96:
                            raise ValueError
                        sample["rows"] = rows
                    if result == "MISS" and fields.get("reason") in ("EMPTY","WINDOW","SHAPE","OWNER","BIND","RETIRED"):
                        sample["reason"] = fields["reason"]
                    prebuild[result] += 1
                    prebuild_samples.append(sample)
                except (ValueError,KeyError):
                    counts["malformedPrebuild"] += 1
            elif fields.get("retirement") == "UNCONFIRMED":
                prebuild["UNCONFIRMED_RETIREMENT"] += 1
        if "A11_READ_FAILURE " in line or "A7_OVERLAP " in line:
            identity = re.search(r"\bfailureId=([1-9]\d{0,18})\b", line)
            if identity:
                stages["failureReports"] += 1
                read_failures.add(identity[1])
                stages["distinctFailureCauses"] = len(read_failures)
        if "A11_LANE " in line:
            status = re.search(r"\baction=(DETECTED|WAITING|JOINED|GRANTED|RESIDENT|FAILED|TIMEOUT|CANCELLED|RETURNED|RETRY_ELIGIBLE|SCHEDULED|SUBMITTED|MOVING|LOST|RELEASED|CUTOFF)\b", line)
            if status:
                stages["lane" + status[1].title()] += 1
        if "A11_RECEIVER_SAMPLE " in line:
            stages["receiverDrawIntervals"] += 1
            if " audioEvidence=CONFIGURATION_ONLY " in line:
                stages["receiverAudioConfigurationOnly"] += 1
            if re.search(r"\b(?:(?:drops|underruns)=[1-9]\d*|sameDecoder=false|audioEnabled=false)\b", line):
                stages["receiverDrawWarnings"] += 1
        if "A11_PAIRED_CAMERA_REPLACEMENT " in line:
            audio = re.search(r"\baudioHealthy=(true|false|null)\b", line)
            if audio:
                stages[{"true": "pairedCameraAudioStable", "false": "pairedCameraAudioCounterChange",
                        "null": "pairedCameraAudioUnmeasured"}[audio[1]]] += 1
        if "A11_BAKED_INTERVAL " in line:
            for field, label in (("producerDecodersAtReceipt", "bakedProducerDecoderCount"),
                                 ("receiverDecoders", "bakedReceiverDecoderCount")):
                stages[label + ("Observed" if re.search(rf"\b{field}=\d+\b", line) else "Unknown")] += 1
        if re.search(r"\bCAST_SCENE_EARLY_RETRY route=GOOGLE revision=[1-9]\d{0,18}(?:\s|$)", line):
            stages["googleSceneEarlyRetries"] += 1
        if "A11_WORKER " in line:
            status = re.search(r"\bstate=(WAITING|GRANTED|DEFERRED|DUPLICATE|FAILED|CANCELLED|TIMEOUT|RETURNED)\b", line)
            if status:
                stages["worker" + status[1].title()] += 1
        if "A11_PUBLISHED " in line and re.search(r"\bstage=[1-9]\d*\b", line):
            stages["prebuiltPublished"] += 1
        if "A11_SUBMISSION " in line:
            receipt = re.search(r"trace=(\d+) cutUs=(\d+) epoch=(\d+|null) outcome=(\w+)", line)
            if receipt:
                mode = "ordinary" if receipt[3] == "null" else "progressive"
                stages[mode + "Submitted"] += 1
                staged = re.search(r"\bstage=[1-9]\d*\b", line)
                if staged:
                    stages["prebuiltSubmitted"] += 1
                if receipt[4] == "MOVING_REQUESTED_ATLAS":
                    if staged:
                        stages["prebuiltMovingAtlas"] += 1
                    stages[mode + "MovingAtlas"] += 1
        if "A11_CUTOFF " in line:
            stages["eventTruncated"] += 1
        if "A7_CUT group=" in line:
            if "progressive=true " in line:
                stages["progressiveArmed"] += 1
            elif "progressive=false " in line:
                stages["ordinaryArmed"] += 1
        if "A7_PROGRESSIVE_PROBE " in line and "admitted=true " in line:
            stages["progressiveAdmitted"] += 1
        if "A7_DISPATCH stage=" in line:
            if "dispatchMs=" in line:
                stages["dispatch"]+=1
                if re.search(r"\bparent=-1(?:\s|$)", line):
                    stages["prerequisitesDispatch"] += 1
                for stage in ("CHOICE","DETECTION","APPLY"):
                    if "stage="+stage+" " in line:
                        stages["requestAt"+stage.title()]+=1
            if "result=PREREQUISITES_IN_FLIGHT" in line:
                stages["reusedActivePrerequisites"] += 1
            elif "result=IN_FLIGHT" in line:
                stages["reusedActiveRequest"]+=1
        if "CAMERA_EARLY_INPUT " in line and "parallelInit=true" in line:
            stages["initOverlap"]+=1
        if "CAMERA_CACHE_RESIDENT " in line and "handoff=true" in line:
            stages["handoffLease"]+=1
        if "A7_ASSEMBLY " in line:
            stages["firstAssembly"] += 1
            if re.search(r"\bincumbentRows=[1-9]\d*\b", line):
                stages["existingRowsRewrittenEarly"] += 1
        if "CAMERA_CACHE_RESIDENT " in line and "rolling=true" in line:
            stages["rollingStore"] += 1
        if "A7_DISPATCH " in line and ("fallback=" in line or "declined=" in line):
            stages["dispatchFallback"] += 1

        if "GrandVisorDirector:" in line or line.startswith("DIRECTOR_") or (
                "SELECTION_BEGIN " in line or "SELECTION_ERROR " in line):
            director.observe(line)
        if "DIRECTOR_EVENT_COVERAGE " in line:
            fields = dict(re.findall(r"\b(\w+)=([\w,]+)", line.split("DIRECTOR_EVENT_COVERAGE ",1)[1]))
            route = "/".join(fields.get(k, "UNKNOWN") for k in ("route", "protected", "live"))
            view = fields.get("view")
            initial = fields.get("firstTogetherMs", "")
            origin = {"true": "INJECTED", "false": "NATURAL"}.get(fields.get("injected"), "UNKNOWN")
            if not view or not (initial.isdigit() or initial == "null"):
                counts["malformedDirectorWindows"] += 1
            elif fields.get("reason") != "ENDED":
                interrupted[route] += 1
                director_origins[route][origin]["interrupted"] += 1
            else:
                ended[route, view].append(int(initial) if initial.isdigit() else None)
                director_origins[route][origin]["ended"] += 1
                if initial.isdigit():
                    director_origins[route][origin]["shownTogether"] += 1
        if "A7_PRIOR group=" in line:
            stage = re.search(r"\bstage=([A-Z_]+)", line)
            prior[stage[1] if stage and stage[1] in {
                "REQUESTED", "INELIGIBLE", "MISS", "DEADLINE", "INDEXED", "TIMEOUT"
            } else "OTHER"] += 1
        if "A7_CATCH_UP stage=" in line:
            # Stage receipts describe decoder work. They cannot establish
            # network origin, continuity, physical presentation or latency.
            fields = dict(re.findall(r"(\w+)=([^\s]*)", line.split("A7_CATCH_UP ", 1)[1]))
            origin = fields.get("edit", "LEGACY")
            stage = fields.get("stage")
            if origin in {"COMPARISON", "MANUAL", "DIRECTOR", "LEGACY"} and stage in {
                "ARMED", "PREPARED", "COMMITTED", "DECODED", "EARLY_SWAP", "NORMAL_SWAP",
                "QUEUE_REPLACED", "QUEUE_RETAINED", "QUEUE_FORMAT_STAGED",
                "RESERVE_CONTROL", "RESERVE_FORMAT_STAGED",
                "RUST_REJECT", "PREPARE_DECLINED", "PREVIOUS_PARENT_UNAVAILABLE",
                "NO_RETAINED_PREVIOUS", "BURST_HEADROOM", "INVALID_PRELUDE", "UNSUPPORTED_GOP",
            }:
                stats = recovery[origin]
                stats[stage] += 1
                if stage == "RESERVE_CONTROL":
                    stats[{"-2": "outputFormatChanged", "-3": "outputBuffersChanged"}.get(
                        fields.get("code"), "unknownControl")] += 1
                if stage == "PREPARED":
                    for key in ("trailN", "depYes", "depNo", "depUnknown", "depReserved", "skippedDepYes"):
                        if re.fullmatch(r"[0-9]{1,2}", fields.get(key, "")):
                            stats[key] += int(fields[key])
                elif stage == "COMMITTED" and re.fullmatch(r"[0-9]{1,2}", fields.get("skipped", "")):
                    stats["hiddenSkippedAtCommit"] += int(fields["skipped"])
        if "A7_CATCH_RESULT id=" in line:
            fields = dict(re.findall(r"(\w+)=([^\s]+)", line.split("A7_CATCH_RESULT ", 1)[1]))
            mode = fields.get("mode")
            fresh = fields.get("category") == "FRESH_NETWORK"
            if mode == "COLD" or (mode in ("INDEXED", "PRODUCTION") and fresh):
                output = ("SENDER" if fields.get("senderOnly") == "true" else
                          "TV" if fields.get("screen") == "TV" else "PHONE")
                try:
                    duration = float(fields.get("fromChoiceMs", "nan"))
                except ValueError:
                    duration = None
                # COLD names the test, not the result. A fresh video request
                # may have used prepared headers. Older raw result lines omit
                # coldCamera entirely. Their A7_EXPERIMENT checkpoints provide
                # independent proof, never inferred from timing or a matching ID.
                if mode == "COLD":
                    if output != "SENDER" and (fields.get("senderOnly") != "false" or
                                               fields.get("screen") not in ("TV", "PHONE")):
                        output = "UNKNOWN"
                    cold = fields.get("coldCamera")
                    if not fresh or cold != "true" or output == "UNKNOWN":
                        reason = "NOT_COLD" if cold == "false" else "UNVERIFIED"
                        excluded = cold_exclusions[reason + "/" + output]
                        excluded["attempts"] += 1
                        excluded["unconfirmed"] += int(not ms(duration))
                        continue
                # Both threshold flags already require a continuous programme.
                # Use only the recorded flags for qualifying short edits.
                steady = (output != "SENDER" and ms(duration) and fields.get("steady") == "true" and
                          fields.get("freshUnder1000") == "true" and
                          (duration >= 700 or fields.get("under700") == "true"))
                verified_choices[mode + "/" + output].append((duration, steady, None))
        if "A7_CATCH_SUMMARY attempts=" in line:
            fields = dict(re.findall(r"(\w+)=(\d+)", line))
            mode = re.search(r"\bmode=(INDEXED|PRODUCTION|PREPARED|METADATA|COLD)\b", line)
            for key in ("attempts", "committed", "earlier", "fresh", "under700",
                        "under1000", "recoveredUnder1000"):
                if key in fields:
                    catch_up[key] += int(fields[key])
                    modes[mode[1] if mode else "LEGACY"][key] += int(fields[key])
        if "A7_SESSION reason=" in line:
            counts["sessionSamples"] += 1
            values = dict(re.findall(r"(\w+)=(\d+)", line))
            flags.update(k for k in span_fields + ("clockMissing","clockFaults","submittedOnly") if int(values.get(k, 0)) > 0)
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
            a7 = result.get("a7") or {}
            if a7.get("senderOnly") is True or (result.get("a6") or {}).get("route") == "SENDER_ONLY":
                counts["senderOnlySelections"] += 1
                continue
            elapsed = a7.get("confirmedMs") if result.get("outcome") == "MOVING_REQUESTED_ATLAS" else None
            continuity = a7.get("continuityObserved") is True
            boundary = next((b for b in timing.get("boundaries",[]) if b.get("stage") == "INTENT"), {})
            entry = (elapsed, continuity, boundary.get("minimumWaitMs"))
            installed = intent.get("incomingAlreadyInstalled")
            origin = (result.get("input") or {}).get("source") or ""
            # A fast close or an installed reveal is not a new camera. Keep
            # batch latencies separate and never infer a network receipt here.
            if origin.startswith("DIRECTOR_") and type(n) is int and n >= 0:
                if n == 0:
                    groups["directorNoIncoming"].append((elapsed, continuity, None))
                elif type(installed) is int and 0 <= installed <= n:
                    if installed == n:
                        groups["directorInstalled"].append((elapsed, continuity, None))
                    elif installed > 0:
                        groups["directorMixedBatch"].append(entry)
                    else:
                        groups["directorAbsent" if n == 1 else "directorAbsentBatch"].append(entry)
                else:
                    counts["directorUnknownMembership"] += 1
            if n != 1:
                counts["batch" if isinstance(n, int) and n > 1 else "zeroOrUnknownIncoming"] += 1
                continue
            if installed == 1:
                # Visibility-only changes need no additional coded entry.
                groups["installed"].append((elapsed, continuity, None))
            elif installed == 0:
                groups["absent"].append(entry)
                if a7.get("category") == "FRESH_NETWORK":
                    groups["verifiedNetwork"].append(entry)
                    # Older exports have no metadata summary. Use only the recorded
                    # Apply-time observation, never infer a hit from a short read.
                    missing = (timing.get("verifiedReadinessAtActivation") or {}).get("incomingSupply")
                    stage = missing[0] if isinstance(missing, list) and len(missing) == 1 else None
                    if stage in ("MASTER", "PLAYLIST", "INIT", "VIDEO"):
                        groups["networkMissing" + stage.title()].append(entry)
            else:
                counts["unknownMembership"] += 1
            if origin.startswith("DIRECTOR_"):
                groups["director"].append(entry)
                if origin == "DIRECTOR_PIT_OPEN":
                    groups["pit"].append(entry)
            elif origin == "ANDROID_POINTER_DISPATCH":
                groups["manualTouch"].append(entry)
        except (ValueError, AttributeError, TypeError):
            counts["malformed"] += 1
    # End-of-event observations include already visible windows even when
    # no separate camera submission was requested by that particular view.
    together = defaultdict(dict)
    for (route, view), samples in sorted(ended.items()):
        shown = [v for v in samples if v is not None]
        together[route][view] = dict(ended=len(samples), shownTogether=len(shown),
                                     firstTogetherMedianMs=median(shown) if shown else None)
    return {"groups": {k: cohort(v) for k, v in sorted(groups.items())},
            "experiments": camera_runs(snapshots) or None,
            "automaticSuites": list(suites.values()) or None,
            "directorEndedEvents": dict(together) or None,
            "directorInterruptedEvents": dict(interrupted) or None,
            "directorEventsByOrigin": director_origins or None,
            "previousKeyframe": dict(catch_up) or None,
            "deliveryLogCounts": dict(stages) or None,
            "prebuiltCuts": dict(counts=dict(prebuild),recent=list(prebuild_samples)) if prebuild else None,
            "receiverLayoutOnly": [receiver[k] for k in sorted(receiver)] or None,
            "naturalDirectorReceiver": sorted(natural_receiver.values(),
                key=lambda row: (row["detectedNs"], row["route"], row["request"])) or None,
            "priorStages": dict(prior) or None,
            "trialsByMode": {k: dict(v) for k, v in modes.items()} or None,
            "freshChoiceToMotionMs": {k: cohort(v) for k, v in verified_choices.items()} or None,
            "coldTrialExclusions": {k: dict(v) for k, v in sorted(cold_exclusions.items())} or None,
            "decoderStagesByEdit": {k: dict(v) for k, v in recovery.items()} or None,
            "directorCoverage": director.summary(),
            "movingAtDetection": director.ready_summary(),
            "otherRecords": dict(counts), "phoneCheck": dict(trials) or None,
            "observedSessionFlags": sorted(flags) if counts["sessionSamples"] else None}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("files", nargs="+", type=Path)
    print(json.dumps(report(lines(parser.parse_args().files)),indent=2))
