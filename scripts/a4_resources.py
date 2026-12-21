"""Audit GrandVisor resource exports. Never infer a physical pass from a screen."""
import json
import math
import statistics
import sys


def interval(values):
    # Two-sided 95% t interval for three independent repeats, df=2.
    if len(values) != 3 or not all(math.isfinite(x) for x in values):
        raise ValueError("Three finite repeats required")
    mean = statistics.mean(values)
    margin = 4.302653 * statistics.stdev(values) / math.sqrt(3)
    return dict(mean=mean, stdev=statistics.stdev(values), low=mean-margin, high=mean+margin)


def check(condition, reason):
    if not condition:
        raise ValueError(reason)


def trend(values):
    """Theil–Sen slope, robust to an isolated collection or allocation."""
    return statistics.median((b-a)/(j-i) for i,a in enumerate(values)
                             for j,b in enumerate(values) if j > i)


def telemetry(row):
    samples = row["samples"]
    thermal = [s.get("thermalStatus") for s in samples]
    temperatures = [s.get("batteryTemperatureTenthsC") for s in samples]
    severe, rise = None, None
    if all(isinstance(t, int) and 0 <= t <= 6 for t in thermal):
        check(thermal[0] == row["startingThermal"], "Different starting thermal state")
        severe = next((s["elapsedMs"]-samples[0]["elapsedMs"] for s in samples
                       if s["thermalStatus"] >= 3), None)
        check(row.get("firstSevereMs", severe) == severe, "Thermal timeline inconsistent")
        status = "SEVERE_OBSERVED" if severe is not None else "BELOW_SEVERE"
    else:
        status = "UNVERIFIED"
    if all(isinstance(t, int) for t in temperatures):
        rise = (temperatures[-1]-temperatures[0])/10
    drops = [s.get("dropped") for s in samples]
    dropped = None
    if all(isinstance(n, int) for n in drops):
        check(drops[0] == 0 and all(a <= b for a,b in zip(drops,drops[1:])), "Drop counter reset")
        dropped = drops[-1]
    return dict(thermal=status, firstSevereMs=severe, batteryRiseC=rise, dropped=dropped,
                pssDeltaKiB=samples[-1]["pssKiB"]-samples[0]["pssKiB"])


def owner_generation(owners, *, legacy_route=False, parked=0):
    for key in ("localPlayers", "videoDecoders", "audioDecoders", "audioTracks"):
        n = owners.get(key)
        allowed = {"localPlayers": (1 + parked,), "videoDecoders": (1,)}.get(key, (0, 1))
        check(type(n) is int and n in allowed, "Invalid playback owner count: " + key)
    for key in ("cast", "radio", "externalDisplay", "selection"):
        if key == "selection" and legacy_route:
            continue
        check(owners.get(key) is False, "Unsettled or missing route: " + key)
    generation = owners.get("hostGeneration")
    check(type(generation) is int and generation >= 0, "Missing owner generation")
    return generation


def frame_ownership(row):
    """Keep Media3 output counts separate from advancing AVC texture updates."""
    source = row.get("frameSource", "MEDIA3_OUTPUT")
    samples = row["samples"]
    if source == "MEDIA3_OUTPUT":
        check(row.get("avcGeneration") is None and all(
            s.get("avcGaps") is None and all(type(s.get(k, 0)) is int and s.get(k, 0) == 0
            for k in ("parkedAvcPlayers", "avcDescriptors")) for s in samples),
            "Unexpected AVC ownership on Media3 output")
        return dict(frameSource=source)
    check(source == "AVC_MOVING_TEXTURE" and 2 <= row["feeds"] <= 8, "Invalid frame source")
    generation = row.get("avcGeneration")
    check(type(generation) is int and generation > 0, "Missing AVC generation")
    keys = ("parkedAvcPlayers", "avcDescriptors", "avcGaps")
    initial = tuple(samples[0].get(k) for k in keys)
    for sample in samples:
        observed = tuple(sample.get(k) for k in keys)
        check(all(type(n) is int and n >= 0 for n in observed) and observed == initial,
              "Missing or changed AVC standbys or motion gaps")
        check(type(sample.get("dropped")) is int and sample["dropped"] == 0, "AVC row loss")
    parked, descriptors, gaps = initial
    check(parked + descriptors == row["feeds"] - 1, "Unaccounted AVC standby")
    return dict(frameSource=source, avcGeneration=generation, parkedAvcPlayers=parked,
                avcDescriptors=descriptors, avcGapsAtStart=gaps)


