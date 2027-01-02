"""Cross-check structured A12 ZIPs. Physical review and owner evidence remain separate."""
import argparse
from hashlib import sha256
import json
import re
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median
from zipfile import BadZipFile, ZipFile

from a11_qualification import CELLS
from a12_pairs import DIMENSIONS, inspect_live_clock, matched, matched_controllers, verified_phase

EXPERIMENTS = tuple(f"E{i}" for i in range(1, 7))
CEILING = 700_000_000
LIMITS = {"MOVING": 100_000_000, "PREPARED": 300_000_000}
FAILURES = {"FAIL", "TIMEOUT", "TIMED_OUT", "WRONG_CAMERA", "ABANDONED", "PLAYBACK_ERROR", "MOTION_TIMEOUT"}
INVESTIGATE = {
    "E1": "Check residency, native work, queue ownership and presentation",
    "E2": "Check first usable range, consumption before EOF and expiry",
    "E3": "Verify fresh offer, licence, metadata dependencies and repeated opens",
    "E4": "Compare matched eligibility, admission and publication waits",
    "E5": "Compare retained reads, reconstruction and geometry by feed count",
    "E6": "Compare realised phase, earliest feasible entry and renderer frontier",
}


def ns(n):
    return type(n) is int and 0 <= n < 2**63


