"""Audit GrandVisor resource exports. Never infer a physical pass from a screen."""
import json
import math
from pathlib import Path
import re
import statistics
import sys
from zipfile import BadZipFile, ZipFile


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


CLOCK_FIELDS = ("measuredPositionMs", "endPositionMs", "remainingMs", "expectedAdvanceMs", "mediaAdvanceMs")
SAMPLE_CLOCK_FIELDS = ("mediaOwnerId", "mediaPositionMs", "mediaPlaying", "avcGeneration")


def verify_clock(report, row, wall):
    """Recompute the post-inventory playback interval independently of the exporter verdict."""
    check(row.get("clockVerified") is True and all(type(row.get(k)) is int for k in CLOCK_FIELDS),
          "Missing or unverified replay clock")
    start, end = row["measuredPositionMs"], row["endPositionMs"]
    duration = report.get("replayDurationMs")
    check(type(duration) is int and 0 <= start < end <= duration and row["remainingMs"] == duration - end,
          "Inconsistent replay positions")
    # Match the player's truncation to whole milliseconds at 1.5x.
    expected = int(wall * report["playbackSpeed"])
    advanced = end - start
    check(row["expectedAdvanceMs"] == expected and row["mediaAdvanceMs"] == advanced
          and abs(advanced - expected) <= 500, "Replay clock drift")
    if report["workload"] == "STEADY":
        anchor = row.get("matchedAnchorMs")
        check(type(anchor) is int and 0 <= start - anchor <= 500, "Measured start missed steady anchor")
    if report["workload"] == "RACE":
        check(row["remainingMs"] <= 5500, "Race observation ended early")
    return advanced - expected


def verify_sample_clock(report, row, ownership):
    """Check each observed programme position independently of the final media advance."""
    samples = row["samples"]
    owner = samples[0].get("mediaOwnerId")
    check(type(owner) is int and owner > 0, "Missing media clock owner")
    avc = ownership["frameSource"] == "AVC_MOVING_TEXTURE"
    if avc:
        check(ownership.get("avcProgrammeOwnerId") == owner, "Different AVC programme and clock owners")
    speed = report["playbackSpeed"]
    start = row["measuredPositionMs"]
    previous = start
    first_tick = prior_tick = samples[0]["elapsedMs"]
    worst_step = worst_total = 0
    for i, sample in enumerate(samples):
        check(type(sample.get("mediaOwnerId")) is int and sample["mediaOwnerId"] == owner
              and sample.get("mediaPlaying") is True, "Changed or stopped media clock owner")
        generation = sample.get("avcGeneration")
        if avc:
            check(type(generation) is int and generation == ownership["avcGeneration"],
                  "Changed AVC codec during sample")
        else:
            check(generation is None, "AVC generation on Media3 clock")
        tick, position = sample["elapsedMs"], sample.get("mediaPositionMs")
        check(type(tick) is int and tick >= 0 and type(position) is int
              and previous <= position <= report["replayDurationMs"], "Missing or reversed sample clock")
        check(i or position == start, "First sample differs from measured start")
        step = position - previous - int((tick - prior_tick) * speed)
        total = position - start - int((tick - first_tick) * speed)
        worst_step = max(worst_step, abs(step))
        worst_total = max(worst_total, abs(total))
        check(worst_step <= 500 and worst_total <= 500, "Sample clock drift or catch-up")
        prior_tick, previous = tick, position
    check(previous == row["endPositionMs"], "Last sample differs from measured end")
    return dict(mediaOwnerId=owner, maxAbsIntervalDriftMs=worst_step, maxAbsCumulativeDriftMs=worst_total)


AVC_CPU_STAGES = ("extract", "pack", "unpack", "i420", "render", "swap")


def avc_app_cpu(samples, window):
    """Cumulative app-thread counters published when each operation exits, including failures."""
    if not any("avcAppCpu" in sample for sample in samples):
        return None
    # The verified sample clock binds every point to the same programme
    # player and codec generation. Never splice counters across attempts.
    check(window["frameSource"] == "AVC_MOVING_TEXTURE" and "mediaOwnerId" in window
          and window["mediaOwnerId"] == window.get("avcProgrammeOwnerId"),
          "AVC CPU counters require a verified AVC sample clock")
    previous, first = {}, {}
    texture_previous = texture_first = None
    track_textures = any(isinstance(s.get("avcAppCpu"), dict) and "textureTransfer" in s["avcAppCpu"]
                         for s in samples)
    available = True
    for sample in samples:
        receipt = sample.get("avcAppCpu")
        check(isinstance(receipt, dict) and receipt.get("scope") == "APP_THREAD_CPU"
              and type(receipt.get("available")) is bool, "Missing or invalid AVC CPU sample")
        check(available or not receipt["available"], "AVC CPU clock availability reset")
        available = receipt["available"]
        if track_textures:
            transfer = receipt.get("textureTransfer")
            keys = ("bytes", "uploads", "reuses")
            check(isinstance(transfer, dict) and all(type(transfer.get(k)) is int
                  and 0 <= transfer[k] < 2**63 for k in keys), "Invalid AVC texture transfer")
            current = tuple(transfer[k] for k in keys)
            if texture_previous is not None:
                check(all(a >= b for a, b in zip(current, texture_previous))
                      and (current[0] == texture_previous[0] or current[1] > texture_previous[1]),
                      "AVC texture transfer reset or changed without an upload")
            else:
                texture_first = current
            texture_previous = current
        for stage in AVC_CPU_STAGES:
            counter = receipt.get(stage)
            check(isinstance(counter, dict) and all(type(counter.get(k)) is int and 0 <= counter[k] < 2**63
                  for k in ("cpuNs", "calls")), "Invalid AVC CPU counter for " + stage)
            ns, calls = counter["cpuNs"], counter["calls"]
            prior_ns, prior_calls = previous.get(stage, (0, 0))
            check(ns >= prior_ns and calls >= prior_calls and (ns == prior_ns or calls > prior_calls),
                  "AVC CPU counters reset or changed without a call for " + stage)
            previous[stage] = ns, calls
            first.setdefault(stage, (ns, calls))
    # These intervals cannot be added to process CPU. Neither a render nor
    # a swap measures GPU execution, decoder execution or wall-clock waits.
    deltas = {}
    for stage, (ns, calls) in previous.items():
        start_ns, start_calls = first[stage]
        deltas[stage] = dict(calls=calls-start_calls, cpuNs=ns-start_ns if available else None)
    result = dict(scope="APP_THREAD_CPU", available=available, deltas=deltas,
                codecExecution="NOT_MEASURED", gpuExecution="NOT_MEASURED")
    if texture_previous is not None:
        result["textureTransfer"] = {key: end - start for key, start, end in zip(keys, texture_first, texture_previous)}
    return result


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