MEDIA_KINDS = ("ARCHIVE_CACHE", "SHARED_FRAGMENT", "RELAY_EXCLUSIVE", "DASH_EXCLUSIVE",
               "SIDECAR", "CLEAR_SOURCE", "PROTECTED_SOURCE", "BAKED_QUEUE")
AVC_KINDS = ("AVC_DIRECT", "AVC_TEXTURE_PAYLOAD")
AVC_COUNTERS = tuple(kind + field for kind in AVC_KINDS for field in ("OwnedBytes", "PinnedBytes"))
OWNER_COUNTERS = ("graphicsOwners", "graphicsPending", "graphicsFailures", "eglContexts",
                  "eglWindows", "decoderTextures", "allocatorOwners", "allocatorPending",
                  "allocatorFailures", "allocatorUsedBytes", "allocatorFreeBytes") + tuple(
                      kind + field for kind in MEDIA_KINDS for field in ("OwnedBytes", "PinnedBytes"))


def cycle_ownership(report, rows, pss):
    # PSS includes allocations tracked by several counters. Never add these
    # series together or treat pinned capacity as another allocation.
    if "cycleEvidenceVersion" not in report:
        check(not any("memoryOwners" in r or "selectionTrace" in r or "addTrace" in r for r in rows),
              "Missing cycle evidence version")
        return {"cycleOwnership": "UNVERIFIED_LEGACY"}
    check(type(report["cycleEvidenceVersion"]) is int and report["cycleEvidenceVersion"] == 1,
          "Unsupported cycle evidence")
    previous = -1
    samples = []
    elapsed = -1
    # Older version 1 exports predate AVC. Never fill missing samples with zero.
    has_avc = any(isinstance(row.get("memoryOwners"), dict) and
                  any(k in row["memoryOwners"] for k in AVC_COUNTERS) for row in rows[::5])
    counters = OWNER_COUNTERS + (AVC_COUNTERS if has_avc else ())
    kinds = MEDIA_KINDS + (AVC_KINDS if has_avc else ())
    for i, row in enumerate(rows):
        trace = row.get("selectionTrace")
        check(type(trace) is int and trace >= 0, "Missing cycle trace")
        if i:
            added = row.get("addTrace")
            check(type(added) is int and previous < added < trace, "Missing distinct add/remove")
        previous = trace
        if i % 5:
            continue
        now = row["device"].get("elapsedMs")
        check(type(now) is int and now > elapsed, "Invalid cycle clock")
        elapsed = now
        owners = row.get("memoryOwners")
        check(isinstance(owners, dict) and all(type(owners.get(k)) is int and owners[k] >= 0
              for k in counters), "Invalid allocation counters")
        check(all(owners[k+"PinnedBytes"] <= owners[k+"OwnedBytes"] for k in kinds),
              "Pinned exceeds owned")
        samples.append(owners)
    series = {k: [sample[k] for sample in samples] for k in counters}
    series["pssKiB"] = pss
    for k in ("graphicsFailures", "allocatorFailures"):
        check(series[k] == sorted(series[k]), "Retirement failure counter reset")
    issues = [k for k in ("graphicsFailures", "allocatorFailures") if series[k][-1] > series[k][0]]
    issues.extend(k for k in ("graphicsPending", "allocatorPending") if series[k][-1])
    details = {}
    rising = []
    for k, values in series.items():
        delta = statistics.median(values[-3:])-statistics.median(values[:3])
        slope = trend(values)/5
        tail = trend(values[10:])/5
        details[k] = dict(initial=values[0], final=values[-1], peak=max(values),
                          settledDelta=delta, perCycle=slope, last50PerCycle=tail)
        if delta > 0 and slope > 0 and tail > 0:
            rising.append(k)
    return dict(cycleOwnership="REVIEW" if issues or rising else "OBSERVED",
                retirementFlags=issues, risingSeries=rising, ownerSeries=details)