def distribution(values):
    t = sorted(values)
    if not t:
        return {"n": 0}
    return dict(n=len(t), best=min(t), median=median(t), p95=t[(95*len(t)-1)//100],
                p99=t[(99*len(t)-1)//100], maximum=max(t),
                below100=sum(v < 100_000_000 for v in t), below300=sum(v < 300_000_000 for v in t),
                below700=sum(v < CEILING for v in t), from700=sum(CEILING <= v < 10**9 for v in t),
                atLeast1000=sum(v >= 10**9 for v in t))


def timeline(start, end, reads):
    """Sweep half-open intervals. Concurrency indicates activity, not causation."""
    edges = defaultdict(list)
    edges[start], edges[end] = [], []
    for index, read in enumerate(reads):
        a, b = read.get("beginNs"), read.get("endNs")
        if not ns(a) or not ns(b) or max(a, start) >= min(b, end):
            continue
        edges[max(a, start)].append((index, True))
        edges[min(b, end)].append((index, False))
    spans, active, previous = [], set(), start
    for edge in sorted(edges):
        if previous < edge:
            spans.append(dict(fromNs=previous-start, toNs=edge-start, activeReads=sorted(active),
                              attribution="overlapping" if len(active) > 1 else "read" if active else "unattributed"))
        for index, opening in edges[edge]:
            (active.add if opening else active.discard)(index)
        previous = edge
    return spans


def exact(value, expected):
    return ns(value) and value == expected


def receiver_phase_sample(row, remote):
    sample = row.get("receiverPhaseSample")
    if remote is not True or not isinstance(sample, dict) or sample.get("scope") != "PAIRED_SUBMISSION_PROBE":
        return None
    fields = ("samplePositionMs", "sampleAgeMs", "roundTripMs", "lowerPositionMs", "upperPositionMs",
              "submissionUs", "frameEpoch")
    if not all(ns(sample.get(k)) for k in fields):
        return None
    position, age, rtt, lower, upper = (sample[k] for k in fields[:5])
    if (age > 250 or rtt > 250 or position > 604_800_000 or
            lower != max(0, position+age-1) or upper != position+age+rtt+1):
        return None
    result = {"scope": sample["scope"], **{k: sample[k] for k in fields}}
    index = sample.get("index")
    scopes = ("INDEXED_RECEIVER_CONTROLLER_INTERVAL", "INDEXED_RECEIVER_SUBMISSION_INTERVAL")
    if isinstance(index, dict) and index.get("scope") in scopes:
        indexed_fields = ("entryUs", "entryEndUs", "entryFrames", "phase")
        if all(ns(index.get(k)) for k in indexed_fields):
            start, end, frames, phase = (index[k] for k in indexed_fields)
            duration = end-start
            origin = index.get("controllerOriginMs", 0)
            if (ns(origin) and origin <= lower and 2 <= frames <= 512 and 0 < duration <= 512_000_000 and
                    start <= (lower-origin)*1000 <= (upper-origin)*1000 < end and
                    ((lower-origin)*1000-start)*frames//duration == phase ==
                    ((upper-origin)*1000-start)*frames//duration):
                submitted = sample["submissionUs"]
                if index["scope"] == scopes[0] or (start <= submitted < end and
                        (submitted-start)*frames//duration == phase):
                    result["index"] = {"scope": index["scope"], **{k: index[k] for k in indexed_fields}}
                    if "controllerOriginMs" in index:
                        result["index"]["controllerOriginMs"] = origin
                    programme = index.get("programmeBaseMs")
                    if ns(programme) and 946684800000 <= programme <= 4102444800000:
                        result["index"]["programmeBaseMs"] = programme
    return result


def receiver_bound(row, report, same, remote):
    """A receiver interval is not a sender clock. Only compare sender timestamps."""
    receipt = report.get("receiver")
    if remote is not True or not same or not isinstance(receipt, dict):
        return None
    start, dispatch, returned = row.get("intentNs"), receipt.get("senderDispatchNs"), receipt.get("senderReceiptNs")
    if (not exact(receipt.get("intent"), row["intent"]) or not exceeds(receipt, "layoutRevision")
            or not all(map(ns, (start, dispatch, returned))) or not 0 < start <= dispatch <= returned):
        return None
    if "upperBoundNs" in row and not exact(row["upperBoundNs"], returned-start):
        return None
    return returned-start


def exceeds(obj, name, limit=0):
    value = obj.get(name)
    return ns(value) and value > limit


def acquisition(row, report, a7, same, remote):
    """Classify observed history independently of the requested experiment arm."""
    if (not same or remote or not exact(report.get("dropped"), 0) or "receiver" in report or
            row.get("evidence") == "INTENT_MISMATCH" or a7.get("senderOnly") is not False):
        return "UNKNOWN"
    category = a7.get("category")
    if category in ("MOVING", "INSTALLED"):
        return category
    intent = report.get("atIntent") or {}
    lane = intent.get("incomingLane", intent.get("visibleCount"))
    if intent.get("laneOrderMismatch") is True:
        return "UNKNOWN"
    if "incomingLane" in intent and exact(intent.get("incomingCount"), 1):
        if not ns(lane) or lane >= 10 or not exact(intent.get("incomingMask"), 1 << lane):
            return "UNKNOWN"
    reads = report.get("reads") or []
    if intent and not exact(intent.get("incomingCount"), 1):
        return "MULTIPLE_OR_REMOVAL"
    if intent and (not ns(lane) or lane == 0):
        return "UNKNOWN"
    # Older exports did not contain the lane map. A join on an unknown
    # lane prevents proof of cold delivery, even if A7 found a new body.
    incoming = [read for read in reads if lane is None or exact(read.get("lane"), lane)]
    video = [read for read in incoming if read.get("role") == "VIDEO"]
    if any(read.get("source") == "JOINED" for read in incoming):
        return "JOINED" if intent else "JOINED_LANE_UNKNOWN"
    def successful(read):
        return read.get("completed") is True and ns(read.get("bytes")) and read["bytes"] > 0
    if category == "PREPARED" and video and all(
            successful(read) and read.get("source") == "CACHE" for read in video):
        return "BODY_RESIDENT" if intent else "PREPARED"
    if any(read.get("source") == "CACHE" for read in video):
        return "BODY_REUSED" if intent else "REUSE_LANE_UNKNOWN"
    if category == "PREPARED" and not intent:
        return category
    if category != "FRESH_NETWORK":
        return "UNKNOWN"
    if a7.get("bodyHistory") == "REFETCH":
        return "REFETCH"
    prep = row.get("prepNs")
    if intent:
        roles = {read.get("role") for read in incoming if successful(read)
                 and ns(read.get("requestId")) and read["requestId"] > 0}
        if a7.get("bodyHistory") != "UNSEEN_IN_EPOCH" or "VIDEO" not in roles:
            return "UNKNOWN"
        missing = a7.get("missingAtApply")
        if (ns(prep) and prep == 0 and a7.get("coldCamera") is True and missing == "MASTER"
                and {"MASTER", "VIDEO_PLAYLIST", "INIT"} <= roles
                and all("source" not in read for read in incoming)):
            return "COLD"
        return {"VIDEO": "METADATA_AT_APPLY", "INIT": "PLAYLIST_AT_APPLY",
                "PLAYLIST": "MASTER_AT_APPLY"}.get(missing, "PREWORK" if ns(prep) and prep else "FRESH_BODY_ONLY")
    if ns(prep) and prep > 0:
        return "PREPARATION_BEFORE_INTENT"
    if (ns(prep) and prep == 0 and a7.get("coldCamera") is True and
            a7.get("bodyHistory") == "UNSEEN_IN_EPOCH"):
        return "UNSEEN_IN_EPOCH"
    return "NETWORK_HISTORY_UNPROVEN"


def video_stages(row, reads, start, end):
    """Use one completed incoming video read's monotonic transport marks."""
    report = row.get("report") or {}
    count = row.get("feedCount")
    if (row.get("operation") not in ("ADD", "DIRECTOR_REPLAY", "DIRECTOR_NATURAL") or
            not ns(count) or not 2 <= count <= 10 or
            report.get("a7", {}).get("category") != "FRESH_NETWORK"):
        return {}
    intent = report.get("atIntent")
    if not isinstance(intent, dict) or intent.get("laneOrderMismatch") is True:
        return {}
    lane = intent.get("incomingLane", intent.get("visibleCount"))
    if (not exact(intent.get("incomingCount"), 1) or not ns(lane) or not 0 < lane < count or
            ("incomingLane" in intent and not exact(intent.get("incomingMask"), 1 << lane))):
        return {}
    arrivals = []
    for i, read in enumerate(reads):
        if (read.get("role") != "VIDEO" or not exact(read.get("lane"), lane) or "source" in read or
                read.get("completed") is not True or not exceeds(read, "requestId") or
                not exceeds(read, "bytes")):
            continue
        begin, finish = read.get("beginNs"), read.get("endNs")
        opened, sent, body = (read.get(name) for name in
                              ("requestOpenNs", "upstreamInvocationNs", "firstBodyDeliveredNs"))
        if (all(map(ns, (begin, finish, opened, sent, body))) and
                start <= begin <= opened <= sent <= body <= min(end, finish)):
            arrivals.append((body, i, begin, opened, sent, finish))
    if not arrivals:
        return {}
    body, i, begin, opened, sent, finish = min(arrivals)
    return dict(readIndex=i, requestId=reads[i]["requestId"], scope="EARLIEST_COMPLETED_INCOMING_READ",
                intentToReadNs=begin-start, readToOpenNs=opened-begin, openToInvocationNs=sent-opened,
                invocationToBodyNs=body-sent, bodyToEndpointNs=end-body,
                readCompletedAfterEndpoint=finish > end)


VIDEO_STAGE_KEYS = ("intentToReadNs", "readToOpenNs", "openToInvocationNs",
                    "invocationToBodyNs", "bodyToEndpointNs")


def deadline_breakdown(elapsed, limit, stages):
    """Describe measured spans without attributing causality to the longest span."""
    if elapsed is None or elapsed < limit:
        return None
    spans = {key: stages.get(key) for key in VIDEO_STAGE_KEYS}
    if not all(map(ns, spans.values())) or sum(spans.values()) != elapsed:
        return dict(status="INCOMPLETE_STAGE_TIMING")
    longest = max(spans.values())
    return dict(status="MEASURED", scope=stages["scope"], longestNs=longest,
                longestStages=[key for key, value in spans.items() if value == longest],
                deadlineOverrunNs=elapsed-limit)


def removed_windows_match(row, report):
    """Only credit an exact contraction on the observed output revision."""
    item = report.get("removal")
    if not isinstance(item, dict) or not exact(item.get("intent"), row.get("intent")):
        return False
    groups = [item.get(field) for field in ("before", "removed", "visible")] + [row.get("expectedRemovedIds")]
    if any(not isinstance(g, list) or not 1 <= len(g) <= 10 or
           not all(map(ns, g)) or len(set(g)) != len(g) for g in groups):
        return False
    before, removed, visible, expected = map(set, groups)
    return (removed == expected and not removed.intersection(visible) and before == removed | visible
            and exact(row.get("feedCount"), len(visible))
            and exact(item.get("atlasGeneration"), report.get("firstMovingAtlasGeneration"))
            and exact(item.get("firstNs"), report.get("firstMovingNs"))
            and exact(item.get("secondNs"), report.get("confirmedMovingNs")))


def complete_feeds(row, report, start, end):
    feeds = report.get("feeds")
    count = row.get("feedCount")
    epoch = report.get("firstMovingCodecEpoch")
    atlas = report.get("firstMovingAtlasGeneration")
    if (not isinstance(feeds, list) or not ns(count) or not 1 <= count <= 10 or
            len(feeds) != count or not ns(epoch) or not ns(atlas)):
        return False
    seen = set()
    for feed in feeds:
        if not isinstance(feed, dict):
            return False
        key = feed.get("source")
        first, second = feed.get("firstNs"), feed.get("secondNs")
        if (not isinstance(key, str) or not key.strip() or key == "REDACTED" or key in seen or
                not exact(feed.get("codecEpoch"), epoch) or not exact(feed.get("atlasGeneration"), atlas) or
                not ns(first) or not ns(second) or not start <= first < second <= end):
            return False
        seen.add(key)
    return True


def progressive_delivery(row, report, same, remote, secure=False, live=False):
    claim = row.get("progressiveDelivery")
    if claim not in ("CONSUMED_BEFORE_EOF", "CONSUMED_AFTER_EOF", "SAME_CLOCK_TICK"):
        return claim
    if remote or "receiver" in report or (report.get("a7") or {}).get("senderOnly") is not False:
        return "RECEIVER_CONSUMPTION_UNAVAILABLE"
    if secure:
        return "PROTECTED_PREFIX_UNAVAILABLE"
    if live:
        return "LIVE_PREFIX_UNAVAILABLE"
    if not same:
        return "INTENT_UNAVAILABLE"
    if not exact(report.get("dropped"), 0) or report.get("progressiveTruncated") is True:
        return "TRACE_TRUNCATED"
    token = report.get("submittedProgressiveReader")
    epoch = report.get("submittedProgressiveEpoch")
    queue = report.get("cameraQueue")
    group = queue.get("group") if isinstance(queue, dict) else None
    readers = report.get("progressiveReaders")
    if not (isinstance(token, str) and token and ns(epoch) and ns(group) and isinstance(readers, list)):
        return "SUBMITTED_READER_UNAVAILABLE"
    matches = [proof for proof in readers if isinstance(proof, dict) and proof.get("reader") == token
               and exact(proof.get("intent"), row["intent"]) and exact(proof.get("epoch"), epoch)
               and exact(proof.get("group"), group)]
    if len(matches) != 1:
        return "AMBIGUOUS_RETRY" if matches else "SUBMITTED_READER_UNAVAILABLE"
    proof = matches[0]
    ready, read, eof = (proof.get(key) for key in
                        ("firstUnitReadyMs", "firstUnitConsumedMs", "lastSourceByteMs"))
    if not (proof.get("parentVerified") is True and proof.get("status") == claim
            and all(ns(value) and value > 0 for value in (ready, read, eof)) and ready <= read):
        return "INVALID_PROGRESSIVE_EVIDENCE"
    measured = ("CONSUMED_BEFORE_EOF" if read < eof else
                "CONSUMED_AFTER_EOF" if read > eof else "SAME_CLOCK_TICK")
    return measured if measured == claim else "INVALID_PROGRESSIVE_EVIDENCE"


def paired_replacement(row, report, same, remote):
    receipt = report.get("pairedReplacement")
    start = row.get("intentNs")
    if (not same or not remote or not isinstance(receipt, dict) or not ns(start)
            or not exact(receipt.get("intent"), row["intent"]) or not exceeds(receipt, "revision")
            or not exceeds(receipt, "senderReceiptNs", start)):
        return None
    result = dict(status="RECEIVER_DRAW_PAIR", senderUpperNs=receipt["senderReceiptNs"]-start)
    if type(receipt.get("audioHealthy")) is bool:
        result["audioHealthy"] = receipt["audioHealthy"]
    read = receipt.get("videoRead")
    if isinstance(read, dict) and exceeds(read, "requestId") and exceeds(read, "bytes") and ns(read.get("completedMs")):
        result["videoRead"] = {key: read[key] for key in ("requestId", "bytes", "completedMs")}
        origin = receipt.get("originRead")
        if isinstance(origin, dict):
            lane, begin, end = (origin.get(key) for key in ("lane", "beginNs", "endNs"))
            if (exceeds(origin, "outputVersion") and exceeds(origin, "requestId") and exceeds(origin, "bytes")
                    and ns(lane) and lane < 10 and ns(begin) and ns(end)
                    and start <= begin <= end <= receipt["senderReceiptNs"]
                    and origin.get("protocol") in ("DASH", "HLS")):
                result["originRead"] = {key: origin[key] for key in
                                        ("outputVersion", "lane", "requestId", "bytes", "beginNs", "endNs", "protocol")}
    return result


def protected_rolling_submission(row, report, same, secure, remote):
    receipt = report.get("protectedRolling")
    if receipt is None:
        return None
    if not same or not secure or remote or not isinstance(receipt, dict):
        return {"status": "UNVERIFIED"}
    tap = report.get("tapMonotonicNs")
    first, second, pts, next_pts = (receipt.get(k) for k in ("firstNs", "secondNs", "firstPtsUs", "secondPtsUs"))
    audio = receipt.get("audio")
    if (receipt.get("scope") != "PROTECTED_ROLLING_SUBMISSION"
            or not exact(receipt.get("intent"), row["intent"]) or not exact(receipt.get("decoderCount"), 1)
            or not exceeds(receipt, "revision") or not ns(receipt.get("epoch"))
            or not all(map(ns, (tap, first, second, pts, next_pts)))
            or not 0 < tap <= first < second or not pts < next_pts
            or audio not in ("ADVANCING", "UNVERIFIED", "OWNER_CHANGED", "NOT_PLAYING", "DISRUPTION", "NO_PROGRESS")):
        return {"status": "UNVERIFIED"}
    result = dict(status="OBSERVED_SUBMISSION", elapsedNs=second-tap, audio=audio)
    source = receipt.get("sourceRead")
    if isinstance(source, dict) and exceeds(receipt, "outputVersion"):
        lane, began, finished = (source.get(k) for k in ("lane", "beginNs", "endNs"))
        protocol = source.get("protocol", "DASH")
        if (protocol in ("DASH", "HLS") and exact(source.get("outputVersion"), receipt["outputVersion"])
                and ns(lane) and 0 < lane < 10
                and exceeds(source, "requestId") and exceeds(source, "bytes")
                and ns(began) and ns(finished) and tap <= began <= finished <= first):
            evidence = {key: source[key] for key in ("outputVersion", "lane", "requestId", "bytes", "beginNs", "endNs")}
            if "protocol" in source:
                evidence["protocol"] = protocol
            result["sourceRead"] = evidence
            history = source.get("bodyHistory")
            result["bodyHistory"] = history if history in (
                "FIRST_OBSERVED_REQUEST", "PRIOR_OBSERVED_REQUEST") else "UNVERIFIED"
            result["acquisition"] = "PREREQUISITES_UNVERIFIED"
            keys = ("manifest", "initialization")
            if protocol == "HLS" and source.get("directMedia") is not True:
                keys = ("manifest", "playlist", "initialization")
            reads = [source.get(key) for key in keys]
            if all(isinstance(read, dict) and exceeds(read, "requestId") and exceeds(read, "bytes")
                   and ns(read.get("beginNs")) and ns(read.get("endNs"))
                   and tap <= read["beginNs"] <= read["endNs"] <= first for read in reads):
                ordered = all(a["endNs"] <= b["beginNs"] for a, b in zip(reads, reads[1:]))
                distinct = len({source["requestId"], *(read["requestId"] for read in reads)}) == len(reads) + 1
                if ordered and distinct and reads[-2]["endNs"] <= began:
                    result["acquisition"] = "NETWORK_PREREQUISITES_OBSERVED"
                    for key, read in zip(keys, reads):
                        evidence[key] = {field: read[field] for field in ("requestId", "bytes", "beginNs", "endNs")}
                    if protocol == "HLS":
                        evidence["directMedia"] = source.get("directMedia") is True
    return result


def cold_lane_submitted(row, report, read_history, tap, end):
    """Bind a fresh local body or consumed prefix to the accepted decoder submission."""
    queue, at_intent = report.get("cameraQueue"), report.get("atIntent")
    if not isinstance(queue, dict) or not isinstance(at_intent, dict):
        return False
    receipt = queue.get("submittedRead")
    lane, group = at_intent.get("incomingLane"), queue.get("group")
    milestones = [queue.get(key) for key in
                  ("armedFromTapNs", "submittedFromTapNs", "verifiedFromTapNs", "publishedFromTapNs")]
    if (not isinstance(receipt, dict) or not ns(lane) or not 0 < lane < 10 or not ns(group)
            or not exact(receipt.get("intent"), row["intent"])
            or not exact(receipt.get("group"), group) or not exact(receipt.get("lane"), lane)
            or not all(ns(value) for value in milestones)
            or milestones != sorted(milestones) or tap + milestones[-1] > end):
        return False
    request, size = receipt.get("requestId"), receipt.get("bytes")
    if not ns(request) or request == 0 or not ns(size) or size == 0:
        return False
    matches = [read for read in read_history if isinstance(read, dict) and exact(read.get("requestId"), request)]
    if len(matches) != 1:
        return False
    read = matches[0]
    start, finish = read.get("beginNs"), read.get("endNs")
    if (read.get("role") != "VIDEO" or read.get("completed") is not True or "source" in read
            or not exact(read.get("lane"), lane) or not exact(read.get("group"), group)
            or not ns(start) or not ns(finish) or not tap <= start <= finish):
        return False
    if receipt.get("prefix") is True:
        first_body = read.get("firstBodyDeliveredNs")
        return (ns(read.get("bytes")) and read["bytes"] > size and ns(first_body)
                and start <= first_body <= min(finish, tap + milestones[0])
                and progressive_delivery(row, report, True, False) == "CONSUMED_BEFORE_EOF")
    return (receipt.get("prefix", False) is False and exact(read.get("bytes"), size)
            and finish <= tap + milestones[0])


def assess(row, remote=False, *, secure=False, live=False, route=None):
    report = row.get("report") or {}
    a7 = report.get("a7") or {}
    start, tap = row.get("intentNs"), report.get("tapMonotonicNs")
    first, end = report.get("firstMovingNs"), report.get("confirmedMovingNs")
    pts, last = report.get("firstMovingCodecPtsUs"), report.get("confirmedMovingCodecPtsUs")
    intent = row.get("intent")
    same = (ns(intent) and intent > 0 and row.get("evidence") != "INTENT_MISMATCH" and
            all(ns(value) and value == intent for value in (report.get("intent"), a7.get("intent"))))
    category = a7.get("category")
    limit = CEILING if remote or "receiver" in report else LIMITS.get(category, CEILING)
    prep = row.get("prepNs")
    reasons, gaps = [], []
    receiver = report.get("receiver")
    if not isinstance(receiver, dict):
        receiver = {}
    upper = receiver_bound(row, report, same, remote)
    if remote and upper is None:
        gaps.append("RECEIVER_IDENTITY_OR_CLOCK")
    if type(remote) is not bool or ("remote" in row and row["remote"] is not remote) or (
            not remote and "receiver" in report):
        gaps.append("OWNER_MISMATCH")
        same = False
        upper = None
    local = receiver.get("receiverMotionNs")
    motion_valid = (upper is not None and ns(receiver.get("firstPtsUs")) and ns(receiver.get("nextPtsUs"))
                    and 0 < receiver["nextPtsUs"]-receiver["firstPtsUs"] <= 1_000_000
                    and ns(receiver.get("receiverFirstNs")) and ns(local)
                    and receiver["receiverFirstNs"] <= local
                    and local < receiver["senderReceiptNs"] - receiver["senderDispatchNs"] + 1_000_000)
    if remote and upper is not None and not motion_valid:
        gaps.append("RECEIVER_MOTION_PAIR")
    continuity = None
    if remote or receiver:
        continuity = dict(decoder="UNVERIFIED", audioSinkProgress="UNVERIFIED")
        if motion_valid:
            if (receiver.get("sameDecoder") is True and exact(receiver.get("videoDecoders"), 1)
                    and exact(receiver.get("drops"), 0)):
                continuity["decoder"] = "OBSERVED"
            if receiver.get("audioEvidence") == "CONFIGURATION_ONLY":
                continuity["audioSinkProgress"] = "CONFIGURATION_ONLY"
            elif receiver.get("audioEvidence") == "RECEIVER_SINK" and receiver.get("audioEnabled") is True:
                status = receiver.get("audioSinkProgress")
                if status in ("ADVANCING", "OWNER_CHANGED", "DISRUPTION", "NO_PROGRESS"):
                    continuity["audioSinkProgress"] = status
    if motion_valid and local >= limit:
        reasons.append("RECEIVER_DEADLINE")
    if upper is not None and (exceeds(receiver, "videoDecoders", 1) or exceeds(receiver, "underruns") or
                              exceeds(receiver, "drops") or receiver.get("sameDecoder") is False):
        reasons.append("CONTINUITY")
    if row.get("state") == "OPEN" and row.get("reason"):
        gaps.append(row["reason"])
    if row.get("state") in FAILURES or row.get("reason") in FAILURES or row.get("missed") is True:
        reasons.append(row.get("reason") or row.get("state") or "DEADLINE")
    if same and report.get("outcome") in ("TIMEOUT", "FAILED", "PLAYBACK_ERROR"):
        reasons.append(report["outcome"])
    pair = (same and not remote and "receiver" not in report and row.get("evidence") != "INTENT_MISMATCH" and
             a7.get("senderOnly") is False and report.get("clock") == "MONOTONIC" and
             report.get("outcome") == "MOVING_REQUESTED_ATLAS" and all(map(ns, (start, tap, first, end, pts, last))) and
             0 < start <= tap <= first < end and pts < last)
    proof = pair and report.get("frameEvidenceScope") == "EGL_COMPOSITOR_TIMESTAMP"
    submitted = pair and report.get("frameEvidenceScope") == "TEXTURE_VIEW_SWAP_SUBMISSION"
    submission = end-start if submitted else None
    if submitted:
        if submission >= limit or (category != "MOVING" and ns(prep) and submission+prep >= CEILING):
            reasons.append("DEADLINE")
        if "submissionNs" in row and not exact(row["submissionNs"], submission):
            gaps.append("SUBMISSION_MISMATCH")
    partial = (proof or submitted) and not complete_feeds(row, report, start, end)
    if partial:
        gaps.append("INCOMPLETE_FEEDS")
    if row.get("continuity") == "Fail":
        reasons.append("CONTINUITY")
    elapsed = end - start if proof else None
    inclusive = elapsed + prep if proof and ns(prep) and category != "MOVING" else None
    if submitted:
        gaps.append("SUBMISSION_ONLY")
    elif not proof:
        gaps.append("RECEIVER_PROOF" if remote else "DISPLAY_PAIR_OR_CLOCK")
    else:
        if elapsed >= limit:
            reasons.append("DEADLINE")
        if inclusive is not None and inclusive >= CEILING:
            reasons.append("INCLUSIVE_DEADLINE")
        if not exact(row.get("elapsedNs"), elapsed):
            gaps.append("DURATION_MISMATCH")
        if not ns(prep):
            gaps.append("PREPARATION")
        if exceeds(row, "requestedHeight") and exceeds(row, "actualHeight"):
            if row["requestedHeight"] != row["actualHeight"]:
                reasons.append("QUALITY_MISMATCH")
        else:
            gaps.append("QUALITY")
    if same and not remote and (any(exceeds(a7, k) for k in (
            "audioUnderruns", "audioErrors", "audioTrackEvents", "videoDecoderEvents")) or
            any(exceeds(a7, k, 1) for k in ("decoderCountAtStart", "decoderCountAtEnd"))):
        reasons.append("CONTINUITY")
    if (remote or not same or a7.get("continuityObserved") is not True or
            any(not exact(a7.get(k), 1) for k in ("decoderCountAtStart", "decoderCountAtEnd")) or
            any(not exact(a7.get(k), 0) for k in ("audioUnderruns", "audioErrors", "audioTrackEvents", "videoDecoderEvents"))):
        gaps.append("CONTINUITY")
    if not exact(report.get("dropped"), 0):
        gaps.append("TRUNCATED")
    if report.get("evicted") is True:
        gaps.append("TRACE_EVICTED")
    if report.get("progressiveTruncated") is True:
        gaps.append("PROGRESSIVE_TRUNCATED")
    reads = report.get("reads", [])
    history = acquisition(row, report, a7, same, remote)
    # An edit removing a window has no new body to acquire. Disappearance
    # is a distinct assertion and is not established by incumbent motion.
    if row.get("operation") == "REMOVE":
        history = "REMOVAL"
        if not proof or partial or not removed_windows_match(row, report):
            gaps.append("REMOVAL_VISIBILITY")
    elif history in ("COLD", "UNSEEN_IN_EPOCH") or row.get("arm") == "COLD":
        if (history != "COLD" or category != "FRESH_NETWORK" or a7.get("coldCamera") is not True or not exact(prep, 0) or
                a7.get("bodyHistory") != "UNSEEN_IN_EPOCH"):
            gaps.append("COLD_CONTAMINATION")
        # The receipt is emitted only after the authorized clear replay
        # producer's exact arm survives codec submission.
        if (remote or secure or live or not proof or partial or history != "COLD" or
                not cold_lane_submitted(row, report, reads, tap, end)):
            gaps.append("COLD_OWNER_CHAIN")
    if row.get("operation") != "REMOVE" and row.get("arm") == "RESIDENT":
        gaps.append("RESIDENCY_AT_ADOPTION")
    if row.get("operation") != "REMOVE" and row.get("arm") == "METADATA":
        gaps.append("METADATA_REUSE_AND_FRESH_BODY")
    if row.get("operation") == "DIRECTOR_NATURAL":
        signal = row.get("naturalSignal")
        drivers = signal.get("drivers") if isinstance(signal, dict) else None
        captured = report.get("naturalSignal")
        if (row.get("injected") is not False or not same or not isinstance(signal, dict)
                or not isinstance(captured, dict) or not ns(tap) or not ns(start) or not 0 < start <= tap
                or not exact(signal.get("intent"), intent) or not exact(captured.get("intent"), intent)
                or not exact(signal.get("detectedNs"), start) or not exact(captured.get("detectedNs"), start)
                or not isinstance(drivers, str) or drivers != row.get("driver") or drivers != captured.get("drivers")
                or not all(1 <= len(driver) <= 3 and driver.isascii() and driver.isdecimal()
                           for driver in drivers.split(","))):
            gaps.append("NATURAL_EVENT_UNVERIFIED")
    live_clock = inspect_live_clock(row, live, remote)
    phase_sample = receiver_phase_sample(row, remote)
    phase_index = (phase_sample or {}).get("index", {})
    if live and (live_clock is None or phase_index.get("programmeBaseMs") != live_clock["baseMs"]):
        if phase_sample is not None:
            phase_sample.pop("index", None)
        phase_index = {}
    if row.get("experiment") == "E6":
        actual = row.get("actualPhase")
        valid_phase = ((not (secure or live) or "controllerOriginMs" in phase_index) and
                       phase_index.get("scope") == "INDEXED_RECEIVER_SUBMISSION_INTERVAL" and
                       exact(phase_index.get("phase"), actual) and ns(actual) and
                       row.get("phaseReady") is True and row.get("phaseIndexed") is True) if remote else (
                           verified_phase(row, actual) is not None)
        if not valid_phase or not exact(row.get("phase"), actual):
            gaps.append("PHASE")
    overrun = max(0, elapsed-limit, (inclusive or 0)-CEILING) if proof else None
    if partial:
        elapsed = inclusive = None
    stages = video_stages(row, reads, start, end) if (proof or submitted) and exact(report.get("dropped"), 0) else {}
    stage_evidence = ("SAMPLED_INCOMING_READ" if stages else "NO_MATCHED_MONOTONIC_READ"
                      if (proof or submitted) and category == "FRESH_NETWORK" else "NO_FRESH_LOCAL_ENDPOINT")
    return dict(index=row.get("index"), intent=intent, state=row.get("state"), initiated=row.get("initiated") is True,
                failures=sorted(set(reasons)), gaps=sorted(set(gaps)), elapsedNs=elapsed, inclusiveNs=inclusive,
                history=history, submissionNs=submission,
                submissionStages=stages if submitted else {}, videoStages=stages if proof else {},
                videoStageEvidence=stage_evidence,
                deadlineBreakdown=deadline_breakdown(elapsed, limit, stages if proof else {}),
                traceLoss=dict(evicted=report.get("evicted") is True, dropped=report.get("dropped"),
                               readersTruncated=report.get("progressiveTruncated") is True),
                progressiveDelivery=progressive_delivery(row, report, same, remote, secure, live),
                protectedRolling=protected_rolling_submission(row, report, same, secure, remote),
                pairedReplacement=paired_replacement(row, report, same, remote) if route == "GRANDVISOR" else None,
                progressiveReaders=report.get("progressiveReaders", []),
                receiver=receiver, receiverContinuity=continuity, upperBoundNs=upper, limitNs=limit, overrunNs=overrun,
                liveClock=live_clock,
                receiverPhaseSample=phase_sample,
                timeline=timeline(start, end, reads) if proof or submitted else [], reads=reads, feeds=report.get("feeds", []),
                actualPhase=row.get("actualPhase"), events=report.get("events", []),
                uiWindow={k: report["uiWindow"][k] for k in (
                    "frames", "overDeadline", "lostReports", "stalls100Ms", "p50Ms", "p95Ms", "p99Ms", "worstNs")
                    if isinstance(report.get("uiWindow"), dict) and ns(report["uiWindow"].get(k))},
                observations={k: row[k] for k in ("round", "attemptCpuMs", "attemptWallNs", "continuity", "driver", "actualDriver", "requestedHeight", "actualHeight",
                              "positionMs", "phase", "offsetUs", "entryUs", "map", "tower", "thermal", "pssKb",
                              "decoders", "bufferMs", "setupNs", "injected", "process", "readyNs", "entryEndUs",
                              "entryFrames", "phaseIndexed", "phaseReady", "networkEpoch", "programmeHeight", "speedMilli") if k in row})


def unique_keys(pairs):
    obj = dict(pairs)
    if len(pairs) != len(obj):
        raise ValueError("duplicate JSON key")
    return obj


def decode(raw):
    return json.loads(raw, object_pairs_hook=unique_keys)


def canonical(value):
    # JSON equality must not collapse true, 1 and 1.0 into a single receipt.
    return json.dumps(value, sort_keys=True, separators=(",", ":"), allow_nan=False)


def fingerprint(value):
    return sha256(canonical(value).encode()).digest()


def _scan(path):
    """Buffer the whole export before reporting even its first checkpoint."""
    parts = []
    with ZipFile(path) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)) or sum(f.file_size for f in archive.infolist()) > 256*1024*1024:
            raise ValueError("ambiguous or oversized")
        root = decode(archive.read("manifest.json"))
        required = {"manifest.json", "summary.txt", "matrix.json"}
        if exact(root["schema"], 2):
            required.add("strata.json")
            prefixes = root["runs"]
            if not isinstance(prefixes, list) or not prefixes or len(set(prefixes)) != len(prefixes):
                raise ValueError("empty or duplicated manifest list")
        elif exact(root["schema"], 1):
            prefixes = [""]
        else:
            raise ValueError("schema")
        partial = not required.issubset(names)
        for name in required.intersection(names) - {"manifest.json"}:
            raw = archive.read(name)
            if name.endswith(".json"):
                decode(raw)
        for prefix in prefixes:
            if not isinstance(prefix, str) or (root["schema"] == 2 and not prefix):
                raise ValueError("prefix")
            run = decode(archive.read(prefix + "manifest.json"))
            logs = run["logs"]
            part = run.get("part", 0)
            if (not exact(run["schema"], 1) or not isinstance(run["id"], str) or not run["id"].strip()
                    or not ns(part) or not ns(run["attemptCount"]) or not isinstance(logs, list)
                    or logs != [f"events-{i}.jsonl" for i in range(len(logs))]):
                raise ValueError("manifest")
            if prefix and prefix != f"runs/{run['id']}-{part}/":
                raise ValueError("checkpoint prefix")
            required.add(prefix + "manifest.json")
            cell = tuple(run[k] for k in ("surface", "route", "secure", "live"))
            cast = cell[1] in ("GOOGLE", "GRANDVISOR")
            receiver_owned = run["remote"]
            source_sha = run.get("sourceSha", "UNKNOWN")
            mode = run.get("ownerMode")
            if (cell not in CELLS or not all(type(v) is bool for v in cell[2:]) or type(receiver_owned) is not bool
                    or (receiver_owned and (not cast or mode in ("LOCAL", "COMPOSED", "RELAY")))
                    or (not receiver_owned and mode == "RECEIVER")
                    or not isinstance(source_sha, str)
                    or (source_sha != "UNKNOWN" and re.fullmatch("[0-9a-f]{40}", source_sha) is None)
                    or (cast and mode == "LOCAL")
                    or (not cast and mode in ("BAKED", "RECEIVER", "COMPOSED", "RELAY"))
                    or any(type(run[k]) is not bool for k in ("restored", "qualification", "truncated") if k in run)
                    or any(not ns(run[k]) for k in ("build", "frames", "content") if k in run)
                    or ("main" in run and (type(run["main"]) is not int or run["main"] < -1))
                    or any(not isinstance(run[k], str) for k in ("ownerMode", "device", "session") if k in run)):
                raise ValueError("owner")
            rows = []
            for name in logs:
                required.add(prefix + name)
                if prefix + name not in names:
                    partial = True
                    continue
                for line in archive.read(prefix + name).splitlines():
                    row = decode(line)
                    if (row["run"] != run["id"] or row["experiment"] not in EXPERIMENTS
                            or ("remote" in row and row["remote"] is not receiver_owned)
                            or any(type(row[k]) is not bool for k in ("initiated", "injected", "missed") if k in row)
                            or any(not ns(row[k]) for k in ("feedCount", "index", "ordinal", "intent") if k in row)
                            or ("session" in row and not isinstance(row["session"], str))):
                        raise ValueError("attempt")
                    rows.append(row)
            partial |= run.get("truncated") is not False or len(rows) != run["attemptCount"]
            parts.append((run, rows))
        if any(name not in required and (name.endswith(".jsonl") or name.endswith("manifest.json")) for name in names):
            raise ValueError("unlisted checkpoint")
    return parts, partial


def load(path):
    parts, partial = _scan(path)
    if partial:
        raise ValueError("partial archive")
    return iter((run, rows, False) for run, rows in parts)


def legacy_snapshot(run, entries):
    # Legacy exports could save the same run during interruption and again
    # after resuming. Never infer continuation across numbered checkpoints.
    if "part" in run or not run.get("session") or not entries:
        return None
    fixed = {k: v for k, v in run.items() if k not in {"logs", "attemptCount", "state", "restored", "traceLoss"}}
    return run.get("state"), fingerprint(fixed), tuple(entry[3] for entry in entries)


def collapse_prefixes(copies):
    if len(copies) < 2 or any(c[2] or c[4] is None for c in copies):
        return copies
    finished = [c for c in copies if c[4][0] == "FINISHED" and c[1]]
    if not finished or len({c[0] for c in finished}) != 1:
        return copies
    _, meta, full = finished[0][4]
    # The exporter refreshes cumulative process loss at each checkpoint.
    # Permit the counters to advance, but do not hide a conflicting history.
    last_counters = finished[0][5]["traceLoss"]
    final_loss = {c["process"]: c for c in last_counters}
    if len(final_loss) != len(last_counters):
        return copies
    for copy in copies:
        state, fixed, rows = copy[4]
        earlier_loss = copy[5]["traceLoss"]
        loss_advanced = len({c["process"] for c in earlier_loss}) == len(earlier_loss) and all(
            c["process"] in final_loss and all(c[k] <= final_loss[c["process"]][k] for k in LOSS_COUNTERS)
            for c in earlier_loss)
        if copy[0] != finished[0][0] and (
                state != "INTERRUPTED" or copy[1] or fixed != meta or not loss_advanced
                or len(rows) >= len(full) or full[:len(rows)] != rows):
            return copies
    # All attempts still enter deduplication, including early failures.
    return finished


LOSS_COUNTERS = ("terminal", "evictedIntents", "evictedTerminal", "evictedEvents", "evictedThrough",
                 "lateAfterEviction", "lateFinalizations", "droppedEvents", "droppedReaders")


def receiver_interval(sample, route):
    """Media counter evidence alone cannot establish HUD drawing or presentation."""
    if not isinstance(sample, dict):
        return "UNAVAILABLE"
    if sample.get("status") != "FRAME_COUNTERS_ADVANCED":
        return sample.get("status") or "UNAVAILABLE"
    fields = ("samples", "firstReceiverMs", "lastReceiverMs", "firstArrivalMs", "lastArrivalMs",
              "firstFrames", "lastFrames", "firstDrops", "lastDrops", "frames", "drops")
    if not all(ns(sample.get(k)) for k in fields) or sample["samples"] < 2:
        return "INCOMPLETE_COUNTERS"
    duration = sample["lastReceiverMs"] - sample["firstReceiverMs"]
    arrival = sample["lastArrivalMs"] - sample["firstArrivalMs"]
    if (duration < 500 or arrival < 0 or not sample["frames"] or sample["drops"] or
            sample["lastFrames"] - sample["firstFrames"] != sample["frames"] or
            sample["lastDrops"] != sample["firstDrops"]):
        return "INCONSISTENT_COUNTERS"
    if route == "GOOGLE":
        if (sample.get("scope") != "CAF_MEDIA" or not ns(sample.get("firstSequence")) or
                not exact(sample.get("lastSequence"), sample["firstSequence"] + 1) or
                not exact(sample.get("missingSequences"), 0)):
            return "SEQUENCE_GAP"
    elif (sample.get("scope") != "PAIRED_DECODER" or not exact(sample.get("decoders"), 1) or
          duration > 1500 or arrival > 1500):
        return "INVALID_DECODER_INTERVAL"
    return "FRAME_COUNTERS_ADVANCED"


def control_evidence(run):
    samples, masks = [], set()
    for control in run.get("hudControls", []):
        hud = control.get("hud")
        if ns(hud) and hud < 4:
            masks.add(hud)
        item = dict(control)
        if run["remote"]:
            receiver = control.get("receiverControl")
            item["receiverInterval"] = receiver_interval(receiver, run["route"])
            item["receiverAudio"] = "UNAVAILABLE"
            if isinstance(receiver, dict) and run["route"] == "GRANDVISOR":
                if receiver.get("audio") == "COUNTERS_CHANGED":
                    item["receiverAudio"] = "COUNTERS_CHANGED"
                elif (item["receiverInterval"] == "FRAME_COUNTERS_ADVANCED" and
                      receiver.get("audio") == "AUDIBLE_COUNTERS_STABLE" and
                      all(exact(receiver.get(k), 0) for k in ("underruns", "sinkErrors", "trackEvents"))):
                    item["receiverAudio"] = "AUDIBLE_COUNTERS_STABLE"
        samples.append(item)
    loss = run.get("traceLoss", [])
    for counters in loss:
        if (counters.get("scope") != "PROCESS_CUMULATIVE" or not isinstance(counters.get("process"), str)
                or not counters["process"] or not all(ns(counters.get(k)) for k in LOSS_COUNTERS)):
            raise ValueError("invalid process counters")
    return dict(hudControls=samples, missingHudMasks=sorted(set(range(4)) - masks),
                hudControlGap=run.get("hudControlGap"), traceLoss=loss, a11=run.get("a11"))


def campaign_coverage(strata, builds):
    """Inventory live and receiver-owned evidence by build without pooling strata for qualification."""
    dimensions = ("surface", "route", "secure", "live", "experiment")
    group_fields = tuple(field for field in DIMENSIONS if field not in (*dimensions, "build", "sourceSha"))
    group_fields += ("candidate",)
    inventory = defaultdict(lambda: defaultdict(list))
    for stratum in strata:
        key = (stratum["build"], stratum["sourceSha"], *(stratum[k] for k in dimensions))
        identity = tuple(stratum.get(field) for field in group_fields)
        inventory[key][identity].extend(stratum["attempts"])

    reports = []
    for build, revision in sorted(builds, key=canonical):
        cells = []
        for surface, route, secure, live in sorted(CELLS):
            remote = route in ("GRANDVISOR", "GOOGLE")
            if not live and not remote:
                continue
            for experiment in EXPERIMENTS:
                cell = (surface, route, secure, live, experiment)
                groups = inventory.get((build, revision, *cell), {})
                rows = [row for group in groups.values() for row in group]
                detail = []
                for identity, group in sorted(groups.items(), key=lambda entry: canonical(entry[0])):
                    attempted = [row for row in group if row["initiated"]]
                    distinct_sessions = {row["session"] for row in attempted if row["session"]}
                    detail.append(dict(zip(group_fields, identity), initiated=len(attempted),
                                       sessions=len(distinct_sessions),
                                       remainingAttempts=max(0, 100-len(attempted)),
                                       remainingSessions=max(0, 3-len(distinct_sessions))))
                started = [r for r in rows if r["initiated"]]
                sessions = {r["session"] for r in started if r["session"]}
                intact = [r for r in started if r["restored"] and r["state"] == "OBSERVED"
                          and not r["gaps"] and not r["failures"]]
                # Submissions and returned draw receipts remain countable diagnostics
                # even when the cold owner or display qualification is still missing.
                diagnostic = [r for r in started if r["restored"] and r["state"] == "OBSERVED"]
                displays = sum(r["elapsedNs"] is not None for r in intact) if not remote else 0
                submissions = sum(r["submissionNs"] is not None for r in diagnostic) if not remote else 0
                receiver = sum(r["upperBoundNs"] is not None for r in diagnostic) if remote else 0
                paired = [r for r in started if route == "GRANDVISOR" and r["restored"] and
                          r["state"] in ("OPEN", "OBSERVED")]
                indexed_submissions = sum(
                    (r.get("receiverPhaseSample") or {}).get("index", {}).get("scope") ==
                    "INDEXED_RECEIVER_SUBMISSION_INTERVAL" for r in paired)
                origin_reads = sum(
                    (r.get("pairedReplacement") or {}).get("originRead") is not None for r in paired)
                gaps = Counter(reason for r in rows for reason in r["gaps"])
                gaps.update("RESTORATION" for r in started if not r["restored"])
                status = ("MISSING" if not rows else "PHYSICAL_REQUIRED"
                          if displays or submissions or receiver else "UNVERIFIED")
                cells.append(dict(zip(dimensions, cell), status=status, initiated=len(started),
                                  sessions=len(sessions), displayTimings=displays, submissions=submissions,
                                  receiverUpperBounds=receiver, receiverIndexedSubmissions=indexed_submissions,
                                  pairedOriginReads=origin_reads,
                                  liveClockSamples=sum(r.get("liveClock") is not None for r in diagnostic) if live else 0,
                                  gaps=dict(gaps),
                                  failures=dict(Counter(reason for r in rows for reason in r["failures"])),
                                  strata=detail))
        reports.append(dict(build=build, sourceSha=revision, scope="EVIDENCE_INVENTORY_ONLY", cells=cells))
    return reports


def summarize(paths):
    matrix = {cell + (exp,): "Open" for cell in CELLS for exp in EXPERIMENTS}
    build_matrices = {}
    strata, attempts, checkpoints = defaultdict(list), defaultdict(list), defaultdict(dict)
    invalid, duplicate = set(), 0
    for path in paths:
        try:
            parts, partial = _scan(path)
            # Validate every stratum and attempt before mutating shared totals.
            prepared = []
            for run, rows in parts:
                cell = tuple(run[k] for k in ("surface", "route", "secure", "live"))
                source_sha = run.get("sourceSha", "UNKNOWN")
                scope = (cell, run.get("build"), source_sha, run.get("device"), run.get("ownerMode"), run["remote"],
                         run.get("content"), run.get("main"))
                owner = scope + (run.get("session"), run["id"])
                part = run.get("part", 0)
                entries = []
                for row in rows:
                    key = cell + (row["experiment"],)
                    # A relay's sender output is still not its receiving display.
                    entry = assess(row, cell[1] in ("GOOGLE", "GRANDVISOR"),
                                   secure=cell[2], live=cell[3], route=cell[1])
                    entry["observations"].update(content=run.get("content"), main=run.get("main"))
                    if cell[1] == "GOOGLE":
                        entry["liveClock"] = None
                        entry["receiverPhaseSample"] = None
                        if row["experiment"] == "E6" and "PHASE" not in entry["gaps"]:
                            entry["gaps"].append("PHASE")
                    session = row.get("session", run.get("session"))
                    if session and exceeds(row, "intent"):
                        identity = scope + (session, row["intent"])
                    else:
                        identity = owner + (row.get("ordinal", row.get("index")), row.get("intentNs"))
                    op = row.get("operation", "")
                    injected = True if op.startswith("DIRECTOR_") and op != "DIRECTOR_NATURAL" else row.get("injected")
                    spec = key + tuple(run.get(k) for k in ("build", "ownerMode", "device", "qualification")) + (
                        row.get("candidate", run.get("candidate")), injected) + tuple(
                        row.get(k) for k in ("arm", "operation", "controller", "feedCount")) + (
                        (row.get("report") or {}).get("a7", {}).get("category", "UNKNOWN"),
                        entry["history"], run["remote"], source_sha, run.get("frames", 0) if row["experiment"] == "E6" else 0)
                    entry.update(run=run["id"], session=session, _owner=owner)
                    hash((spec, identity, entry["state"]))
                    entries.append((identity, spec, entry, fingerprint((spec, row))))
                prepared.append((owner, part, run.get("restored") is True, fingerprint((run, rows)), entries, legacy_snapshot(run, entries), control_evidence(run)))
            if partial:
                invalid.add(path.name)
            for owner, part, restored, signature, entries, snapshot, evidence in prepared:
                build = owner[1:3]
                if build not in build_matrices:
                    build_matrices[build] = matrix.copy()
                copies = checkpoints[owner].setdefault(part, [])
                copies.append((signature, restored, partial, path.name, snapshot, evidence))
                for identity, spec, entry, signature in entries:
                    attempts[identity].append((spec, entry, signature, path.name))
        except (KeyError, ValueError, TypeError, AttributeError, OSError, BadZipFile, RuntimeError, RecursionError):
            invalid.add(path.name)

    restored, quarantined = {}, set()
    for owner, parts in checkpoints.items():
        latest = max(parts)
        if latest == 0:
            parts[0] = collapse_prefixes(parts[0])
        complete = len(parts) == latest+1
        for copies in parts.values():
            complete &= len({c[0] for c in copies}) == 1 and not any(c[2] for c in copies)
        if not complete:
            quarantined.add(owner)
            invalid.update(c[3] for copies in parts.values() for c in copies)
        restored[owner] = complete and all(c[1] for c in parts[latest])
    # Prefer observed failures to optimistic duplicates. A conflicting success
    # does not enter the latency distribution or establish restoration.
    for identity in sorted(attempts, key=canonical):
        variants = attempts[identity]
        duplicate += len(variants)-1
        spec, entry, _, _ = min(variants, key=lambda v: (not v[1]["failures"], v[2]))
        for key, other, _, _ in variants:
            build = other["_owner"][1:3]
            for grid in (matrix, build_matrices[build]):
                if other["failures"]:
                    grid[key[:5]] = "Fail"
                elif grid[key[:5]] == "Open" and other["state"] == "RUNNING":
                    grid[key[:5]] = "Running"
        if len({v[2] for v in variants}) > 1:
            for _, other, _, name in variants:
                invalid.add(name)
                restored[other["_owner"]] = False
            # Preserve every failure reason even when the first selected
            # receipt shows only a deadline miss and a later one loses audio.
            entry["failures"] = sorted({x for v in variants for x in v[1]["failures"]})
            entry["gaps"] = sorted({"CONFLICTING_ATTEMPT"} | {x for v in variants for x in v[1]["gaps"]})
            entry["overrunNs"] = None
            entry["timeline"] = []
            entry["elapsedNs"] = entry["inclusiveNs"] = entry["submissionNs"] = entry["upperBoundNs"] = None
            entry["videoStages"] = entry["submissionStages"] = {}
        if entry["_owner"] in quarantined:
            entry["gaps"].append("INCOMPLETE_OR_CONFLICTING_EXPORT")
        strata[spec].append(entry)
    results = []
    for spec, rows in strata.items():
        for row in rows:
            row["restored"] = restored[row.pop("_owner")]
        started = [r for r in rows if r["initiated"]]
        sessions = {r["session"] for r in started if r["session"]}
        timed = [r["elapsedNs"] for r in started if r["elapsedNs"] is not None]
        phases = defaultdict(list)
        for r in started:
            if ns(r["actualPhase"]):
                phases[r["actualPhase"]].append(r)
        results.append(dict(
            zip(("surface", "route", "secure", "live", "experiment", "build", "mode", "device", "qualification",
                 "candidate", "injected", "arm", "operation", "controller", "feedCount", "readiness", "history",
                 "receiverOwned", "sourceSha", "phaseCount"), spec),
            # Keep observed timing and failures diagnostic even for damaged
            # exports. Only intact measurements can contribute to qualification.
            intactDisplaySamples=sum(not r["gaps"] and not r["failures"] and r["restored"] and
                                     r["state"] == "OBSERVED" and r["elapsedNs"] is not None for r in started),
            initiated=len(started), confirmed=len(timed), missing=len(started)-len(timed), sessions=len(sessions),
            remainingAttempts=max(0, 100-len(started)), remainingSessions=max(0, 3-len(sessions)),
            missingPhases=sorted(set(range(spec[-1]))-set(phases)) if ns(spec[-1]) and spec[-1] <= 512 else None,
            gaps=Counter(reason for r in rows for reason in r["gaps"]),
            failureReasons=Counter(reason for r in rows for reason in r["failures"]),
            videoStageEvidence=Counter(r["videoStageEvidence"] for r in started),
            videoStages={k: distribution([r["videoStages"][k] for r in started if k in r["videoStages"]])
                         for k in VIDEO_STAGE_KEYS},
            submissionNs=distribution([r["submissionNs"] for r in started if r["submissionNs"] is not None]),
            senderUpperNs=distribution([r["upperBoundNs"] for r in started if r["upperBoundNs"] is not None]),
            states=Counter(r["state"] for r in rows), failed=sum(bool(r["failures"]) for r in rows),
            firstFailure=next((r["index"] for r in rows if r["failures"]), None),
            investigate=INVESTIGATE[spec[4]] if any(r["failures"] for r in rows) else None,
            restorationVerified=all(r["restored"] for r in rows), intentNs=distribution(timed),
            inclusiveNs=distribution([r["inclusiveNs"] for r in started if r["inclusiveNs"] is not None]),
            phases={p: dict(worstNs=max((r["elapsedNs"] or 0 for r in group), default=0) or None,
                            misses=sum(bool(r["failures"]) for r in group)) for p, group in phases.items()}, attempts=rows))
    controls, losses = [], defaultdict(Counter)
    for owner in sorted(checkpoints, key=canonical):
        parts = checkpoints[owner]
        part = max(parts)
        if owner in quarantined:
            controls.append(dict(owner=owner, part=part, quarantined=True))
            continue
        evidence = parts[part][0][5]
        controls.append(dict(owner=owner, part=part, **evidence))
        # The same process snapshot can recur in several campaigns and parts.
        for copies in parts.values():
            for counters in copies[0][5]["traceLoss"]:
                high = losses[counters["process"]]
                for key in LOSS_COUNTERS:
                    high[key] = max(high[key], counters[key])
    def cells(grid):
        return [dict(surface=s, route=r, secure=p, live=l, experiment=e, status=status)
                for (s, r, p, l, e), status in sorted(grid.items())]

    return dict(controls=controls, processTraceLoss=dict(sorted(losses.items())),
                pairedResources=matched(results), pairedControllers=matched_controllers(results),
                campaignCoverage=campaign_coverage(results, build_matrices),
                incompleteOrInvalid=sorted(set(invalid)), duplicates=duplicate, physicalReviewRequired=True, strata=results,
                matrix=cells(matrix), matricesByBuild=[
                    dict(build=build, sourceSha=source, matrix=cells(build_matrices[build, source]))
                    for build, source in sorted(build_matrices, key=canonical)])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("exports", nargs="+", type=Path)
    print(json.dumps(summarize(parser.parse_args().exports), indent=2))