def resource_thread_cpu(row):
    evidence = row.get("threadCpuEvidence")
    if not isinstance(evidence, dict) or evidence.get("scope") != "MATCHED_THREAD_SCHEDSTAT_ENDPOINTS_NOT_WALL_OR_GPU":
        return None
    first = row["samples"][0]["elapsedMs"]
    last = row["samples"][-1]["elapsedMs"]
    start = evidence.get("startElapsedMs")
    end = evidence.get("endElapsedMs")
    if (type(start) is not int or type(end) is not int or not first <= start < last <= end
            or evidence.get("windowStartElapsedMs") != first or evidence.get("windowEndElapsedMs") != last):
        return dict(status="UNMATCHED_ENDPOINTS")
    roles = evidence.get("roleTotalsMatchedOnly")
    if not isinstance(roles, list) or not all(isinstance(role, dict)
            and isinstance(role.get("role"), str) and re.fullmatch(r"[A-Z_0-9]+", role["role"])
            and all(type(role.get(key)) is int and role[key] >= 0 for key in ("matchedThreads", "cpuNs", "runQueueNs"))
            for role in roles) or len({role["role"] for role in roles}) != len(roles):
        return dict(status="INVALID_ROLE_TOTALS")
    return dict(status="MATCHED_THREADS_ONLY", startOffsetMs=start-first, endOffsetMs=end-last,
                durationMs=end-start, roles=roles)


AVC_PROGRAMME_FIELDS = ("detachedAvcProgramme", "avcProgrammeVisible", "avcProgrammeOwnerId")


def avc_programme(samples):
    # Older exports only support the original visible programme. Absence
    # cannot establish a detached clock owner or a stable player identity.
    if not any(k in s for s in samples for k in AVC_PROGRAMME_FIELDS):
        return dict(avcProgrammeEvidence="UNVERIFIED_LEGACY")
    detached = samples[0].get("detachedAvcProgramme")
    owner = samples[0].get("avcProgrammeOwnerId")
    check(type(detached) is bool and type(owner) is int and owner > 0, "Missing AVC programme owner")
    for s in samples:
        check(s.get("detachedAvcProgramme") is detached and s.get("avcProgrammeVisible") is (not detached)
              and type(s.get("avcProgrammeOwnerId")) is int and s["avcProgrammeOwnerId"] == owner,
              "Missing or changed AVC programme evidence")
        if detached:
            check(s["owners"].get("audioDecoders") == 1 and s["owners"].get("audioTracks") == 1,
                  "Detached AVC programme missing audio owner")
    return dict(avcProgrammeEvidence="OBSERVED", detachedAvcProgramme=detached,
                avcProgrammeVisible=not detached, avcProgrammeOwnerId=owner)


def frame_ownership(row):
    """Keep Media3 output counts separate from advancing AVC texture updates."""
    source = row.get("frameSource", "MEDIA3_OUTPUT")
    samples = row["samples"]
    if source == "MEDIA3_OUTPUT":
        check(row.get("avcGeneration") is None and all(
            s.get("avcGaps") is None and s.get("avcProgrammeOwnerId") is None
            and all(s.get(k) is None or s[k] is False for k in ("detachedAvcProgramme", "avcProgrammeVisible"))
            and all(type(s.get(k, 0)) is int and s.get(k, 0) == 0
            for k in ("parkedAvcPlayers", "avcDescriptors")) for s in samples),
            "Unexpected AVC ownership on Media3 output")
        if any("parkedArchivePlayers" in s for s in samples):
            identities = None
            peak_free = 0
            for sample in samples:
                parked = sample.get("parkedArchivePlayers")
                check(isinstance(parked, list) and len(parked) < row["feeds"], "Missing or excessive parked archive owners")
                ids = set()
                for player in parked:
                    check(isinstance(player, dict), "Invalid parked archive owner")
                    owner = player.get("id")
                    check(type(owner) is int and owner > 0 and owner not in ids and owner != sample.get("mediaOwnerId")
                          and player.get("output") == "UNATTACHED" and player.get("playing") is False
                          and all(type(player.get(k)) is int and player[k] == 0 for k in
                                  ("mediaItems", "inUseBytes", "videoDecoders", "audioDecoders", "audioTracks"))
                          and type(player.get("freeBytes")) is int and player["freeBytes"] >= 0,
                          "Parked archive owner is active, unverified or duplicated")
                    ids.add(owner)
                if identities is None:
                    identities = ids
                check(ids == identities, "Parked archive owners changed during measurement")
                peak_free = max(peak_free, sum(player["freeBytes"] for player in parked))
            return dict(frameSource=source, parkedArchivePlayers=len(identities), parkedArchivePeakFreeBytes=peak_free)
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
    programme = avc_programme(samples)
    visible = 0 if programme.get("detachedAvcProgramme") else 1
    check(parked + descriptors + visible == row["feeds"], "Unaccounted AVC standby")
    return dict(frameSource=source, avcGeneration=generation, parkedAvcPlayers=parked,
                avcDescriptors=descriptors, avcGapsAtStart=gaps, **programme)


def resource_video_route(row, frame_source):
    route = row.get("videoRoute")
    atlas = row.get("installedAtlas")
    if "videoRoute" not in row:
        check(atlas is None, "Atlas without a resource video route")
        return {"videoRoute": "UNVERIFIED_LEGACY"}
    if frame_source == "AVC_MOVING_TEXTURE":
        check(route == frame_source and atlas is None, "Invalid AVC resource video route")
    elif route == "MEDIA3_DIRECT":
        check(row["feeds"] == 1 and atlas is None, "Direct video unexpectedly has multiple feeds or an atlas")
    else:
        check(route == "MEDIA3_ATLAS" and isinstance(atlas, dict), "Missing Media3 atlas route")
        check(type(atlas.get("slots")) is int and atlas["slots"] == row["feeds"], "Atlas encodes a different feed count")
        for axis in ("Width", "Height"):
            display, coded = atlas.get("display" + axis), atlas.get("coded" + axis)
            check(type(display) is int and type(coded) is int and 0 < display <= coded, "Invalid atlas dimensions")
    return dict(videoRoute=route, installedAtlas=atlas)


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
    # These charges describe admission control. Never add them to resident
    # memory. Historical high-water marks can grow without a leak.
    reserved = {}
    fields = ("optionalReservedBytes", "optionalPeakReservedBytes",
              "mandatoryReservedBytes", "mandatoryPeakReservedBytes")
    if any(k in sample for sample in samples for k in fields):
        for k in fields:
            check(all(type(sample.get(k)) is int and sample[k] >= 0 for sample in samples),
                  "Missing or invalid reservation counter")
        for lane in ("optional", "mandatory"):
            held = [sample[lane + "ReservedBytes"] for sample in samples]
            peak = [sample[lane + "PeakReservedBytes"] for sample in samples]
            check(peak == sorted(peak) and all(a <= b for a, b in zip(held, peak)),
                  "Inconsistent reservation peak")
            reserved[lane] = dict(first=held[0], last=held[-1], processPeak=peak[-1],
                                  activeSamples=sum(v > 0 for v in held),
                                  allLastThreeActive=all(held[-3:]))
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
                retirementFlags=issues, risingSeries=rising, ownerSeries=details,
                admissionForecastBytes=reserved or None)