def audit(report):
    check(report['kind'] == 'A4_RESOURCES' and report['result'] == 'Resource sampling completed'
          and report['restoredOriginalSelectionAndVisualMode'] is True, 'Incomplete or unrestored')
    check(all(report.get(k) for k in ('device', 'contentId', 'sourceSha', 'apkSha256')), 'Missing identity')
    check(report['playbackSpeed'] in (1, 1.5), 'Unknown speed')
    rows = report['resourceWindows']
    mode = report['workload']
    check(report.get('resourceSchema') == 1, 'Unknown resource schema')
    result = dict(workload=mode, physicalAcceptance='UNVERIFIED',
                  bothOverlays=report.get('bothOverlays') is True,
                  coolingPauses=len(report.get('thermalCheckpoints', [])))
    if mode == 'CYCLES':
        check(report['completedCycles'] == 100 and [r['cycle'] for r in rows] == list(range(101)), 'Missing cycle')
        # The initial cycle exporter wrote the Rust route flag as selection.
        # Preserve those counters for diagnosis only. Do not award acceptance
        # or convert missing transition evidence to an observed settled state.
        owners = [row['owners'] for row in rows]
        legacy_route = (report.get('cycleEvidenceVersion') == 1 and
                        all('rustSelectionEnabled' not in o and o.get('selection') is True for o in owners))
        if legacy_route:
            result['selectionEvidence'] = 'UNVERIFIED_LEGACY_ROUTE_FLAG'
        elif any('rustSelectionEnabled' in o for o in owners):
            route = owners[0].get('rustSelectionEnabled')
            check(type(route) is bool and all(o.get('rustSelectionEnabled') is route for o in owners),
                  'Missing or changing Rust route')
            result['rustSelectionEnabled'] = route
        for owner in owners:
            owner_generation(owner, legacy_route=legacy_route)
        pss = [r['device']['pssKiB'] for r in rows[::5]]
        check(all(type(n) is int and n > 0 for n in pss), 'PSS unavailable')
        result.update(cycle_ownership(report, rows, pss))
        if legacy_route:
            result["cycleOwnership"] = "REVIEW"
        result.update(peakKiB=max(pss), medianSlopeKiBPerCycle=trend(pss)/5, settledDeltaKiB=statistics.median(pss[-3:])-statistics.median(pss[:3]),
                      baselineToFinalKiB=pss[-1]-pss[0])
        return result
    order = [row['feeds'] for row in rows]
    if mode == 'STEADY':
        check(sorted(order[:3]) == [1, 4, 8] and order == (order[:3]+order[:3][::-1])*3, 'Unbalanced')
    else:
        check(order == {'SCREEN':[1,4,8], 'ENDURANCE':[4], 'RACE':[4]}[mode], 'Missing window')
    check(order == report['order'], 'Order changed')
    if mode == 'RACE':
        duration = report['replayDurationMs']
        check(0 <= report['initialPositionMs'] <= rows[0]['positionMs'] <= 90000 and
              abs(duration - rows[0]['positionMs'] - rows[0]['requestedMs'] * report['playbackSpeed'] - 5000) <= 2000,
              'Incomplete replay span')
    conditions, heights, cpu, energy, limits = set(), {}, [], [], []
    frame_sources = {}
    dropped = []
    routes = set()
    windows = []
    for row in rows:
        m, samples, n = row['metrics'], row['samples'], row['feeds']
        check(len(samples) >= 3 and m['feeds'] == n, 'Missing observations')
        check(len(row['sourceHeights']) == n and all(x > 0 for x in row['sourceHeights'])
              and heights.setdefault(n,row['sourceHeights']) == row['sourceHeights'], 'Rendition changed')
        ownership = frame_ownership(row)
        check(frame_sources.setdefault(n, ownership["frameSource"]) == ownership["frameSource"],
              "Frame source changed between repeats")
        parked = ownership.get("parkedAvcPlayers", 0)
        generation = owner_generation(samples[0]['owners'], parked=parked)
        for i, sample in enumerate(samples):
            route = sample['owners'].get('rustSelectionEnabled')
            check('rustSelectionEnabled' not in sample['owners'] or type(route) is bool, 'Invalid Rust route')
            routes.add(route)
            check(len(routes) == 1, 'Rust route changed during sampling')
            e = sample['deviceEvidence']
            check(e['networkValidated'] and e['networkTransports'] and e['displayRefreshHz'] > 0
                  and e['brightnessSetting'] >= 0 and e['batteryPlugged'] >= 0, 'Missing conditions')
            conditions.add((tuple(e['networkTransports']), e['displayRefreshHz'], e['brightnessSetting'],
                            e['brightnessMode'], e['batteryPlugged'], sample['thermalPlaybackAdaptation']))
            check(owner_generation(sample['owners'], parked=parked) == generation and sample['audioUnderruns'] == 0
                  and sample['pssKiB'] > 0, 'Playback or memory invalid')
            if i:
                prior = samples[i-1]
                dt = sample['elapsedMs'] - prior['elapsedMs']
                check(0 < dt <= 6500 and sample['frames'] >= prior['frames']
                      and sample['processCpuMs'] >= prior['processCpuMs']
                      and (dt < 1000 or sample['frames'] > prior['frames']), 'Missing or stalled interval')
        wall = samples[-1]['elapsedMs'] - samples[0]['elapsedMs']
        check(wall == m['wallMs'] and wall >= row['requestedMs'] >=
              dict(STEADY=60000, SCREEN=12000, ENDURANCE=1800000, RACE=12000)[mode], 'Short observation')
        percent = (samples[-1]['processCpuMs'] - samples[0]['processCpuMs']) * 100 / wall
        peak = max(s['pssKiB'] for s in samples)
        check(math.isclose(percent,m['cpuPct']) and peak == m['peakPssKiB'], 'Invalid counters')
        within = percent <= (110 if n==1 else 130) and peak <= {1:400,4:475,8:575}[n]*1024
        check(m['resourceScreen'] == ('WITHIN_LIMITS' if within else 'OVER_LIMIT'),
              'Unstable sample or resource verdict disagrees with measured counters')
        check(samples[-1]['frames']-samples[0]['frames']==m['renderedFrames']>0, 'Frame counter changed')
        if m['batteryNwhPerFrame'] is not None:
            start, end = samples[0].get("energyNwh"), samples[-1].get("energyNwh")
            check(all(s['deviceEvidence']['batteryPlugged']==0 for s in samples) and
                  type(start) is int and type(end) is int and start > end >= 0 and
                  math.isclose((start-end)/m['renderedFrames'], m['batteryNwhPerFrame']) and
                  math.isclose((start-end)*60000/wall, m['batteryNwhPerMinute']), 'Energy not supported')
        else:
            check(m.get('batteryNwhPerMinute') is None, 'Energy metrics disagree')
        details = telemetry(row)
        details.update(ownership)
        windows.append(details)
        dropped.append(details["dropped"])
        cpu.append(percent)
        energy.append(m['batteryNwhPerFrame'])
        limits.append(within)
    check(len(conditions)==1, 'Conditions changed')
    result.update(windowTelemetry=windows, withinCpuAndPss=all(limits) if result['bothOverlays'] else None,
                  observedCpuPct=cpu, observedDrops=dropped, energyAvailable=all(x and x>0 for x in energy))
    if mode == 'STEADY':
        check(len({row['startingThermal'] for row in rows})==1 and rows[0]['startingThermal']>=0,
              'Starting thermal state unmatched')
        if any("matchedAnchorMs" in r for r in rows):
            for index, row in enumerate(rows):
                anchor = row["matchedAnchorMs"]
                check(anchor == rows[index//6*6]["matchedAnchorMs"] and 0 <= row["positionMs"]-anchor <= 500,
                      "Steady window drift")
        result['cpuPctByPosition'] = [dict(feeds=order[i], **interval(cpu[i::6])) for i in range(6)]
        result['reverseMinusForwardPctPoints'] = {
            order[i]:interval([cpu[j+5-i]-cpu[j+i] for j in (0,6,12)]) for i in range(3)}
    return result


def compare(control, candidate, experiment="build"):
    """Compare repeat positions, never pool reversed order or impute missing power."""
    baseline, trial = audit(control), audit(candidate)
    mode = baseline["workload"]
    check(mode == trial["workload"] and mode in ("STEADY", "ENDURANCE", "RACE"), "Unmatched workload")
    check(experiment in ("build", "repeat", "overlays"), "Unknown experiment")
    visual = () if experiment == "overlays" else ("mapMode", "tower")
    for key in ("device", "tv", "contentId", "inputChannels", "playbackSpeed", "layout",
                "thermalAdaptation", "order", "replayDurationMs", *visual):
        check(control[key] is not None and control[key] == candidate[key], "Changed " + key)
    count = max(control["order"])
    check(len(set(control["inputChannels"][:count])) == count, "Missing channel identities")
    same = control["apkSha256"] == candidate["apkSha256"]
    check(same == (experiment != "build"), "Wrong APK comparison")
    if same:
        check(control["sourceSha"] == candidate["sourceSha"], "Identical APK, conflicting source")
    if experiment == "overlays":
        check(control["mapMode"] == "OFF" and control["tower"] is False and
              (candidate["mapMode"] != "OFF" or candidate["tower"] is True), "Need off versus enabled overlays")
    for run in (control,candidate):
        check(run["bothOverlays"] is (run["mapMode"] != "OFF" and run["tower"] is True), "Overlay mismatch")
    power = baseline["energyAvailable"] and trial["energyAvailable"]
    deltas = []
    for a, b in zip(control["resourceWindows"], candidate["resourceWindows"]):
        check(a.get("frameSource", "MEDIA3_OUTPUT") == b.get("frameSource", "MEDIA3_OUTPUT"),
              "Changed frame source")
        check(0 <= a["startingThermal"] == b["startingThermal"] <= 6 and a["sourceHeights"] == b["sourceHeights"]
              and a["requestedMs"] == b["requestedMs"], "Thermal or rendition mismatch")
        check(abs(a["positionMs"] - b["positionMs"]) <= 1000, "Replay positions differ by over 1 s")
        for key in ("networkTransports", "displayRefreshHz", "brightnessSetting", "brightnessMode", "batteryPlugged"):
            check(a["samples"][0]["deviceEvidence"][key] == b["samples"][0]["deviceEvidence"][key],
                  "Changed " + key)
        def values(row):
            m = row["metrics"]
            data = dict(cpuPctPoints=m["cpuPct"], peakPssKiB=m["peakPssKiB"],
                        framesPerSecond=1000*m["renderedFrames"]/m["wallMs"])
            if power:
                data["batteryNwhPerFrame"] = m["batteryNwhPerFrame"]
                data["batteryNwhPerMinute"] = m["batteryNwhPerMinute"]
            return data
        before, after = values(a), values(b)
        deltas.append({k: after[k]-before[k] for k in before})
    if mode != "STEADY":
        # A sustained run is a single matched observation. Keep censored
        # time-to-severe samples visible without inventing a paired delta.
        left, right = baseline["windowTelemetry"][0], trial["windowTelemetry"][0]
        for key in ("batteryRiseC", "firstSevereMs", "dropped", "pssDeltaKiB"):
            deltas[0][key] = None if None in (left[key], right[key]) else right[key]-left[key]
        return dict(experiment=experiment, workload=mode, physicalAcceptance="UNVERIFIED",
                    controlApk=control["apkSha256"], candidateApk=candidate["apkSha256"],
                    controlTelemetry=left, candidateTelemetry=right, pairedEnergyAvailable=power,
                    candidateMinusControl=deltas)
    return dict(experiment=experiment, physicalAcceptance="UNVERIFIED", controlApk=control["apkSha256"],
                candidateApk=candidate["apkSha256"], pairedEnergyAvailable=power,
                candidateMinusControl=[dict(position=i+1, feeds=control["order"][i],
                    **{k: interval([row[k] for row in deltas[i::6]]) for k in deltas[0]}) for i in range(6)])


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("report")
    parser.add_argument("candidate", nargs="?")
    parser.add_argument("--experiment", choices=("build","repeat","overlays"), default="build")
    args = parser.parse_args()
    if args.experiment != "build" and not args.candidate:
        parser.error("A paired comparison requires two reports")
    try:
        reports = []
        for path in filter(None, (args.report, args.candidate)):
            with open(path, encoding="utf8") as stream:
                reports.append(json.load(stream))
        print(json.dumps(compare(*reports, experiment=args.experiment) if len(reports)==2 else audit(reports[0]), indent=2, allow_nan=False))
    except (OSError, TypeError, KeyError, IndexError, ValueError) as error:
        sys.exit("UNVERIFIED "+str(error))
