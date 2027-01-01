"""Compare matched A12 exports. This never selects a playback path."""
from collections import Counter, defaultdict
from math import comb
from statistics import median
import json

DIMENSIONS = ("surface", "route", "secure", "live", "build", "sourceSha", "mode", "receiverOwned", "device", "qualification",
              "experiment", "arm", "operation", "controller", "feedCount", "readiness", "history", "injected", "phaseCount")
CONDITIONS = ("actualDriver", "positionMs", "requestedHeight", "actualHeight", "map", "tower",
              "thermal", "decoders", "process", "round")


def key(obj):
    return json.dumps(obj, sort_keys=True, separators=(",", ":"))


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


def measure(r):
    obs, ui = r["observations"], r["uiWindow"]
    out = dict(motionNs=r["inclusiveNs"] if r["inclusiveNs"] is not None else r["elapsedNs"],
               cpuMs=obs.get("attemptCpuMs"), wallNs=obs.get("attemptWallNs"),
               beforePssKb=obs.get("pssKb"), frameP95Ms=ui.get("p95Ms"), stalls=ui.get("stalls100Ms"))
    if any(type(x) is not int or x < 0 for x in out.values()):
        return None
    if (not out["motionNs"] or not out["wallNs"] or not out["beforePssKb"] or
            out["frameP95Ms"] > 500 or ui.get("lostReports") != 0 or not ui.get("frames") or
            ui.get("overDeadline", -1) not in range(ui["frames"]+1) or out["stalls"] > ui["frames"]):
        return None
    out["missedPpm"] = ui["overDeadline"]*1000000//ui["frames"]
    return out


def matched(strata):
    groups = defaultdict(dict)
    for s in strata:
        groups[key({d:s[d] for d in DIMENSIONS})][s["candidate"]] = s["attempts"]
    results = []
    for group, arms in sorted(groups.items()):
        for name in sorted(k for k in arms if isinstance(k, str) and k and k != "BASELINE"):
            blocked = Counter()
            by_case = defaultdict(lambda: defaultdict(list))
            for arm in ("BASELINE", name):
                for r in arms.get(arm, []):
                    obs = r["observations"]
                    workload = [r["run"], r["session"], r["actualPhase"]] + [obs.get(k) for k in CONDITIONS]
                    if any(x is None or x == "" for x in workload[0:2]+workload[3:]):
                        blocked["MISSING_WORKLOAD"] += 1
                        continue
                    by_case[key(workload)][arm].append(r)
            metrics = defaultdict(lambda: defaultdict(list))
            for pair in by_case.values():
                if len(pair["BASELINE"]) != 1 or len(pair[name]) != 1:
                    blocked["UNMATCHED_OR_AMBIGUOUS"] += 1
                    continue
                a, b = pair["BASELINE"][0], pair[name][0]
                if any(r["gaps"] or r["failures"] or not r["restored"] or not r["initiated"]
                       or r["state"] != "OBSERVED" or r["observations"].get("continuity") != "Observed"
                       for r in (a,b)):
                    blocked["INVALID_OR_FAILED"] += 1
                    continue
                x, y = measure(a), measure(b)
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
            results.append(dict(json.loads(group), candidate=name, blocked=blocked,
                                status="DESCRIPTIVE_ONLY" if summary else "INCOMPLETE", sessionMedians=summary))
    return results