def overlay_evidence(report):
    both = report.get("bothOverlays")
    check("bothOverlays" not in report or type(both) is bool, "Invalid combined overlay flag")
    if "mapMode" not in report and "tower" not in report:
        # A combined flag alone cannot establish the workload for the ceilings.
        return None
    mode, tower = report.get("mapMode"), report.get("tower")
    check(mode in ("TRACK", "EDGE", "PIT", "OFF") and type(tower) is bool, "Invalid overlay configuration")
    check(both is (mode != "OFF" and tower), "Overlay mismatch")
    return both


def thermal_evidence(report, samples):
    # Old cycle exports may lack policy observations altogether. A partial
    # export or a contradictory sample must never be interpreted as legacy.
    declared = report.get("thermalAdaptation")
    check("thermalAdaptation" not in report or type(declared) is bool, "Invalid thermal adaptation header")
    generation = report.get("thermalPolicyGenerationNs")
    if "thermalPolicyGenerationNs" in report:
        check(type(generation) is int and generation > 0 and samples, "Invalid thermal policy generation")
    if (report["workload"] == "CYCLES" and declared is None
            and not any("thermalPlaybackAdaptation" in sample for sample in samples)):
        return "UNVERIFIED_LEGACY"
    previous = None
    sample_generation = generation
    stamped = generation is not None or any("thermalPolicyGenerationNs" in sample for sample in samples)
    for sample in samples:
        observed = sample.get("thermalPlaybackAdaptation")
        check(type(observed) is bool, "Missing or invalid thermal adaptation sample")
        check(declared is None or observed is declared, "Thermal adaptation differs from declared policy")
        check(previous is None or observed is previous, "Thermal adaptation changed during sampling")
        if stamped:
            observed_generation = sample.get("thermalPolicyGenerationNs")
            check(type(observed_generation) is int and observed_generation > 0, "Missing thermal policy generation")
            check(sample_generation is None or observed_generation == sample_generation,
                  "Thermal policy generation changed during sampling")
            sample_generation = observed_generation
        previous = observed
    return "UNVERIFIED_LEGACY" if declared is None else "VERIFIED"


HUD_STATES = {(False, False): "OFF", (True, False): "MAP", (False, True): "TOWER", (True, True): "BOTH"}
HUD_MATCH_FIELDS = ("routeEvidence", "displayEvidence", "thermal", "targetMeasurementStartMs")
HUD_RAW_FIELDS = ("cell", "feeds", "block", "map", "tower", "result", "playbackSpeed", "detailedObserver",
                  "durationMs", "cpuMs", "windowStartElapsedMs", "windowEndElapsedMs", "advancedMs",
                  "geometryVerdict", "targetMeasurementStartMs", "requestedWindowMs")


def verify_hud_window(report, summary, envelope):
    """Cross-check a HUD cell against its separately exported observations."""
    check(isinstance(envelope, dict) and envelope.get("kind") == "OVERLAY_CPU_WINDOW"
          and all(envelope.get(key) == report[key] for key in ("run", "sourceSha", "apkSha256", "device"))
          and envelope.get("orderSeed") == report.get("orderSeed", report["run"]),
          "Raw HUD window belongs to a different run, schedule or candidate")
    raw = envelope.get("window")
    check(isinstance(raw, dict) and all(raw.get(key) == summary.get(key) and key in raw and key in summary
                                     for key in HUD_RAW_FIELDS), "Raw HUD window differs from the summary")
    check(raw["windowStartMediaMs"] - raw["targetMeasurementStartMs"] == summary["startOffsetMs"],
          "Raw HUD start differs from the summary")

    owners = raw["overlayWork"]["owners"]
    check(isinstance(owners, list) and all(isinstance(owner, dict) and isinstance(owner.get("owner"), str)
          and type(owner.get("samples")) is int and owner["samples"] >= 0 for owner in owners),
          "Invalid raw HUD owner counters")
    active = [owner["owner"] for owner in owners if owner["samples"]]
    check(any(any(marker in owner for marker in ("track", "map", "edge")) for owner in active) is summary["map"]
          and any("tower" in owner for owner in active) is summary["tower"], "Raw HUD work differs from the summary")

    samples = raw["systemSamples"]
    check(isinstance(samples, list) and samples and all(isinstance(sample, dict) for sample in samples),
          "Missing raw HUD system samples")
    pss = [sample["pssKiB"] for sample in samples if type(sample.get("pssKiB")) is int and sample["pssKiB"] > 0]
    check(len(pss) == summary["observedPssSamples"] and max(pss, default=None) == summary["peakSampledProcessPssKiB"],
          "Raw HUD PSS differs from the summary")
    thermal = {sample.get("thermalStatus") for sample in samples}
    check(thermal == set(summary["observedThermalStatuses"]), "Raw HUD thermal readings differ from the summary")
    policy = summary["thermal"] != "OFF"
    check(all(sample.get("thermalPlaybackAdaptation") is policy for sample in samples)
          and (not policy or thermal == {summary["thermal"]}), "Raw HUD thermal policy differs from the summary")
    evidence = [sample.get("deviceEvidence") for sample in samples]
    evidence = [item if isinstance(item, dict) else {} for item in evidence]
    detail = {}
    endpoints = raw.get("threadCpuEvidence")
    if endpoints is not None:
        check(isinstance(endpoints, dict) and endpoints == summary.get("threadCpuEvidence"),
              "Raw HUD thread endpoints differ from the summary")
        detail["threadCpuEvidence"] = endpoints
    frames = raw.get("uniqueComposedFrameSubmissions")
    if type(frames) is int and frames >= 0:
        detail["uniqueAppFrameSubmissionsPerSecond"] = frames * 1000.0 / raw["durationMs"]
    for key in ("graphicsPssKiB", "javaHeapPssKiB", "nativeHeapPssKiB"):
        values = [item.get(key) for item in evidence]
        values = [value for value in values if type(value) is int and value >= 0]
        if values:
            detail[key] = dict(minimum=min(values), maximum=max(values), samples=len(values))
    art = [item.get("artCumulative") for item in evidence]
    if len(art) >= 2 and all(isinstance(item, dict) for item in art):
        for key in ("bytes-allocated", "bytes-freed", "gc-count"):
            values = [item.get(key) for item in art]
            if all(type(value) is int and value >= 0 for value in values) and values == sorted(values):
                detail.setdefault("artDeltaBetweenSamples", {})[key] = values[-1] - values[0]
    return thermal, detail


