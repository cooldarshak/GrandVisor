"""Compare matched A12 exports. This never selects a playback path."""
from collections import Counter, defaultdict
from math import comb
from statistics import median
import json

DIMENSIONS = ("surface", "route", "secure", "live", "build", "sourceSha", "mode", "receiverOwned", "device", "qualification",
              "experiment", "arm", "operation", "controller", "feedCount", "readiness", "history", "injected", "phaseCount")
CONDITIONS = ("actualDriver", "positionMs", "requestedHeight", "actualHeight", "map", "tower",
              "thermal", "decoders", "process", "round", "content", "main", "networkEpoch",
              "programmeHeight", "speedMilli")


def inspect_live_clock(row, live, remote):
    """Validate the owning programme sample without extrapolating its playhead."""
    sample = row.get("liveClock")
    if live is not True or not isinstance(sample, dict):
        return None
    expected = "PAIRED_PROGRAMME_SAMPLE" if remote else "LOCAL_MEDIA_WINDOW"
    fields = ("baseMs", "samplePositionMs", "sampleAgeMs", "programmeUtcMs")
    if sample.get("scope") != expected or not all(type(sample.get(key)) is int and 0 <= sample[key] < 2**63 for key in fields):
        return None
    base, position, age, utc = (sample[key] for key in fields)
    if (not 946684800000 <= base <= utc <= 4102444800000 or not 0 <= position <= 86_400_000
            or not 0 <= age <= 250 or base+position != utc):
        return None
    if not remote and (age != 0 or (type(row.get("positionMs")) is not int or row["positionMs"] != position)):
        return None
    return {"scope": expected, **{key: sample[key] for key in fields}}


