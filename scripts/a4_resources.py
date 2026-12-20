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
        for row in rows:
            owners = row['owners']
            check(owners['localPlayers'] == owners['videoDecoders'] == 1 and
                  owners['audioTracks'] <= 1 and owners['audioDecoders'] <= 1, 'Check retained owners')
        pss = [r['device']['pssKiB'] for r in rows[::5]]
        check(min(pss) > 0, 'PSS unavailable')
        result.update(peakKiB=max(pss), settledDeltaKiB=statistics.median(pss[-3:])-statistics.median(pss[:3]),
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
    dropped = []
    for row in rows:
        m, samples, n = row['metrics'], row['samples'], row['feeds']
        check(len(samples) >= 3 and m['feeds'] == n, 'Missing observations')
        check(len(row['sourceHeights']) == n and all(x > 0 for x in row['sourceHeights'])
              and heights.setdefault(n,row['sourceHeights']) == row['sourceHeights'], 'Rendition changed')
        for i, sample in enumerate(samples):
            e = sample['deviceEvidence']
            check(e['networkValidated'] and e['networkTransports'] and e['displayRefreshHz'] > 0
                  and e['brightnessSetting'] >= 0 and e['batteryPlugged'] >= 0, 'Missing conditions')
            conditions.add((tuple(e['networkTransports']), e['displayRefreshHz'], e['brightnessSetting'],
                            e['brightnessMode'], e['batteryPlugged'], sample['thermalPlaybackAdaptation']))
            check(sample['owners']['videoDecoders'] == sample['owners']['localPlayers'] == 1 and sample['audioUnderruns'] == 0
                  and sample['pssKiB'] > 0, 'Playback or memory invalid')
            if i:
                prior = samples[i-1]
                dt = sample['elapsedMs'] - prior['elapsedMs']
                check(0 < dt <= 6500 and sample['processCpuMs'] >= prior['processCpuMs']
                      and (dt < 1000 or sample['frames'] > prior['frames']), 'Missing or stalled interval')
        wall = samples[-1]['elapsedMs'] - samples[0]['elapsedMs']
        check(wall == m['wallMs'] and wall >= row['requestedMs'] >=
              dict(STEADY=60000, SCREEN=12000, ENDURANCE=1800000, RACE=12000)[mode], 'Short observation')
        percent = (samples[-1]['processCpuMs'] - samples[0]['processCpuMs']) * 100 / wall
        peak = max(s['pssKiB'] for s in samples)
        check(math.isclose(percent,m['cpuPct']) and peak == m['peakPssKiB'], 'Invalid counters')
        check(m['resourceScreen'] in ('WITHIN_LIMITS','OVER_LIMIT'), 'Unstable sample')
        check(samples[-1]['frames']-samples[0]['frames']==m['renderedFrames']>0, 'Frame counter changed')
        if m['batteryNwhPerFrame'] is not None:
            check(all(s['deviceEvidence']['batteryPlugged']==0 for s in samples) and
                  math.isclose((samples[0]['energyNwh']-samples[-1]['energyNwh'])/m['renderedFrames'],
                               m['batteryNwhPerFrame']), 'Energy not supported')
        dropped.append(samples[-1].get('dropped'))
        cpu.append(percent)
        energy.append(m['batteryNwhPerFrame'])
        limits.append(percent <= (110 if n==1 else 130) and peak <= {1:400,4:475,8:575}[n]*1024)
    check(len(conditions)==1, 'Conditions changed')
    result.update(withinCpuAndPss=all(limits) if result['bothOverlays'] else None,
                  observedCpuPct=cpu, observedDrops=dropped, energyAvailable=all(x and x>0 for x in energy))
    if mode == 'STEADY':
        check(len({row['startingThermal'] for row in rows})==1 and rows[0]['startingThermal']>=0,
              'Starting thermal state unmatched')
        result['cpuPctByPosition'] = [dict(feeds=order[i], **interval(cpu[i::6])) for i in range(6)]
        result['reverseMinusForwardPctPoints'] = {
            order[i]:interval([cpu[j+5-i]-cpu[j+i] for j in (0,6,12)]) for i in range(3)}
    return result


def compare(control, candidate):
    """Compare repeat positions, never pool reversed order or impute missing power."""
    baseline, trial = audit(control), audit(candidate)
    check(baseline["workload"] == trial["workload"] == "STEADY", "Need two steady runs")
    for key in ("device", "tv", "contentId", "inputChannels", "playbackSpeed", "layout",
                "mapMode", "tower", "thermalAdaptation", "order", "replayDurationMs"):
        check(control[key] is not None and control[key] == candidate[key], "Changed " + key)
    check(len(set(control["inputChannels"][:8])) == 8, "Missing channel identities")
    check(control["apkSha256"] != candidate["apkSha256"], "Same APK")
    check(baseline["bothOverlays"] == trial["bothOverlays"] ==
          (control["mapMode"] != "OFF" and control["tower"] is True), "Overlay mismatch")
    power = baseline["energyAvailable"] and trial["energyAvailable"]
    deltas = []
    for a, b in zip(control["resourceWindows"], candidate["resourceWindows"]):
        check(a["startingThermal"] == b["startingThermal"] and a["sourceHeights"] == b["sourceHeights"]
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
            return data
        before, after = values(a), values(b)
        deltas.append({k: after[k]-before[k] for k in before})
    return dict(physicalAcceptance="UNVERIFIED", controlApk=control["apkSha256"],
                candidateApk=candidate["apkSha256"], pairedEnergyAvailable=power,
                candidateMinusControl=[dict(position=i+1, feeds=control["order"][i],
                    **{k: interval([row[k] for row in deltas[i::6]]) for k in deltas[0]}) for i in range(6)])


if __name__ == '__main__':
    if len(sys.argv) not in (2, 3):
        sys.exit("Usage: a4_resources.py REPORT [CANDIDATE]")
    try:
        reports = []
        for path in sys.argv[1:]:
            with open(path, encoding="utf8") as stream:
                reports.append(json.load(stream))
        print(json.dumps(compare(*reports) if len(reports)==2 else audit(reports[0]), indent=2, allow_nan=False))
    except (OSError, TypeError, KeyError, IndexError, ValueError) as error:
        sys.exit("UNVERIFIED "+str(error))