def audit_hud_screen(report, raw_windows=None):
    """Reconcile the short-screen summary without treating it as steady-state evidence."""
    check(report.get("schema") == 5 and report.get("measurementScope") == "SCREENING_ONLY"
          and report.get("windowMs") == 12000, "Unknown HUD screen schema or duration")
    check(report.get("result") == "COMPLETE" and report.get("restoredOriginalSelectionAndVisualMode") is True,
          "Incomplete or unrestored HUD screen")
    network = report.get("networkAtStart")
    check(report.get("networkRouteStable") is True and isinstance(network, dict) and network.get("validated") is True,
          "Unverified HUD network")
    check(all(isinstance(report.get(key), str) and re.fullmatch(f"[0-9a-f]{{{size}}}", report[key])
              for key, size in (("sourceSha", 40), ("apkSha256", 64)))
          and type(report.get("contentId")) is int and report["contentId"] > 0
          and type(report.get("run")) is int and report["run"] > 0
          and isinstance(report.get("device"), str) and report["device"].strip()
          and type(report.get("tv")) is bool, "Missing HUD build, replay or device identity")
    speed = report.get("playbackSpeed")
    check(type(speed) in (int, float) and speed in (1, 1.5), "Unknown HUD replay speed")
    feeds = report.get("screenFeeds", 4)
    check(type(feeds) is int and feeds in (1, 4, 8), "Unknown HUD screen feed count")
    order_seed = report.get("orderSeed", report["run"])
    check(type(order_seed) is int and order_seed in (report["run"], report["contentId"]),
          "HUD overlay order seed does not identify the run or replay")
    rows = report["cells"]
    check(isinstance(rows, list) and len(rows) == 4 and all(isinstance(row, dict) for row in rows),
          "A short HUD screen needs four overlay windows")
    reference = tuple(rows[0].get(key) for key in HUD_MATCH_FIELDS)
    check(isinstance(reference[0], str) and reference[0].strip()
          and isinstance(reference[1], str) and reference[1].strip()
          and (reference[2] == "OFF" or type(reference[2]) is int and reference[2] in range(4))
          and type(reference[3]) is int and reference[3] >= 0, "Unverified HUD comparison conditions")
    observed = {}
    raw_windows = raw_windows or {}
    verified_thermal = {}
    raw_resource_observations = {}
    last_end = 0
    for index, row in enumerate(rows, 1):
        state = (row.get("map"), row.get("tower"))
        check(all(type(flag) is bool for flag in state), "Missing HUD overlay state")
        name = HUD_STATES[state]
        check(name not in observed, "Duplicate HUD overlay state")
        check(type(row.get("feeds")) is int and row["feeds"] == feeds and type(row.get("block")) is int and row["block"] == 0
              and row.get("requestedWindowMs") == report["windowMs"]
              and type(row.get("playbackSpeed")) in (int, float) and row["playbackSpeed"] == speed
              and row.get("detailedObserver") is False
              and tuple(row.get(key) for key in HUD_MATCH_FIELDS) == reference, "Unmatched HUD comparison conditions")
        check(row.get("result") == "OBSERVED" and row.get("qualification") == "QUALIFIED_INTERNAL"
              and row.get("geometryVerdict") == "PASS" and row.get("mapWorkObserved") is state[0]
              and row.get("towerWorkObserved") is state[1], "Unverified HUD geometry or overlay work")
        start, end, wall, cpu, advance, offset = (row.get(key) for key in (
            "windowStartElapsedMs", "windowEndElapsedMs", "durationMs", "cpuMs", "advancedMs", "startOffsetMs"))
        check(all(type(value) is int for value in (start, end, wall, cpu, advance, offset))
              and start >= last_end and end-start == wall and wall >= report["windowMs"]-250 and cpu >= 0
              and abs(offset) <= 500 and abs(advance-wall*speed) <= max(500, wall*speed*.02),
              "Inconsistent HUD sampling or playback clock")
        cpu_percent = 100.0 * cpu / wall
        check(type(row.get("cpuPercentOneCore")) in (int, float)
              and math.isclose(row["cpuPercentOneCore"], cpu_percent, abs_tol=1e-6), "HUD CPU differs from elapsed counters")
        samples, pss = row.get("observedPssSamples"), row.get("peakSampledProcessPssKiB")
        check(type(samples) is int and samples >= 0
              and (pss is None if samples == 0 else type(pss) is int and pss > 0), "Inconsistent HUD process PSS samples")
        observed[name] = dict(cpuPercentOneCore=cpu_percent, peakSampledProcessPssKiB=pss, observedPssSamples=samples)
        if index in raw_windows:
            verified_thermal[name], raw_resource_observations[name] = verify_hud_window(report, row, raw_windows[index])
        last_end = end

    effects = report.get("cpuEffects")
    check(isinstance(effects, list) and len(effects) == 3 and all(isinstance(row, dict) for row in effects)
          and {row.get("overlay") for row in effects} == {"MAP", "TOWER", "BOTH"}, "Missing HUD comparisons")
    deltas = {name: point["cpuPercentOneCore"] - observed["OFF"]["cpuPercentOneCore"]
              for name, point in observed.items() if name != "OFF"}
    for effect in effects:
        check(effect.get("matched") is True and type(effect.get("feeds")) is int and effect["feeds"] == feeds
              and type(effect.get("block")) is int
              and effect["block"] == 0 and type(effect.get("cpuPercentagePointDelta")) in (int, float)
              and math.isclose(effect["cpuPercentagePointDelta"],
                  deltas[effect["overlay"]], abs_tol=1e-6), "HUD CPU effect differs from recomputed difference")
    all_raw = len(verified_thermal) == len(rows)
    thermal = set().union(*verified_thermal.values())
    thermal_match = ("UNVERIFIED" if not all_raw or any(type(value) is not int or value not in range(7) for value in thermal)
                     else "STABLE" if len(thermal) == 1 else "CHANGED")
    return dict(workload="HUD_SCREEN", feeds=feeds, measurementScope="SCREENING_ONLY", physicalAcceptance="UNVERIFIED",
                identity={key: report[key] for key in ("sourceSha", "apkSha256", "device", "tv", "contentId", "playbackSpeed")},
                overlayOrder=list(observed), windows=observed, cpuPercentagePointsVsOff=deltas,
                reconciledRawWindows=list(verified_thermal), thermalSampleMatch=thermal_match,
                rawResourceObservations=raw_resource_observations)