def key(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"))


def verified_phase(obs, phase):
    if obs.get("phaseReady") is not True or obs.get("phaseIndexed") is not True:
        return None
    metadata = tuple(obs.get(k) for k in ("entryUs", "entryEndUs", "entryFrames", "positionMs", "offsetUs"))
    if any(type(x) is not int or x < 0 for x in metadata) or type(phase) is not int:
        return None
    start, end, frames, position, offset = metadata
    if (not 2 <= frames <= 512 or not 0 < end-start <= 512_000_000 or
            offset != position*1000-start or not 0 <= offset < end-start or phase != offset*frames//(end-start)):
        return None
    return start, end, frames, phase


def workload_key(row, conditions):
    obs = row["observations"]
    remote = conditions.get("receiverOwned") is True
    actual = [obs.get(k) for k in CONDITIONS]
    if remote:
        # Decoder proof belongs to the receiver. The sender may own zero video decoders.
        actual[CONDITIONS.index("decoders")] = "RECEIVER"
    if any(x is None or x == "" for x in (row["run"], row["session"], *actual)):
        return None
    integer_fields = ("positionMs", "content", "main", "networkEpoch", "thermal", "programmeHeight",
                      "speedMilli", "requestedHeight", "actualHeight", "round")
    if (any(type(obs[k]) is not int or obs[k] < 0 for k in integer_fields) or
            type(obs["tower"]) is not bool or obs["process"] != "WARM" or (not remote and (type(obs.get("decoders")) is not int or obs["decoders"] != 1)) or
            obs["speedMilli"] != 1000 or obs["programmeHeight"] <= 0 or obs["actualHeight"] <= 0):
        return None
    live = conditions.get("live") is True
    clock = inspect_live_clock({"liveClock": row.get("liveClock"), "positionMs": obs["positionMs"]}, live, remote)
    if live and clock is None:
        return None
    if live:
        actual[CONDITIONS.index("positionMs")] = (clock["scope"], clock["programmeUtcMs"], clock["sampleAgeMs"])
    phase = row["actualPhase"]
    if conditions.get("experiment") in ("E1", "E2", "E4", "E6"):
        if remote and conditions.get("route") == "GRANDVISOR":
            index = (row.get("receiverPhaseSample") or {}).get("index", {})
            if index.get("scope") != "INDEXED_RECEIVER_SUBMISSION_INTERVAL" or index.get("phase") != phase:
                return None
            origin = index.get("controllerOriginMs", 0)*1000
            if (conditions.get("secure") is True or live) and "controllerOriginMs" not in index:
                return None
            if live and index.get("programmeBaseMs") != clock["baseMs"]:
                return None
            entry = origin+index["entryUs"], origin+index["entryEndUs"], index["entryFrames"], index["phase"]
        else:
            entry = verified_phase(obs, phase)
        if entry is None:
            return None
        if live:
            base = clock["baseMs"] * 1_000
            actual[CONDITIONS.index("positionMs")] += (base+entry[0], base+entry[1], *entry[2:])
        else:
            actual[CONDITIONS.index("positionMs")] = entry
    return key([row["run"], row["session"], phase, *actual])


def comparison(pairs):
    """Exact distribution-free interval for paired median differences."""
    n = len(pairs)
    if not n:
        return {}
    a, b = (sorted(values) for values in zip(*pairs))
    delta = sorted(y-x for x, y in pairs)
    index = (95*n-1)//100
    result = dict(n=n, baselineP95=a[index], candidateP95=b[index], medianDelta=median(delta))
    # Two binomial tails, 95% coverage or higher. Use session-level
    # differences for the interval, never treat frames as independent.
    if n > 4096:
        return result
    total = 0
    for k in range(n//2+1):
        total += comb(n, k)
        if 40*total > 2**n:
            break
        result["medianDelta95"] = [delta[k], delta[-k-1]]
    return result


def measure(r, remote=False):
    obs, ui = r["observations"], r["uiWindow"]
    timing = "receiverUpperNs" if remote else "motionNs"
    latency = r.get("upperBoundNs") if remote else (
        r["inclusiveNs"] if r["inclusiveNs"] is not None else r["elapsedNs"])
    out = dict(cpuMs=obs.get("attemptCpuMs"), wallNs=obs.get("attemptWallNs"),
               beforePssKb=obs.get("pssKb"), frameP95Ms=ui.get("p95Ms"), stalls=ui.get("stalls100Ms"))
    out[timing] = latency
    if any(type(x) is not int or x < 0 for x in out.values()):
        return None
    frames, missed, lost = (ui.get(field) for field in ("frames", "overDeadline", "lostReports"))
    if any(type(value) is not int for value in (frames, missed, lost)):
        return None
    if (not out[timing] or not out["wallNs"] or not out["beforePssKb"] or
            out["frameP95Ms"] > 500 or lost != 0 or frames <= 0 or
            not 0 <= missed <= frames or out["stalls"] > frames):
        return None
    out["missedPpm"] = missed * 1_000_000 // frames
    return out


def matched(strata):
    groups = defaultdict(lambda: defaultdict(list))
    for s in strata:
        conditions = key({d: s[d] for d in DIMENSIONS})
        groups[conditions][s["candidate"]].extend(s["attempts"])
    results = []
    for group, arms in sorted(groups.items()):
        conditions = json.loads(group)
        remote = conditions["receiverOwned"] is True
        for name in sorted(k for k in arms if isinstance(k, str) and k and k != "BASELINE"):
            blocked = Counter()
            by_case = defaultdict(lambda: defaultdict(list))
            for arm in ("BASELINE", name):
                for r in arms.get(arm, []):
                    if conditions["route"] in ("GOOGLE", "GRANDVISOR") and (
                            not remote or conditions["route"] == "GOOGLE"):
                        blocked["RECEIVER_EVIDENCE_UNAVAILABLE"] += 1
                        continue
                    workload = workload_key(r, conditions)
                    if workload is None:
                        reason = "UNVERIFIED_LIVE_CLOCK" if conditions.get("live") is True else "MISSING_WORKLOAD"
                        blocked[reason] += 1
                        continue
                    by_case[workload][arm].append(r)
            metrics = defaultdict(lambda: defaultdict(list))
            for pair in by_case.values():
                if len(pair["BASELINE"]) != 1 or len(pair[name]) != 1:
                    blocked["UNMATCHED_OR_AMBIGUOUS"] += 1
                    continue
                a, b = pair["BASELINE"][0], pair[name][0]
                allowed_gaps = {"RECEIVER_PROOF", "RECEIVER_UPPER_BOUND_ONLY", "CONTINUITY"} if remote else set()
                allowed_states = ("OBSERVED", "OPEN") if remote else ("OBSERVED",)
                if any(set(r["gaps"])-allowed_gaps or r["failures"] or not r["restored"] or not r["initiated"]
                       or r["state"] not in allowed_states or
                       (not remote and r["observations"].get("continuity") != "Observed") for r in (a,b)):
                    blocked["INVALID_OR_FAILED"] += 1
                    continue
                if remote and any((r.get("receiverContinuity") or {}).get("decoder") != "OBSERVED" or
                                  (r.get("receiverContinuity") or {}).get("audioSinkProgress") != "ADVANCING"
                                  for r in (a, b)):
                    blocked["RECEIVER_CONTINUITY_UNVERIFIED"] += 1
                    continue
                x, y = measure(a, remote), measure(b, remote)
                if not x or not y:
                    blocked["MISSING_RESOURCES"] += 1
                    continue
                for field in x:
                    metrics[field][a["session"]].append((x[field], y[field]))
            # A missing control must not silently turn a survivor subset into a win.
            summary = {}
            if not blocked:
                for field, sessions in metrics.items():
                    summary[field] = comparison([(median(v[0] for v in samples), median(v[1] for v in samples))
                                                 for samples in sessions.values()])
            results.append(dict(conditions, candidate=name, blocked=blocked,
                                status="DESCRIPTIVE_ONLY" if summary else "INCOMPLETE", sessionMedians=summary))
    return results


def matched_controllers(strata):
    """Compare E4 manual and injected Director within one candidate workload."""
    groups = defaultdict(list)
    controller_cases = {("PICKER", "ADD"): "BASELINE", ("DIRECTOR", "DIRECTOR_REPLAY"): "DIRECTOR_REPLAY"}
    for item in strata:
        arm = controller_cases.get((item["controller"], item["operation"]))
        if (item["experiment"] != "E4" or item["arm"] != "MATCHED" or arm is None or
                (item["injected"] is True) != (arm == "DIRECTOR_REPLAY")):
            continue
        name = item["candidate"]
        if not isinstance(name, str) or not name:
            continue
        # Controller and injection status are the treatment in this comparison.
        # All other workload and evidence dimensions still come from matched().
        groups[name].append(dict(item, controller="E4_CONTROLLER", operation="ADD",
                                 injected=None, candidate=arm))
    results = []
    for name, arms in sorted(groups.items()):
        # Represent an absent Director arm so a manual-only cohort is visible.
        controls = [dict(arm, candidate="DIRECTOR_REPLAY", attempts=[])
                    for arm in arms if arm["candidate"] == "BASELINE"]
        results.extend(dict(result, candidate=name, baselineController="PICKER",
                            candidateController="DIRECTOR_REPLAY")
                       for result in matched(arms + controls))
    return results