def audit(report, raw_windows=None, *, describe_confounds=False):
    check(isinstance(report, dict), "A4 report must be a JSON object")
    if report.get("kind") == "A4_HUD_SCREEN":
        return audit_hud_screen(report, raw_windows)
    check(report['kind'] == 'A4_RESOURCES' and report['result'] == 'Resource sampling completed'
          and report['restoredOriginalSelectionAndVisualMode'] is True, 'Incomplete or unrestored')
    check(all(report.get(k) for k in ('device', 'contentId', 'sourceSha', 'apkSha256')), 'Missing identity')
    check(type(report['playbackSpeed']) in (int, float) and report['playbackSpeed'] in (1, 1.5), 'Unknown speed')
    rows = report['resourceWindows']
    mode = report['workload']
    check(report.get('resourceSchema') == 1, 'Unknown resource schema')
    both = overlay_evidence(report)
    result = dict(workload=mode, physicalAcceptance='UNVERIFIED',
                  bothOverlays=both, overlayEvidence="UNVERIFIED_LEGACY" if both is None else "VERIFIED",
                  coolingPauses=len(report.get('thermalCheckpoints', [])))
    if mode == 'CYCLES':
        check(all(isinstance(row.get('device'), dict) for row in rows[::5]), 'Missing cycle device sample')
    device_samples = ([r['device'] for r in rows if 'device' in r] if mode == 'CYCLES'
                      else [sample for row in rows for sample in row['samples']])
    result["thermalAdaptationEvidence"] = thermal_evidence(report, device_samples)
    epoch = report.get('resourceNetworkEpoch')
    scoped = 'resourceNetworkEpoch' in report or any(
        'defaultNetworkEpoch' in s.get('deviceEvidence', {}) for s in device_samples)
    if scoped:
        check(type(epoch) is int and epoch > 0 and device_samples, 'Missing resource network epoch')
        for sample in device_samples:
            network = sample.get('deviceEvidence') or {}
            observed = network.get('defaultNetworkEpoch')
            check(type(observed) is int and observed == epoch and network.get('networkValidated') is True,
                  'Resource network changed or became unverified')
    result['networkEpochEvidence'] = 'VERIFIED' if scoped else 'UNVERIFIED_LEGACY'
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
    # Legacy reports lack the post-inventory position. Never downgrade a
    # partially populated modern export to the legacy interpretation.
    measured = any(any(k in row for k in (*CLOCK_FIELDS, "clockVerified")) for row in rows)
    result["clockEvidence"] = "VERIFIED" if measured else "UNVERIFIED_LEGACY"
    sampled = "sampleClockVersion" in report or any(
        k in sample for row in rows for sample in row["samples"] for k in SAMPLE_CLOCK_FIELDS)
    if sampled:
        check(type(report.get("sampleClockVersion")) is int and report["sampleClockVersion"] == 1
              and measured, "Incomplete or unsupported sample clock evidence")
    result["sampleClockEvidence"] = "VERIFIED" if sampled else "UNVERIFIED_LEGACY"
    frame_sources = {}
    dropped = []
    routes = set()
    windows = []
    condition_fields = ("networkTransports", "displayRefreshHz", "brightnessSetting", "brightnessMode", "batteryPlugged")
    for index, row in enumerate(rows, 1):
        window_conditions = set()
        m, samples, n = row['metrics'], row['samples'], row['feeds']
        check(len(samples) >= 3 and m['feeds'] == n, 'Missing observations')
        check(len(row['sourceHeights']) == n and all(x > 0 for x in row['sourceHeights'])
              and heights.setdefault(n,row['sourceHeights']) == row['sourceHeights'], 'Rendition changed')
        ownership = frame_ownership(row)
        video_route = resource_video_route(row, ownership["frameSource"])
        source = ownership["frameSource"], ownership.get("detachedAvcProgramme", False), video_route
        check(frame_sources.setdefault(n, source) == source, "Frame source or programme route changed between repeats")
        parked = ownership.get("parkedAvcPlayers", ownership.get("parkedArchivePlayers", 0))
        generation = owner_generation(samples[0]['owners'], parked=parked)
        for i, sample in enumerate(samples):
            route = sample['owners'].get('rustSelectionEnabled')
            check('rustSelectionEnabled' not in sample['owners'] or type(route) is bool, 'Invalid Rust route')
            routes.add(route)
            check(len(routes) == 1, 'Rust route changed during sampling')
            e = sample['deviceEvidence']
            check(e['networkValidated'] and e['networkTransports'] and e['displayRefreshHz'] > 0
                  and e['brightnessSetting'] >= 0 and e['batteryPlugged'] >= 0, 'Missing conditions')
            window_conditions.add((tuple(e["networkTransports"]), *(e[key] for key in condition_fields[1:])))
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
        if measured:
            details["clockDriftMs"] = verify_clock(report, row, wall)
        if sampled:
            details.update(verify_sample_clock(report, row, ownership))
        details.update(ownership)
        details.update(video_route)
        thread_cpu = resource_thread_cpu(row)
        if thread_cpu is not None:
            details["threadCpuEvidence"] = thread_cpu
        stages = avc_app_cpu(samples, details)
        if stages is not None:
            details["avcAppCpu"] = stages
        conditions.update(window_conditions)
        if describe_confounds:
            details.update(window=index, feeds=n, wallMs=wall, cpuPct=percent, peakPssKiB=peak,
                           framesPerSecond=m["renderedFrames"]*1000/wall, resourceScreen=m["resourceScreen"],
                           startingThermal=row["startingThermal"],
                           sampledConditions=[dict(zip(condition_fields, value)) for value in sorted(window_conditions)])
        windows.append(details)
        dropped.append(details["dropped"])
        cpu.append(percent)
        energy.append(m['batteryNwhPerFrame'])
        limits.append(within)
    confounds = []
    if len(conditions) != 1:
        changed = [key for index, key in enumerate(condition_fields) if len({row[index] for row in conditions}) > 1]
        confounds.append("Conditions changed" + (": " + ", ".join(changed) if changed else ""))
    result.update(windowTelemetry=windows, withinCpuAndPss=all(limits) if result['bothOverlays'] else None,
                  observedCpuPct=cpu, observedDrops=dropped, energyAvailable=all(x and x>0 for x in energy))
    if mode == 'STEADY':
        if len({row['startingThermal'] for row in rows}) != 1 or rows[0]['startingThermal'] < 0:
            confounds.append("Starting thermal state unmatched")
        if any("matchedAnchorMs" in r for r in rows):
            for index, row in enumerate(rows):
                anchor = row["matchedAnchorMs"]
                check(anchor == rows[index//6*6]["matchedAnchorMs"] and 0 <= row["positionMs"]-anchor <= 500,
                      "Steady window drift")
    if confounds:
        check(describe_confounds, confounds[0])
        return dict(result, measurementScope="UNMATCHED_DIAGNOSTIC", confounds=confounds, withinCpuAndPss=None)
    if mode == 'STEADY':
        result['cpuPctByPosition'] = [dict(feeds=order[i], **interval(cpu[i::6])) for i in range(6)]
        result['reverseMinusForwardPctPoints'] = {
            order[i]:interval([cpu[j+5-i]-cpu[j+i] for j in (0,6,12)]) for i in range(3)}
    return result


def independent_runs(control, candidate):
    if control == candidate:
        return False
    runs = control.get("run"), candidate.get("run")
    if any(run is None for run in runs):
        return True
    return runs[0] != runs[1] or control.get("bootCount") != candidate.get("bootCount")


def hud_pair_conditions(raw_windows):
    conditions = set()
    for envelope in raw_windows.values():
        for sample in envelope["window"]["systemSamples"]:
            evidence = sample.get("deviceEvidence")
            if not isinstance(evidence, dict) or evidence.get("networkValidated") is not True:
                return None
            transports = evidence.get("networkTransports")
            if not isinstance(transports, list) or not transports or not all(isinstance(t, str) and t for t in transports):
                return None
            settings = tuple(evidence.get(k) for k in ("brightnessSetting", "brightnessMode", "batteryPlugged",
                                                         "displayId", "displayModeId"))
            refresh = evidence.get("displayRefreshHz")
            power_save = evidence.get("powerSaveMode")
            if not (all(type(value) is int and value >= 0 for value in settings) and type(power_save) is bool
                    and type(refresh) in (int, float) and math.isfinite(refresh) and refresh > 0):
                return None
            conditions.add((tuple(sorted(transports)), *settings, refresh, power_save))
    return conditions


def hud_clear_output(raw_windows, path, feeds, require_single_decoder=False):
    """Verify observed clear atlas output and its geometry across a short HUD screen."""
    shapes = set()
    for envelope in raw_windows.values():
        window = envelope["window"]
        snapshots = [window.get("start"), *window.get("samples", []), window.get("end")]
        generations = set()
        for sample in snapshots:
            if not isinstance(sample, dict) or any(sample.get(key) != value for key, value in (
                    ("route", "CLEAR_FINITE"), ("videoProtection", "CLEAR"),
                    ("presentationPath", path), ("decodedAtlasSourceCount", feeds))):
                return None
            if require_single_decoder and not all(type(sample.get(key)) is int and sample[key] == 1
                                                  for key in ("feedCount", "localActiveVideoDecoders")):
                return None
            generation = sample.get("installedAtlasGeneration")
            if type(sample.get("decodedAtlasSourceCount")) is not int or type(generation) is not int or generation <= 0:
                return None
            generations.add(generation)
            display = tuple(sample.get("display" + axis) for axis in ("Width", "Height"))
            coded = tuple(sample.get("coded" + axis) for axis in ("Width", "Height"))
            if not all(type(d) is int and type(c) is int and 0 < d <= c for d, c in zip(display, coded)):
                return None
            shapes.add((display, coded))
        if len(generations) != 1:
            return None
    return next(iter(shapes)) if len(shapes) == 1 else None


def hud_direct_dimensions(raw_windows, path):
    dimensions = set()
    for envelope in raw_windows.values():
        window = envelope["window"]
        for sample in (window.get("start"), *window.get("samples", []), window.get("end")):
            if not isinstance(sample, dict) or any(key not in sample or sample[key] != value for key, value in (
                    ("route", "DIRECT_REPLAY"), ("videoProtection", "CLEAR"), ("presentationPath", path),
                    ("decodedAtlasSourceCount", None), ("installedAtlasGeneration", None),
                    ("feedCount", 1), ("localActiveVideoDecoders", 1))):
                return None
            if not all(type(sample[key]) is int for key in ("feedCount", "localActiveVideoDecoders")):
                return None
            size = sample.get("outputWidth"), sample.get("outputHeight")
            if not all(type(value) is int and value > 0 for value in size):
                return None
            dimensions.add(size)
    return next(iter(dimensions)) if len(dimensions) == 1 else None


def compare_hud_screens(control, candidate, baseline, trial, control_raw, candidate_raw, experiment):
    check(experiment in ("build", "repeat", "video-output", "single-feed-route"),
          "Compare complete HUD screens by build, repeat, video output or single-feed route")
    check(independent_runs(control, candidate), "Comparison requires distinct captures")
    same_apk = control["apkSha256"] == candidate["apkSha256"]
    check(same_apk == (experiment != "build"), "Wrong APK comparison")
    if same_apk:
        check(control["sourceSha"] == candidate["sourceSha"], "Identical APK, conflicting source")

    candidate_cells = {(row["map"], row["tower"]): row for row in candidate["cells"]}
    pairs = [(row, candidate_cells[row["map"], row["tower"]]) for row in control["cells"]]
    start_deltas = [abs((right["targetMeasurementStartMs"] + right["startOffsetMs"])
                        - (left["targetMeasurementStartMs"] + left["startOffsetMs"])) for left, right in pairs]
    reasons = []
    if baseline["feeds"] != trial["feeds"]:
        reasons.append("Feed count differs")
    for key in ("device", "tv", "contentId", "playbackSpeed", "windowMs", "networkAtStart"):
        if control[key] != candidate[key]:
            reasons.append("Changed " + key)
    for key in ("layout", "profile"):
        if not control.get(key) or control[key] != candidate.get(key):
            reasons.append("Changed or unverified " + key)
    if baseline["overlayOrder"] != trial["overlayOrder"]:
        reasons.append("Overlay order differs")
    route_experiment = experiment in ("video-output", "single-feed-route")
    route_keys = ("displayEvidence", "thermal") if route_experiment else (
        "routeEvidence", "displayEvidence", "thermal")
    for key in route_keys:
        if control["cells"][0][key] != candidate["cells"][0][key]:
            reasons.append("Changed " + key)
    routes = [r["cells"][0]["routeEvidence"].split("|", 3) for r in (control, candidate)]
    if experiment == "video-output":
        paths = ("COMPOSED_TEXTURE_VIEW", "COMPOSED_SURFACE_VIEW")
        if (control.get("clearSurfaceRequested") is not False or candidate.get("clearSurfaceRequested") is not True
                or any(len(route) != 4 or route[:2] != ["CLEAR_FINITE", path] for route, path in zip(routes, paths))):
            reasons.append("Expected a clear TextureView control and a clear SurfaceView candidate")
        elif routes[0][2:] != routes[1][2:]:
            reasons.append("Changed display or source renditions")
    elif experiment == "single-feed-route":
        valid_paths = {(f"DIRECT_{surface}", f"COMPOSED_{surface}") for surface in ("TEXTURE_VIEW", "SURFACE_VIEW")}
        paths = tuple(route[1] if len(route) == 4 else "" for route in routes)
        if (baseline["feeds"] != 1 or trial["feeds"] != 1 or paths not in valid_paths
                or [route[0] for route in routes] != ["DIRECT_REPLAY", "CLEAR_FINITE"]
                or type(control.get("clearSurfaceRequested")) is not bool
                or control["clearSurfaceRequested"] is not candidate.get("clearSurfaceRequested")):
            reasons.append("Expected direct and one-slot clear playback on the same surface backend")
        elif routes[0][2:] != routes[1][2:]:
            reasons.append("Changed display or source renditions")
    if route_experiment:
        configuration, boot = control.get("matchedConfiguration"), control.get("bootCount")
        if (not isinstance(configuration, str) or not configuration
                or configuration != candidate.get("matchedConfiguration") or type(boot) is not int
                or boot < 0 or boot != candidate.get("bootCount")):
            reasons.append("Changed or unverified playback settings or boot")
    if max(start_deltas) > 1000 or abs(candidate["cells"][0]["targetMeasurementStartMs"]
                                      - control["cells"][0]["targetMeasurementStartMs"]) > 1000:
        reasons.append("Replay starts differ by over 1 s")
    if len(baseline["reconciledRawWindows"]) != 4 or len(trial["reconciledRawWindows"]) != 4:
        reasons.append("Both screens need all four raw windows")
    else:
        if baseline["thermalSampleMatch"] != "STABLE" or trial["thermalSampleMatch"] != "STABLE" or any(
                left["observedThermalStatuses"] != right["observedThermalStatuses"] for left, right in pairs):
            reasons.append("Observed thermal status differs, changed or is unverified")
        conditions_control, conditions_candidate = hud_pair_conditions(control_raw), hud_pair_conditions(candidate_raw)
        if conditions_control is None or len(conditions_control) != 1 or conditions_control != conditions_candidate:
            reasons.append("Observed network, display, brightness, charging or power policy changed or is unverified")
        if experiment == "video-output":
            before = hud_clear_output(control_raw, paths[0], baseline["feeds"])
            after = hud_clear_output(candidate_raw, paths[1], trial["feeds"])
            if before is None or before != after:
                reasons.append("Changed or unverified clear atlas geometry or output path")
        elif experiment == "single-feed-route":
            direct = hud_direct_dimensions(control_raw, paths[0])
            atlas = hud_clear_output(candidate_raw, paths[1], 1, require_single_decoder=True)
            if direct is None or atlas is None or direct != atlas[0]:
                reasons.append("Unverified direct and one-slot output or changed decoded picture size")

    result = dict(experiment=experiment, workload="HUD_SCREEN", measurementScope="SCREENING_ONLY",
                  physicalAcceptance="UNVERIFIED", control=baseline["identity"], candidate=trial["identity"],
                  controlOverlayOrder=baseline["overlayOrder"], candidateOverlayOrder=trial["overlayOrder"],
                  maxReplayStartDifferenceMs=max(start_deltas),
                  comparisonStatus="UNMATCHED" if reasons else "MATCHED_SCREEN_ONLY", reasons=reasons)
    if not reasons:
        deltas = {}
        for name, left in baseline["windows"].items():
            right = trial["windows"][name]
            pss_left, pss_right = left["peakSampledProcessPssKiB"], right["peakSampledProcessPssKiB"]
            deltas[name] = dict(cpuPctPoints=right["cpuPercentOneCore"]-left["cpuPercentOneCore"],
                                peakSampledProcessPssKiB=None if None in (pss_left, pss_right) else pss_right-pss_left)
            if name != "OFF":
                deltas[name]["cpuPctPointsVsOff"] = (trial["cpuPercentagePointsVsOff"][name]
                                                        - baseline["cpuPercentagePointsVsOff"][name])
        result["candidateMinusControl"] = deltas
    return result


def compare(control, candidate, experiment="build", *, control_raw=None, candidate_raw=None):
    """Compare repeat positions, never pool reversed order or impute missing power."""
    baseline, trial = audit(control, control_raw), audit(candidate, candidate_raw)
    mode = baseline["workload"]
    if mode == trial["workload"] == "HUD_SCREEN":
        return compare_hud_screens(control, candidate, baseline, trial, control_raw, candidate_raw, experiment)
    check(mode == trial["workload"] and mode in ("STEADY", "ENDURANCE", "RACE"), "Unmatched workload")
    check(baseline["thermalAdaptationEvidence"] == trial["thermalAdaptationEvidence"] == "VERIFIED",
          "Unverified thermal adaptation policy")
    check(baseline["overlayEvidence"] == trial["overlayEvidence"] == "VERIFIED", "Unverified overlays")
    check(baseline["clockEvidence"] == trial["clockEvidence"], "Replay clock evidence differs")
    check(baseline["sampleClockEvidence"] == trial["sampleClockEvidence"], "Sample clock evidence differs")
    check(baseline["networkEpochEvidence"] == trial["networkEpochEvidence"], "Network epoch evidence differs")
    check(experiment in ("build", "repeat", "overlays"), "Unknown experiment")
    visual = () if experiment == "overlays" else ("mapMode", "tower")
    for key in ("device", "tv", "contentId", "inputChannels", "playbackSpeed", "layout",
                "thermalAdaptation", "order", "replayDurationMs", *visual):
        check(control[key] is not None and control[key] == candidate[key], "Changed " + key)
    count = max(control["order"])
    check(len(set(control["inputChannels"][:count])) == count, "Missing channel identities")
    same = control["apkSha256"] == candidate["apkSha256"]
    check(same == (experiment != "build"), "Wrong APK comparison")
    check(independent_runs(control, candidate), "Comparison requires distinct captures")
    if same:
        check(control["sourceSha"] == candidate["sourceSha"], "Identical APK, conflicting source")
    if experiment == "overlays":
        check(control["mapMode"] == "OFF" and control["tower"] is False and
              (candidate["mapMode"] != "OFF" or candidate["tower"] is True), "Need off versus enabled overlays")
    power = baseline["energyAvailable"] and trial["energyAvailable"]
    deltas = []
    for i, (a, b) in enumerate(zip(control["resourceWindows"], candidate["resourceWindows"])):
        check(a.get("frameSource", "MEDIA3_OUTPUT") == b.get("frameSource", "MEDIA3_OUTPUT"),
              "Changed frame source")
        check(baseline["windowTelemetry"][i].get("detachedAvcProgramme", False) ==
              trial["windowTelemetry"][i].get("detachedAvcProgramme", False), "Changed AVC programme route")
        route_a, route_b = (report["windowTelemetry"][i]["videoRoute"] for report in (baseline, trial))
        if "UNVERIFIED_LEGACY" not in (route_a, route_b):
            check(route_a == route_b, "Changed Media3 video route")
        check(0 <= a["startingThermal"] == b["startingThermal"] <= 6 and a["sourceHeights"] == b["sourceHeights"]
              and a["requestedMs"] == b["requestedMs"], "Thermal or rendition mismatch")
        check(abs(a["positionMs"] - b["positionMs"]) <= 1000, "Replay positions differ by over 1 s")
        if baseline["clockEvidence"] == "VERIFIED":
            check(abs(a["measuredPositionMs"] - b["measuredPositionMs"]) <= 1000,
                  "Measured replay starts differ by over 1 s")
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
                    clockEvidence=baseline["clockEvidence"], sampleClockEvidence=baseline["sampleClockEvidence"],
                    networkEpochEvidence=baseline["networkEpochEvidence"],
                    controlApk=control["apkSha256"], candidateApk=candidate["apkSha256"],
                    controlTelemetry=left, candidateTelemetry=right, pairedEnergyAvailable=power,
                    candidateMinusControl=deltas)
    return dict(experiment=experiment, physicalAcceptance="UNVERIFIED", clockEvidence=baseline["clockEvidence"],
                sampleClockEvidence=baseline["sampleClockEvidence"],
                networkEpochEvidence=baseline["networkEpochEvidence"],
                controlApk=control["apkSha256"],
                candidateApk=candidate["apkSha256"], pairedEnergyAvailable=power,
                candidateMinusControl=[dict(position=i+1, feeds=control["order"][i],
                    **{k: interval([row[k] for row in deltas[i::6]]) for k in deltas[0]}) for i in range(6)])


def load_reports(path):
    path = Path(path)
    if path.suffix.lower() != ".zip":
        with path.open(encoding="utf8") as stream:
            yield path.name, json.load(stream), {}
        return
    with ZipFile(path) as archive:
        files = archive.infolist()
        entries = [entry for entry in files
                   if entry.filename.endswith(("-a4-resources.json", "-a4-hud-screen.json"))]
        check(entries, "No A4 resource or HUD reports in ZIP")
        check(len({entry.filename for entry in entries}) == len(entries), "Duplicate A4 report paths in ZIP")
        for entry in entries:
            check(entry.file_size <= 32 * 1024 * 1024, "Oversized A4 report in ZIP")
            raw_windows = {}
            prefix = entry.filename.removesuffix("-a4-hud-screen.json")
            if prefix != entry.filename:
                for index in range(1, len(HUD_STATES)+1):
                    name = f"{prefix}-overlay-{index}.json"
                    matching = [window for window in files if window.filename == name]
                    if matching:
                        check(len(matching) == 1 and matching[0].file_size <= 32 * 1024 * 1024,
                              "Duplicate or oversized raw HUD window")
                        raw_windows[index] = json.loads(archive.read(matching[0]))
            yield entry.filename, json.loads(archive.read(entry)), raw_windows


def select_reports(path, run):
    reports = list(load_reports(path))
    if run is None:
        return reports
    matches = [report for report in reports if isinstance(report[1], dict) and report[1].get("run") == run]
    check(len(matches) == 1, f"Expected one resource or HUD report for run {run}")
    return matches


if __name__ == '__main__':
    import argparse
    parser = argparse.ArgumentParser()
    parser.add_argument("report")
    parser.add_argument("candidate", nargs="?")
    parser.add_argument("--experiment", choices=("build","repeat","overlays","video-output","single-feed-route"), default="build")
    parser.add_argument("--run", type=int, help="Select a run from the first export")
    parser.add_argument("--candidate-run", type=int, help="Select a run from the comparison export")
    parser.add_argument("--describe-confounds", action="store_true",
                        help="Show independently checked windows when conditions defeat matched resource qualification.")
    args = parser.parse_args()
    if args.experiment != "build" and not args.candidate:
        parser.error("A paired comparison requires two reports")
    if args.candidate_run is not None and not args.candidate:
        parser.error("--candidate-run requires a second export")
    if args.describe_confounds and args.candidate:
        parser.error("--describe-confounds applies to a single export")
    try:
        reports = select_reports(args.report, args.run)
        if args.candidate:
            candidates = select_reports(args.candidate, args.candidate_run)
            check(len(reports) == len(candidates) == 1, "Select one A4 report per side of a comparison")
            result = compare(reports[0][1], candidates[0][1], experiment=args.experiment,
                             control_raw=reports[0][2], candidate_raw=candidates[0][2])
        elif len(reports) == 1:
            _, report, raw_windows = reports[0]
            result = audit(report, raw_windows, describe_confounds=args.describe_confounds)
        else:
            result = []
            for name, report, raw_windows in reports:
                try:
                    result.append(dict(report=name, audit=audit(report, raw_windows, describe_confounds=args.describe_confounds)))
                except (TypeError, KeyError, IndexError, ValueError) as error:
                    result.append(dict(report=name, status="UNVERIFIED", reason=str(error)))
        print(json.dumps(result, indent=2, allow_nan=False))
        if isinstance(result, list) and any(row.get("status") == "UNVERIFIED"
                                            or row["audit"].get("measurementScope") == "UNMATCHED_DIAGNOSTIC" for row in result):
            sys.exit(1)
        if isinstance(result, dict) and (result.get("comparisonStatus") == "UNMATCHED"
                                         or result.get("measurementScope") == "UNMATCHED_DIAGNOSTIC"):
            sys.exit(1)
    except (OSError, BadZipFile, TypeError, KeyError, IndexError, ValueError) as error:
        sys.exit("UNVERIFIED "+str(error))
