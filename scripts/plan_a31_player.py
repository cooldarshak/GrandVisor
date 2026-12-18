#!/usr/bin/env python3
"""Review an isolated replay comparison without mixing engines, runs or fixtures."""
import argparse
from collections import Counter
import json
import re
from statistics import median

from plan_a31_evidence import read, number, intervals, identical

ENGINES = ("MEDIA3", "RUST_NDK")
SCOPES = ("programmeAudio", "programmeAv", "cameraCutover", "renditionChange", "adaptiveRendition")


def evaluate(rows, pair, phase):
    if len(rows) != 2 or {r.get("arm") for r in rows} != set(ENGINES):
        return "MISSING_OR_DUPLICATE_ENGINE"
    if pair.get("firstEngine") != rows[0]["arm"]:
        return "ENGINE_ORDER_MISMATCH"
    if pair.get("status") != "MATCHED_SCREEN_ONLY":
        return pair.get("reason") or "UNVERIFIED"
    if not rows[0].get("codecActual") or rows[0]["codecActual"] != rows[1].get("codecActual"):
        return "CODEC_MISMATCH"
    if any(r.get("result") != "OBSERVED" or not number(r.get("elapsedMs")) or not r["elapsedMs"]
           or not number(r.get("processCpuMs")) for r in rows):
        return "INCOMPLETE_COUNTERS"
    states = [r.get(k) for r in rows for k in ("thermalStart","thermalEnd")]
    policies = {r.get("thermalPlaybackAdaptation") is not False for r in rows}
    if len(policies) != 1:
        return "THERMAL_POLICY_MISMATCH"
    if True in policies and (any(type(t) is not int or t not in (0,1,2) for t in states) or len(set(states)) != 1
            or any(r.get("thermalChangedDuringArm") is not False for r in rows)):
        return "THERMAL_MISMATCH_OR_UNKNOWN"
    if phase in ("seek", "rapidSeek"):
        if any(not isinstance(r.get("seekSteps"),list) or len(r["seekSteps"]) != 2
               or any(not isinstance(step,dict) for step in r["seekSteps"]) for r in rows):
            return "MISSING_SEEK"
        for a,b in zip(*(r["seekSteps"] for r in rows)):
            if (a.get("targetUs") != b.get("targetUs") or
                    any(s.get("targetVerified") is not True or not number(s.get("targetUs"))
                        or not number(s.get("dispatchToSubmissionMs")) or not number(s.get("firstSubmittedPtsUs"))
                        or not 0 <= s["firstSubmittedPtsUs"] - s["targetUs"] <= 120_000 for s in (a,b))):
                return "SEEK_TARGET_MISMATCH"
        if phase == "rapidSeek":
            obsolete = rows[0].get("supersededTargetUs")
            if (not number(obsolete) or obsolete != rows[1].get("supersededTargetUs") or
                    any(r.get("decoderInitializations") != 1 for r in rows) or
                    not rows[0]["seekSteps"][1]["targetUs"] < obsolete < rows[0]["seekSteps"][0]["targetUs"]):
                return "RAPID_SEEK_OR_DECODER_UNVERIFIED"
        for row in rows:
            clock = "MEDIA3_RENDER_TIMESTAMP" if row["arm"] == "MEDIA3" else "NDK_BUFFER_PTS"
            if (row.get("textureTargetsVerified") is not True or row.get("textureClock") != clock
                    or row.get("decoderInitializations") != 1 or
                    any(not number(step.get("firstTargetTexturePtsUs")) or
                        not 0 <= step["firstTargetTexturePtsUs"] - step["targetUs"] <= 120_000
                        for step in row["seekSteps"])):
                return "SEEK_TEXTURE_UNVERIFIED"
    if phase.startswith("http"):
        a,b = rows
        expected = {"httpStartup":"BEFORE_OUTPUT", "httpMoving":"DURING_OUTPUT"}.get(phase,"BYTE")
        if (a.get("httpPausePlacement") != b.get("httpPausePlacement") or
                any(r.get("httpFaultMode","BYTE") != expected or r.get("httpOriginErrors") != 0 or
                    r.get("httpPausePlacement") not in ("BEFORE_FIRST_TEXTURE","DURING_TEXTURE_OUTPUT") for r in rows)):
            return "FAULT_PHASE_MISMATCH"
        if phase == "httpMoving":
            rate = a.get("httpPacedBandwidthBps")
            if (not number(rate) or not rate or rate != b.get("httpPacedBandwidthBps") or
                    a["httpPausePlacement"] != "DURING_TEXTURE_OUTPUT" or
                    any(not number(r.get("httpInterruptionAtBytes")) for r in rows) or
                    abs(a["httpInterruptionAtBytes"]-b["httpInterruptionAtBytes"]) > rate/32):
                return "UNMATCHED_READ_AHEAD"
            for r in rows:
                if (r.get("httpBufferScope") != "QUEUED_INPUT_HIGH_WATER_MINUS_DEQUEUED_OUTPUT" or
                        not number(r.get("httpCodecClockUs")) or not r["httpCodecClockUs"] or
                        not number(r.get("httpCodecQueuedUs")) or
                        r["httpCodecQueuedUs"] + r["httpCodecClockUs"] > 10_000_000):
                    return "HTTP_CODEC_WINDOW_MISSING"
            if abs(a["httpCodecClockUs"] - b["httpCodecClockUs"]) > 100_000:
                return "HTTP_CODEC_CLOCK_UNMATCHED"
            if abs(a["httpCodecQueuedUs"] - b["httpCodecQueuedUs"]) > 60_000:
                return "HTTP_CODEC_BUFFER_UNMATCHED"
            ahead = []
            for r in rows:
                fields = ("httpQueueSampleNs", "decoderInitializations", "httpClientSamples", "httpClientHighUs", "httpClientLastSampleEnd", "httpClientPrefixEnd")
                if (r.get("httpClientScope") != "CONTIGUOUS_CLIENT_SAMPLE_HIGH_WATER_MINUS_CODEC_INPUT" or
                        any(type(r.get(k)) is not int for k in fields) or
                        not 0 <= r["httpQueueSampleNs"] <= 5_000_000 or r["decoderInitializations"] != 1 or
                        not 1 <= r["httpClientSamples"] <= 1200 or
                        not 0 <= r["httpClientHighUs"] <= 10_000_000 or
                        not 1 <= r["httpClientLastSampleEnd"] <= r["httpClientPrefixEnd"] <= 32_000_000):
                    return "HTTP_CLIENT_WINDOW_MISSING"
                us = r["httpClientHighUs"] - r["httpCodecClockUs"] - r["httpCodecQueuedUs"]
                if us < -1000:
                    return "HTTP_CLIENT_WINDOW_MISSING"
                ahead.append(max(0, us))
            if abs(ahead[0] - ahead[1]) > 60_000:
                return "HTTP_CLIENT_BUFFER_UNMATCHED"
        elif (not number(a.get("httpFaultFileOffset")) or a["httpFaultFileOffset"] != b.get("httpFaultFileOffset")
              or (phase == "httpStartup" and a["httpPausePlacement"] != "BEFORE_FIRST_TEXTURE")):
            return "UNMATCHED_OFFSET"
    return None


PRIMARY_SCOPE = ("probeSchema","sourceSha","apkSha256","sampleSha256","requestedCodec","device",
                 "feedCount","group","sampleFrames","sampleDurationUs","sourceIdentity","rustFirst")
TOKEN = re.compile("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")


def original_pair(report, rows, index, prior):
    """Check both warm arms against a single original, interrupted comparison."""
    origin = rows[0].get("originRun")
    if (not isinstance(origin,str) or not TOKEN.fullmatch(origin) or origin == report.get("token")
            or origin != rows[1].get("originRun") or index == 0):
        return "MIXED_OR_INVALID_PAIR_ORIGIN"
    history = [old for old in prior if old.get("token") == origin]
    if len(history) != 1:
        return "MISSING_OR_DUPLICATE_ORIGINAL"
    old = history[0]
    if (old.get("result") not in ("INCOMPLETE","IN_PROGRESS") or report.get("probeSchema") != 31
            or not TOKEN.fullmatch(str(report.get("token","")))
            or not re.fullmatch("[0-9a-f]{64}",str(report.get("sourceIdentity","")))
            or any(report.get(k) in (None,"") or not identical(report[k],old.get(k)) for k in PRIMARY_SCOPE)):
        return "ORIGINAL_SCOPE_MISMATCH"
    original = (old.get("arms") or [])[2*index:2*index+2]
    pairs = old.get("pairs") or []
    stripped = [{k:v for k,v in row.items() if k != "originRun"} for row in rows]
    if (not identical(original,stripped) or index >= len(pairs)
            or evaluate(original,pairs[index],"") or any(r.get("cohort")!="WARM" for r in original)):
        return "ORIGINAL_ARM_MISMATCH"
    return None


def http_receipts(rows, phase, frames):
    """Cross-check delivered bytes, ranges, and decoder evidence in new reports."""
    if type(frames) is not int or frames <= 0:
        return "HTTP_FIXTURE_UNVERIFIED"
    expected_source = {"MEDIA3": {"MEDIA3_HTTP"},
                       "RUST_NDK": {"RUST_CUSTOM_RANGE_SOURCE", "RUST_SEEKABLE_HTTP_DESCRIPTOR"}}
    for row in rows:
        if row.get("httpSource") not in expected_source[row["arm"]]:
            return "HTTP_SOURCE_UNVERIFIED"
        counts = ("httpRequests", "httpBytes", "decodedFrames", "textureUpdates")
        if (any(type(row.get(k)) is not int or row[k] <= 0 for k in counts)
                or type(row.get("httpInterruptionAtBytes")) is not int
                or not 0 <= row["httpInterruptionAtBytes"] < row["httpBytes"]
                or row.get("httpInterruptionReached") is not True
                or row["decodedFrames"]*10 < frames*9 or row["textureUpdates"]*10 < frames*9):
            return "HTTP_DELIVERY_UNVERIFIED"
        truncation = row.get("httpTruncatedFileOffset")
        resume = row.get("httpFirstRequestCoveringTruncationOffset")
        if type(truncation) is not int or type(resume) is not int:
            return "HTTP_RANGE_UNVERIFIED"
        if phase == "httpRecovery":
            if (row["httpRequests"] < 2 or truncation <= 0 or row.get("httpFaultFileOffset") != truncation
                    or not 0 <= resume <= truncation
                    or (row["arm"] == "RUST_NDK" and resume != truncation)):
                return "HTTP_RANGE_UNVERIFIED"
        elif truncation != -1 or resume != -1:
            return "HTTP_UNEXPECTED_TRUNCATION"
    return None


def compare(report, phase, prior=()):
    arms = report.get(phase+"Arms" if phase else "arms") or []
    pairs = report.get(phase+"Pairs" if phase else "pairs") or []
    attempted = 5 if not phase else 2
    matched, inherited = [], []
    initial = None
    sources = set()
    exclusions = Counter()
    arms = [r if isinstance(r,dict) else {} for r in arms]
    pairs = [r if isinstance(r,dict) else {} for r in pairs]
    reused_count = sum("originRun" in r for r in arms)
    declared = report.get("resumedWarmPairs",0)
    origin_count_ok = type(declared) is int and 0 <= declared <= 4 and reused_count == declared*2
    for i in range(max(attempted, len(pairs), (len(arms)+1)//2)):
        rows = arms[2*i:2*i+2]
        if i >= attempted:
            exclusions["UNEXPECTED_EXTRA_PAIR"] += 1
            continue
        reason = evaluate(rows, pairs[i] if i < len(pairs) else {}, phase)
        resumed = any("originRun" in r for r in rows)
        if (not reason and report.get("probeSchema")==31 and
                any(type(r.get("decoderInitializations")) is not int or r["decoderInitializations"]!=1 for r in rows)):
            reason="DECODER_STARTS_UNVERIFIED"
        if not reason and not phase and report.get("probeSchema")==31:
            rust_first=report.get("rustFirst")
            if type(rust_first) is not bool or (rows[0]["arm"]=="RUST_NDK") != (rust_first==(i%2==0)):
                reason="PRIMARY_ORDER_MISMATCH"
            elif i and any(r.get("cohort")!="WARM" or r["codecActual"]!=report.get("requestedCodec") for r in rows):
                reason="PRIMARY_COHORT_OR_CODEC_MISMATCH"
            elif not origin_count_ok:
                reason="RESUME_COUNT_MISMATCH"
        if not reason and phase.startswith("http") and report.get("probeSchema")==31:
            reason=http_receipts(rows,phase,report.get("sampleFrames"))
        if resumed and not reason:
            reason="UNEXPECTED_PHASE_REUSE" if phase else original_pair(report,rows,i,prior)
        if phase == "seek" and not reason:
            # Both players agreeing on the wrong forward/back targets must
            # not qualify. Mirror the integer schedule used by the worker.
            duration = report.get("sampleDurationUs")
            if (type(duration) is not int or duration <= 0 or
                    [step["targetUs"] for step in rows[0]["seekSteps"]] != [duration*3//5, duration//4]):
                reason = "SEEK_SCHEDULE_MISMATCH"
        if phase == "rapidSeek" and not reason:
            ends = report.get("rapidSeekGroupEndsUs") or []
            sha = report.get("rapidSeekSampleSha256") or ""
            standalone = "rapidSeekFixture" in report
            fixture = (report.get("rapidSeekFixture") if standalone else
                       (report.get("adaptiveRendition") or {}).get("continuousDecoder")) or {}
            original_duration = report.get("sampleDurationUs")
            original_frames = report.get("sampleFrames")
            if (not isinstance(sha,str) or not re.fullmatch("[a-f0-9]{64}", sha)
                    or not isinstance(fixture,dict) or sha != fixture.get("sha256")
                    or len(ends) != 3 or not all(type(v) is int for v in ends)
                    or ends[-1] != fixture.get("durationUs")
                    or any(not 500_000 <= b-a <= 6_000_000 for a,b in zip([0]+ends,ends))):
                reason = "RAPID_SEEK_FIXTURE_MISMATCH"
            elif standalone and (fixture.get("scope") != "REPEATED_AUTHORIZED_CLEAR_GROUP"
                    or not isinstance(fixture.get("sourceSha256"),str)
                    or not re.fullmatch("[a-f0-9]{64}",fixture["sourceSha256"])
                    or fixture["sourceSha256"] != report.get("sampleSha256")
                    or type(original_duration) is not int or ends != [original_duration*i for i in (1,2,3)]
                    or type(original_frames) is not int or original_frames < 10 or fixture.get("frames") != original_frames*3
                    or any(row.get("sampleSha256") != sha for row in rows)):
                reason = "RAPID_SEEK_FIXTURE_MISMATCH"
            else:
                a,b,c = ends
                if (rows[0]["supersededTargetUs"] != a+(b-a)//2 or
                        [s["targetUs"] for s in rows[0]["seekSteps"]] != [b+(c-b)//4,a//2]):
                    reason = "RAPID_SEEK_SCHEDULE_MISMATCH"
        if i >= attempted:
            reason = "EXCESS_PAIR"
        if phase == "" and i == 0:
            # Preserve observed first-process arms. Any supported comparison
            # keeps them separate from warm decode results.
            initial = dict(engines=[dict(arm=r.get("arm"), codec=r.get("codecActual"), result=r.get("result"),
                                        cpuMs=r.get("processCpuMs"), elapsedMs=r.get("elapsedMs"),
                                        firstTextureMs=r.get("firstTextureUpdateMs"), reason=r.get("reason"))
                                    for r in rows], status=reason or "INITIAL_PAIR")
            reason = reason or "INITIAL_PAIR"
        if reason:
            exclusions[reason] += 1
            continue
        measurements = {}
        for r in rows:
            measurements[r["arm"]] = dict(cpuPct=100*r["processCpuMs"]/r["elapsedMs"],
                cpuMs=r["processCpuMs"],elapsedMs=r["elapsedMs"],
                firstTextureMs=r.get("firstTextureUpdateMs"), maxTextureGapMs=r.get("maxTextureUpdateGapMs"),
                seekSubmissionMs=[s["dispatchToSubmissionMs"] for s in r.get("seekSteps",[])])
        if phase.startswith("http"):
            for row in rows:
                if row["arm"] == "RUST_NDK" and isinstance(row.get("httpSource"), str):
                    sources.add(row["httpSource"])
        temperatures = [row.get(key) for row in rows for key in ("thermalStart","thermalEnd")]
        same = all(type(t) is int and 0 <= t <= 6 and t == temperatures[0] for t in temperatures)
        same = same and all(row.get("thermalChangedDuringArm") is False for row in rows)
        (inherited if resumed else matched).append(dict(index=i, first=rows[0]["arm"], engines=measurements,
            thermalContext="MATCHED" if same else "MIXED_OR_UNKNOWN", observedTemperatures=temperatures,
            cpuPoints=measurements["RUST_NDK"]["cpuPct"]-measurements["MEDIA3"]["cpuPct"]))
    thermal_groups = {}
    for label in ("MATCHED","MIXED_OR_UNKNOWN"):
        points = [m["cpuPoints"] for m in matched if m["thermalContext"] == label]
        thermal_groups[label] = dict(count=len(points), medianRustMinusMedia3Points=
            median(points) if points and len(sources) <= 1 else None)
    return dict(savedArms=len(arms), plannedArms=attempted*2, matched=matched, excluded=exclusions,
                cpuByThermalContext=thermal_groups,
                verifiedEarlierPairs=inherited, currentOrders=dict(Counter(m["first"] for m in matched)),
                initialObservations=initial, rustHttpSources=sorted(sources),
                medianRustMinusMedia3Points=median(m["cpuPoints"] for m in matched)
                    if matched and len(sources)<=1 else None)


def transition_pairs(report, resize=False):
    """Re-evaluate raw output, never rely on a fixture's summary label."""
    phase=((report.get("adaptiveRendition") or {}).get("continuousDecoder") or {}) if resize else (
        report.get("cameraCutover") or {})
    rows=phase.get("arms") or []
    pairs=phase.get("pairs") or []
    frames=phase.get("frames")
    scope="DECODER_OUTPUT_WIDTHS_ONLY" if resize else "RECORDED_CODEC_RELEASES_ONLY"
    def reject(reason):
        return dict(scope=scope,matched=False,reason=reason,observedArms=len(rows))
    if (type(frames) is not int or frames<10 or not report.get("requestedCodec") or
            not re.fullmatch("[a-f0-9]{64}",phase.get("sha256") or "")):
        return reject("MISSING_FIXTURE")
    if (len(rows)!=4 or len(pairs)!=2 or
            {r.get("arm") for r in rows[::2]}!=set(ENGINES)):
        return reject("MISSING_OR_UNBALANCED_ARMS")
    if resize:
        widths=phase.get("expectedWidths") or []
        if (len(widths)!=3 or any(type(w) is not int for w in widths) or
                not widths[0]==widths[2]>widths[1]>0):
            return reject("RESIZE_FIXTURE_UNVERIFIED")
    else:
        boundary=phase.get("boundaryUs")
        if (not number(boundary) or not 200_000<=boundary<=9_000_000 or
                phase.get("programmeGroupUs")!=boundary or not number(phase.get("replacedSlot")) or
                not number(phase.get("candidateGroup")) or not number(phase.get("candidateBytes")) or
                not number(phase.get("groupCapBytes")) or not 0<phase["candidateBytes"]<=phase["groupCapBytes"]):
            return reject("CAMERA_FIXTURE_UNVERIFIED")
    deltas=[]
    for i,pair in enumerate(pairs):
        block=rows[i*2:i*2+2]
        if resize and "firstEngine" not in pair:
            # Earlier resize rows recorded the actual engine only in each arm.
            pair=dict(pair,firstEngine=block[0]["arm"])
        reason=evaluate(block,pair,"transition")
        if reason:
            return reject(reason)
        values={}
        for r in block:
            if (r["codecActual"]!=report["requestedCodec"] or r.get("decoderInitializations")!=1 or
                    not number(r.get("maxTextureUpdateGapMs")) or not number(r.get("firstTextureUpdateMs")) or
                    any(not number(r.get(k)) or r[k]*10<frames*9 for k in ("decodedFrames","textureUpdates"))):
                return reject("OUTPUT_OR_DECODER_UNVERIFIED")
            if resize:
                if r.get("outputWidthRuns")!=3 or r.get("firstThreeOutputWidths")!=widths:
                    return reject("SIZE_TRANSITION_UNVERIFIED")
            else:
                if (r.get("cutoverEvidence")!="CODEC_RELEASE_REQUEST_NOT_PHYSICAL_PRESENTATION" or
                        any(not number(r.get(k)) for k in ("lastOldCameraPtsUs","firstNewCameraPtsUs",
                            "releaseRequestGapUs","firstNewCameraReleaseRequestMs","httpRequests","httpBytes")) or
                        not boundary-120_000<=r["lastOldCameraPtsUs"]<boundary or
                        not boundary<=r["firstNewCameraPtsUs"]<=boundary+120_000 or
                        r["firstNewCameraReleaseRequestMs"]>r["elapsedMs"] or
                        r["releaseRequestGapUs"]>r["elapsedMs"]*1000 or not r["httpRequests"] or
                        not r["httpBytes"] or r.get("httpOriginErrors")!=0):
                    return reject("CAMERA_OUTPUT_UNVERIFIED")
            values[r["arm"]]=100*r["processCpuMs"]/r["elapsedMs"]
        deltas.append(values["RUST_NDK"]-values["MEDIA3"])
    expected="MATCHED_SCREEN_ONLY" if resize else "MATCHED_CAMERA_CUTOVER_SCREEN"
    if phase.get("result")!=expected:
        return reject("PHASE_INCOMPLETE")
    return dict(scope=scope,matched=True,rustMinusMedia3CpuPoints=deltas,
                textureGapMs={e:intervals([r["maxTextureUpdateGapMs"] for r in rows if r["arm"]==e])
                              for e in ENGINES},
                releaseGapUs=None if resize else {e:intervals([r["releaseRequestGapUs"] for r in rows if r["arm"]==e])
                                                 for e in ENGINES},physicalPresentation="UNVERIFIED")


def faults(section):
    result = {}
    for name in ENGINES:
        arms = [r for r in section.get("arms", []) if r.get("arm") == name]
        gaps = [r.get("worstVideoToAudioSkewUs") for r in arms]
        result[name] = dict(attempts=len(arms),
            nativeFailures=[r["nativeStatus"] for r in arms if r.get("nativeStatus",0) != 0],
            underrunArms=sum(1 for r in arms if number(r.get("sinkUnderruns")) and r["sinkUnderruns"] > 0),
            unmeasuredUnderruns=sum(1 for r in arms if not number(r.get("sinkUnderruns"))),
            maxSkewUs=max((g for g in gaps if number(g)),default=None))
    return result


def programme_av_pairs(section, streamed=False):
    """Reconcile sink, picture and transport receipts for the same two balanced pairs."""
    workload = (section.get("http") or {}) if streamed else section
    arms = workload.get("arms") or []
    pairs = workload.get("pairs") or []
    frames = section.get("frames")
    rejected = []
    accepted = []
    if (not re.fullmatch(r"[a-f0-9]{64}",section.get("sha256") or "")
            or type(frames) is not int or not 10 <= frames <= 1200):
        return dict(matched=False, rejected=[dict(reason="AV_FIXTURE_UNVERIFIED")], pairs=[])
    for i in range(2):
        block = arms[i*2:i*2+2]
        pair = pairs[i] if i < len(pairs) else {}
        reason = evaluate(block,pair,"http" if streamed else "programmeAv")
        if any(number(row.get("sinkUnderruns")) and row["sinkUnderruns"] > 0 for row in block):
            reason = "SINK_UNDERRUN"
        if reason is None and any(
                row.get("ended") is not True or row.get("pcmSink") is not True
                or row.get("sinkUnderruns") != 0 or row.get("codecActual") != section.get("requestedCodec")
                or not row.get("audioCodecActual") or row.get("audioCodecActual") != section.get("requestedAudioCodec")
                or row.get("videoDecoderInitializations") != 1 or row.get("audioDecoderInitializations") != 1
                or not number(row.get("firstSinkProgressMs")) or row["firstSinkProgressMs"] > row["elapsedMs"]
                or not number(row.get("worstVideoToAudioSkewUs")) or row["worstVideoToAudioSkewUs"] > 120_000
                or any(not number(row.get(field)) or row[field]*10 < frames*minimum for field, minimum in
                       (("decodedFrames",9),("clockedFrames",8),("textureUpdates",8)))
                for row in block):
            reason = "AV_CLOCK_OR_DECODER_UNVERIFIED"
        if reason is None:
            media, rust = (next(r for r in block if r["arm"] == engine) for engine in ENGINES)
            if (any(type(media.get(k)) is not int or media[k] <= 0 or media[k] != rust.get(k) for k in ("sampleRate", "channels"))
                    or rust.get("nativeStatus") != 0 or rust.get("sinkXruns") != 0
                    or not number(rust.get("sinkFramesWritten")) or not rust["sinkFramesWritten"]
                    or rust.get("sinkFramesPresented") != rust["sinkFramesWritten"]):
                reason = "PCM_FORMAT_OR_DRAIN_UNVERIFIED"
            elif streamed and (
                    media.get("httpSource") != "MEDIA3_HTTP"
                    or rust.get("httpSource") not in ("RUST_CUSTOM_RANGE_SOURCE", "RUST_SEEKABLE_HTTP_DESCRIPTOR")
                    or any(row.get("httpInterruptionReached") is not True or not number(row.get("httpBytes"))
                           or not number(row.get("httpPauseAtBytes")) or row["httpBytes"] <= row["httpPauseAtBytes"]
                           or not number(row.get("httpRequests")) or not row["httpRequests"] for row in block)):
                reason = "AV_HTTP_DELIVERY_UNVERIFIED"
        if reason is not None:
            rejected.append(dict(pair=i,reason=reason))
        else:
            accepted.append(dict(pair=i,firstEngine=pair["firstEngine"],
                                 pausePlacement=media.get("httpPausePlacement") if streamed else None,
                                 rustHttpSource=rust.get("httpSource") if streamed else None))
    if not rejected and (len(arms) != 4 or len(pairs) != 2 or {p["firstEngine"] for p in accepted} != set(ENGINES)):
        rejected.append(dict(reason="BALANCED_AV_ORDER_UNVERIFIED"))
    return dict(matched=not rejected,rejected=rejected,pairs=accepted,
                scope="INTERNAL_PCM_AND_TEXTURE_RECEIPTS",physicalPresentation="UNVERIFIED")


def camera_with_programme(camera, av, camera_screen, local, streamed):
    """A successful ordinary A/V fallback cannot prove camera/audio continuity."""
    def reject(reason):
        return dict(matched=False, reason=reason, physicalPresentation="UNVERIFIED")
    if not all(r.get("matched") is True for r in (camera_screen, local, streamed)):
        return reject("UNVERIFIED_CAMERA_OR_AV_PAIRS")
    boundary = camera.get("boundaryUs")
    if (type(boundary) is not int or not 200_000 <= boundary <= 9_000_000 or
            type(av.get("cameraCutoverUs")) is not int or av["cameraCutoverUs"] != boundary):
        return reject("CAMERA_BOUNDARY_UNVERIFIED")
    digest = camera.get("sha256")
    if not isinstance(digest, str) or not re.fullmatch("[a-f0-9]{64}", digest) or av.get("cameraVideoSha256") != digest:
        return reject("CAMERA_VIDEO_IDENTITY_UNVERIFIED")
    gaps = {}
    for key, section in (("local", av), ("http", av.get("http") or {})):
        arms = section.get("arms") or []
        if len(arms) != 4 or any(sum(r.get("arm") == e for r in arms) != 2 for e in ENGINES):
            return reject("COMBINED_ARM_COUNT_UNVERIFIED")
        for row in arms:
            old, new, gap, release = (row.get(k) for k in (
                "lastOldCameraPtsUs", "firstNewCameraPtsUs", "releaseRequestGapUs", "firstNewCameraReleaseRequestMs"))
            if (row.get("cameraCutoverObserved") is not True or
                    any(type(v) is not int or v < 0 for v in (old,new,gap,release)) or
                    not 0 < boundary-old <= 120_000 or not 0 <= new-boundary <= 120_000 or
                    not number(row.get("elapsedMs")) or release > row["elapsedMs"] or gap > release*1000+999):
                return reject("COMBINED_CUTOVER_RECEIPT_UNVERIFIED")
        gaps[key] = {e: intervals([r["releaseRequestGapUs"] for r in arms if r["arm"] == e]) for e in ENGINES}
    return dict(matched=True, releaseGapUs=gaps, scope="VIDEO_RELEASE_AND_PROGRAMME_SINK_ONLY",
                physicalPresentation="UNVERIFIED")


def audio_seek(section, combined=False):
    scope="CLEAR_LOCAL_AV_SINK_AND_VIDEO_SUBMISSION" if combined else "CLEAR_LOCAL_AUDIO_ONLY"
    label="COMBINED_AV" if combined else "AUDIO_ONLY"
    pictures={k:[[],[]] for k in ENGINES}
    texture_gaps={k:[[],[]] for k in ENGINES}
    arms=section.get("seekArms") or []
    pairs=section.get("seekPairs") or []
    failures=[]
    elapsed={k:[[],[]] for k in ENGINES}
    duration=section.get("seekWindowUs" if combined else "durationUs")
    seek_hash=section.get("sha256")
    if not combined and "seekSample" in section:
        sample=section.get("seekSample")
        if (not isinstance(sample,dict) or type(sample.get("encodedSamples")) is not int or
                sample["encodedSamples"]<10 or not isinstance(sample.get("sha256"),str) or
                any(row.get("sampleSha256")!=sample["sha256"] for row in arms)):
            return dict(scope=label,matched=False,reason="AUDIO_SEEK_INPUT_UNVERIFIED")
        seek_hash=sample["sha256"]
        duration=sample.get("durationUs")
    if combined and (not number(section.get("videoEndUs")) or duration!=min(6_000_000,section["videoEndUs"])
            or not number(section.get("audioEndsUs")) or section["audioEndsUs"]<section["videoEndUs"]
            or type(section.get("frames")) is not int or section["frames"]<10):
        return dict(scope=label, matched=False, reason="AV_TIMELINE_UNVERIFIED")
    if (section.get("seekScope")!=scope or not re.fullmatch(
            r"[a-f0-9]{64}",seek_hash if isinstance(seek_hash,str) else "") or type(duration) is not int or
            not (2_000_000 if combined else 1_000_000) <= duration <= 6_000_000):
        return dict(scope=label, matched=False, reason="MISSING_OR_UNSUPPORTED_CLIP")
    if len(arms)!=4 or len(pairs)!=2 or {p.get("firstEngine") for p in pairs}!=set(ENGINES):
        return dict(scope=label, matched=False, reason="UNBALANCED_AUDIO_CROSSOVER")
    ms=duration//1000
    for i,pair in enumerate(pairs):
        block=arms[2*i:2*i+2]
        reason=evaluate(block,pair,"programmeSeek")
        if reason is None:
            for r in block:
                if (type(r.get("audioDecoderInitializations")) is not int or r["audioDecoderInitializations"]!=1 or
                    r.get("codecActual")!=section.get("requestedCodec") or
                    r.get("avRebased" if combined else "sinkRebased") is not True or len(r.get("seekSteps") or [])!=2 or
                    any(type(r.get(k)) is not int or r[k]<=0 or r[k]!=block[0].get(k)
                        for k in ("sampleRate","channels")) or not number(r.get("firstSinkProgressMs"))):
                    reason="INCOMPLETE_SINK"
                    break
                if combined:
                    frames=section["frames"]
                    if (not r.get("audioCodecActual") or r["audioCodecActual"]!=section.get("requestedAudioCodec")
                            or type(r.get("videoDecoderInitializations")) is not int or r["videoDecoderInitializations"]!=1
                            or r.get("ended") is not True or r.get("pcmSink") is not True or r.get("sinkUnderruns")!=0
                            or not number(r.get("worstVideoToAudioSkewUs")) or r["worstVideoToAudioSkewUs"]>120_000
                            or any(not number(r.get(k)) or r[k]*10<frames*n for k,n in
                                   (("decodedFrames",9),("clockedFrames",8),("textureUpdates",8)))):
                        reason="AV_CLOCK_OR_DECODER_UNVERIFIED"
                        break
                if r["arm"]=="RUST_NDK":
                    if (r.get("nativeStatus")!=0 or r.get("sinkXruns")!=0 or
                        not number(r.get("sinkFramesWritten")) or not r["sinkFramesWritten"] or
                        r.get("sinkFramesPresented")!=r["sinkFramesWritten"]):
                        reason="NATIVE_SINK_UNVERIFIED"
                        break
                elif not combined and (r.get("sinkUnderruns")!=0 or not number(r.get("endedPositionMs")) or
                                       r["endedPositionMs"]*1000<duration-100_000):
                    reason="MEDIA3_SINK_UNVERIFIED"
                    break
                for s,percent in zip(r["seekSteps"],(55,20)):
                    target=ms*percent//100*1000
                    if combined and (not number(s.get("firstVideoPtsUs")) or
                            not target<=s["firstVideoPtsUs"]<=target+120_000 or
                            not number(s.get("dispatchToVideoSubmissionMs")) or
                            s["dispatchToVideoSubmissionMs"]>r["elapsedMs"]):
                        reason="STALE_VIDEO_OR_CLOCK"
                        break
                    if combined:
                        trigger=ms*(20 if percent==55 else 70)//100*1000
                        ndk=r["arm"]=="RUST_NDK"
                        if (r.get("seekTextureResult")!="BOTH_TARGETS_ADVANCING" or
                                r.get("textureClock")!=("BUFFER_PTS_NS" if ndk else "MEDIA3_RELEASE_NS") or
                                any(type(s.get(key)) is not int or s[key]<0 for key in
                                    ("firstTexturePtsUs","nextTexturePtsUs","priorTexturePtsUs",
                                     "firstTextureStampNs","textureSwitchGapUs")) or
                                not s["firstTextureStampNs"] or s["textureSwitchGapUs"]>r["elapsedMs"]*1000 or
                                abs(s["priorTexturePtsUs"]-trigger)>120_000 or
                                s["firstTexturePtsUs"]!=s["firstVideoPtsUs"] or
                                not 0<s["nextTexturePtsUs"]-s["firstTexturePtsUs"]<=120_000 or
                                (ndk and s["firstTextureStampNs"]!=1000*s["firstTexturePtsUs"]) or
                                (not ndk and percent==20 and
                                 s["firstTextureStampNs"]<=r["seekSteps"][0]["firstTextureStampNs"])):
                            reason="TARGET_TEXTURE_UNVERIFIED"
                            break
                    if (s.get("targetUs")!=target or s.get("obsoleteUs")!=ms*85//100*1000 or
                        not number(s.get("dispatchToSinkProgressMs")) or
                        s["dispatchToSinkProgressMs"]>r["elapsedMs"] or
                        not number(s.get("firstAcceptedPcmPtsUs")) or abs(s["firstAcceptedPcmPtsUs"]-target)>40_000):
                        reason="STALE_AUDIO_OR_CLOCK"
                        break
        if reason:
            failures.append(dict(pair=i,reason=reason))
            continue
        for r in block:
            for j,s in enumerate(r["seekSteps"]):
                elapsed[r["arm"]][j].append(s["dispatchToSinkProgressMs"])
                if combined:
                    pictures[r["arm"]][j].append(s["dispatchToVideoSubmissionMs"])
                    texture_gaps[r["arm"]][j].append(s["textureSwitchGapUs"])
    return dict(scope=label, matched=not failures and section.get("seekMatched") is True,
                rejected=failures, sinkProgressMs={k:dict(forward=intervals(a),backward=intervals(b))
                                                for k,(a,b) in elapsed.items()},
                videoSubmissionMs={k:dict(forward=intervals(a),backward=intervals(b))
                                  for k,(a,b) in pictures.items()} if combined else None,
                textureSwitchGapUs={k:dict(forward=intervals(a),backward=intervals(b))
                                    for k,(a,b) in texture_gaps.items()} if combined else None,
                synchronizedVideo="CODEC_SINK_AND_TEXTURE_ONLY" if combined and not failures and
                    section.get("seekMatched") is True else "UNVERIFIED")


def check_coverage(report, phases, verified):
    """Independently count serialized pair records, raw arms and qualified results."""
    saved = matched = failed = unavailable = extra = missing_arms = 0
    invalid_phases = []
    incomplete = []
    intact = 0
    for phase in phases:
        limit = 2 if phase else 5
        pairs = report.get(phase+"Pairs" if phase else "pairs") or []
        arms = report.get(phase+"Arms" if phase else "arms") or []
        before = intact
        for index in range(limit):
            rows = arms[2*index:2*index+2]
            order = tuple(r.get("arm") if isinstance(r,dict) else None for r in rows)
            record = pairs[index] if index < len(pairs) else None
            if not isinstance(record,dict):
                reason = "MISSING_PAIR_RECEIPT"
            elif order not in (ENGINES, ENGINES[::-1]):
                reason = "MISSING_OR_DUPLICATE_ENGINE"
            elif record.get("firstEngine") != order[0]:
                reason = "ENGINE_ORDER_MISMATCH"
            else:
                intact += 1
                continue
            incomplete.append(dict(phase=phase or "primary", pair=index+1, reason=reason, arms=len(rows)))
        if len(arms) != 2*limit or intact-before != limit:
            invalid_phases.append(phase or "primary")
        extra += max(0,len(pairs)-limit)
        for index, row in enumerate(pairs[:limit]):
            if not isinstance(row,dict):
                continue
            saved += 1
            if len(arms) < 2*(index+1):
                missing_arms += 1
            if not phase and not index:
                continue
            if row.get("status") == "MATCHED_SCREEN_ONLY":
                matched += 1
            elif "UNAVAILABLE" in str(row.get("reason")):
                unavailable += 1
            else:
                failed += 1
    counts = dict(plannedPairs=17, savedPairs=saved, plannedScoredPairs=16, initialPairSeparate=True,
                  matchedScoredPairs=matched,failedOrUnverified=failed,unavailable=unavailable,
                  missingPairs=17-saved, unexpectedPairs=extra)
    claims = report.get("principalVideoCoverage")
    # Old exports predate the arm-shape counter. Still report the raw failures.
    if claims is None or (isinstance(claims,dict) and "invalidArmPhases" in claims):
        counts["invalidArmPhases"] = len(invalid_phases)
    different = [k for k,v in counts.items() if not isinstance(claims,dict) or
                 type(claims.get(k)) != type(v) or claims[k] != v]
    return dict(serialized=counts, pairsWithoutBothArms=missing_arms,invalidArmPhases=invalid_phases,
                intactPairReceipts=intact, incompletePairReceipts=incomplete,
                counterCheck="NOT_EXPORTED" if claims is None else "MISMATCH" if different else "MATCH",
                inconsistentFields=different if claims is not None else [],
                matchedButNotIndependentlyVerified=matched-verified)


def streamed_seek(section):
    remote=section.get("httpSeek")
    if (not isinstance(remote,dict) or remote.get("scope")!="SAME_AV_FIXTURE_SUPERSEDED_HTTP_SEEKS"
            or not isinstance(remote.get("sha256"),str) or remote.get("sha256")!=section.get("sha256") or remote.get("result")!="MATCHED_SCREEN_ONLY"):
        return dict(matched=False,reason="NO_MATCHED_STREAMED_SEEK")
    rows=remote.get("seekArms")
    pairs=remote.get("seekPairs")
    if (not isinstance(rows,list) or len(rows)!=4 or not isinstance(pairs,list) or len(pairs)!=2
            or not all(isinstance(row,dict) for row in rows+pairs)):
        return dict(matched=False,reason="STREAMED_SEEK_INCOMPLETE")
    for row in rows:
        if (row.get("sampleSha256")!=remote["sha256"] or row.get("httpOriginErrors")!=0
                or row.get("httpPausePlacement")!="BEFORE_FIRST_TEXTURE"
                or row.get("httpFaultMode")!="BEFORE_OUTPUT" or row.get("httpInterruptionReached") is not True
                or row.get("httpInterruptionAtBytes")!=0 or row.get("httpTruncatedFileOffset")!=-1
                or not number(row.get("httpFaultFileOffset"))
                or any(type(row.get(k)) is not int or row[k]<=0 for k in ("httpBytes","httpRequests"))
                or row.get("httpSource") not in ({"MEDIA3_HTTP"} if row.get("arm")=="MEDIA3" else
                    {"RUST_CUSTOM_RANGE_SOURCE","RUST_SEEKABLE_HTTP_DESCRIPTOR"})):
            return dict(matched=False,reason="STREAMED_SEEK_SOURCE_UNVERIFIED")
    if len({row["httpFaultFileOffset"] for row in rows})!=1:
        return dict(matched=False,reason="STREAMED_SEEK_OFFSET_MISMATCH")
    # Recheck the common A/V timeline and sample identity from the parent.
    summary=audio_seek(dict(section,seekArms=rows,seekPairs=pairs,seekMatched=remote.get("seekMatched")),True)
    summary["scope"]="STREAMED_COMBINED_AV"
    return summary


def publication(report):
    """Score a bounded replay schedule separately from live provider playback."""
    trial=report.get("publication") or {}
    def reject(reason):
        return dict(matched=False,reason=reason,providerLiveAbr="UNVERIFIED")
    if not isinstance(trial,dict) or trial.get("scope")!="CLEAR_REPLAY_CLOCKED_PUBLICATION":
        return reject("NO_PUBLICATION_TRIAL")
    rows,pairs=trial.get("arms"),trial.get("pairs")
    if (trial.get("result")!="MATCHED_SCREEN_ONLY" or report.get("surfaceReleased") is not True
            or not isinstance(rows,list) or len(rows)!=4 or not isinstance(pairs,list) or len(pairs)!=2
            or not all(isinstance(x,dict) for x in rows+pairs)):
        return reject("PUBLICATION_INCOMPLETE")
    sha=trial.get("scheduleSha256")
    span,size,frames=trial.get("durationUs"),trial.get("mediaBytes"),report.get("sampleFrames")
    if (not isinstance(sha,str) or not re.fullmatch("[0-9a-f]{64}",sha)
            or type(span) is not int or not 1_000_000<=span<=10_000_000 or span%250_000
            or type(frames) is not int or not 2<=frames<=1200
            or type(size) is not int or type(report.get("sampleBytes")) is not int
            or not 0<size<=report["sampleBytes"]<=32_000_000
            or not isinstance(trial.get("sampleSha256"),str) or trial.get("sampleSha256")!=report.get("sampleSha256")):
        return reject("PUBLICATION_INPUT_UNVERIFIED")
    if pairs[0].get("firstEngine")==pairs[1].get("firstEngine"):
        return reject("PUBLICATION_ORDER_UNBALANCED")
    for i,pair in enumerate(pairs):
        reason=evaluate(rows[2*i:2*i+2],pair,"publication")
        if reason:
            return reject(reason)
    for row in rows:
        if (row.get("scheduleSha256")!=sha or trial["sampleSha256"]!=row.get("sampleSha256")
                or row.get("decoderInitializations")!=1 or row.get("codecActual")!=report.get("requestedCodec")
                or row.get("httpFaultMode")!="NONE" or row.get("httpOriginErrors")!=0
                or row.get("httpSource") not in ({"MEDIA3_HTTP"} if row["arm"]=="MEDIA3" else
                    {"RUST_CUSTOM_RANGE_SOURCE","RUST_SEEKABLE_HTTP_DESCRIPTOR"})):
            return reject("PUBLICATION_ROUTE_UNVERIFIED")
        if (any(type(row.get(k)) is not int or row[k]<0 for k in (
                "firstWriteUs","lastWriteUs","publishedUs","motionUs","blockedUs","prefixBytes",
                "waitsDuringMotion","httpRequests","httpBytes","decodedFrames","textureUpdates",
                "firstTextureUpdateMs","maxTextureUpdateGapMs"))
                or not row["firstWriteUs"]<=row["motionUs"]<span<=row["publishedUs"]<=row["lastWriteUs"]
                or row["waitsDuringMotion"]<1 or not row["blockedUs"] or row["httpRequests"]<1
                or row["prefixBytes"]!=size or row["httpBytes"]<size or row.get("outputAfterFinalRelease") is not True
                or min(row["decodedFrames"],row["textureUpdates"])*10<frames*9):
            return reject("PUBLICATION_OUTPUT_UNVERIFIED")
    return dict(matched=True,scope=trial["scope"],providerLiveAbr="UNVERIFIED",
                measurements={engine:[dict(firstTextureMs=r["firstTextureUpdateMs"],
                        maxGapMs=r["maxTextureUpdateGapMs"],waitingUs=r["blockedUs"],
                        processCpuPct=100*r["processCpuMs"]/r["elapsedMs"])
                    for r in rows if r["arm"]==engine] for engine in ENGINES})


def audit(report, prior=()):
    if report.get("scope") != "AUTHORIZED_CLEAR_REPLAY_VIDEO_AUDIO_AND_HTTP":
        raise ValueError("Expected the in-app clear replay comparison")
    identified = all(re.fullmatch("[0-9a-f]{%d}"%n, report.get(k) or "") for k,n in
                     (("sourceSha",40),("apkSha256",64),("sampleSha256",64)))
    av = report.get("programmeAv") or {}
    phases = ("","seek","rapidSeek","http","httpRecovery","httpStartup","httpMoving")
    comparisons = {p or "primary":compare(report,p,prior) for p in phases} if identified else {}
    saved = sum(min(c["plannedArms"],c["savedArms"])//2 for c in comparisons.values())
    missing = dict(matched=False,reason="MISSING_IDENTITY")
    camera = transition_pairs(report) if identified else missing
    local = programme_av_pairs(av) if identified else missing
    streamed = programme_av_pairs(av,True) if identified else missing
    current = sum(len(c["matched"]) for c in comparisons.values())
    earlier = sum(len(c["verifiedEarlierPairs"]) for c in comparisons.values())
    coverage = check_coverage(report,phases,current+earlier)
    return dict(result=report.get("result","MISSING"), reason=report.get("reason"), stage=report.get("lastStage"),
                identified=identified, comparisons=comparisons,
                coverageReconciliation=coverage,
                principalVideoCoverage=dict(plannedPairs=17,initialPairSeparate=True,plannedScoredPairs=16,
                    savedPairs=saved,missingPairs=17-saved,verifiedThisRun=current,verifiedPrior=earlier,
                    savedPairsScope="TWO_RAW_ARM_SLOTS", intactPairReceipts=coverage["intactPairReceipts"],
                    unresolvedScoredPairs=16-current-earlier,
                    released=report.get("surfaceReleased") is True),
                cameraScreen=camera,
                cameraWithProgramme=camera_with_programme(report.get("cameraCutover") or {}, av, camera, local, streamed)
                    if identified else missing,
                resizeScreen=transition_pairs(report,True) if identified else dict(matched=False,reason="MISSING_IDENTITY"),
                secondary={p:(report.get(p) or {}).get("result","MISSING") for p in SCOPES},
                continuousResize=((report.get("adaptiveRendition") or {}).get("continuousDecoder") or {}).get("result","MISSING"),
                programmeSeek=audio_seek(report.get("programmeAudio") or {}) if identified else dict(matched=False,reason="MISSING_IDENTITY"),
                combinedSeek=audio_seek(av,True) if identified else dict(matched=False,reason="MISSING_IDENTITY"),
                localAv=faults(av), streamedAv=faults(av.get("http") or {}),
                localAvPairs=local,
                streamedAvPairs=streamed,
                streamedCombinedSeek=streamed_seek(av) if identified else dict(matched=False,reason="MISSING_IDENTITY"),
                publicationScreen=publication(report) if identified else dict(matched=False,reason="MISSING_IDENTITY"),
                missingCapabilities=report.get("playerCapabilityGaps"),
                defaultPlayer="MEDIA3",promotion="NONE",physicalPresentation="UNVERIFIED")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("comparison")
    parser.add_argument("--prior",action="append",default=[],help="Original interrupted player ZIP, repeat as needed")
    args=parser.parse_args()
    print(json.dumps(audit(read(args.comparison),[read(p) for p in args.prior]),indent=2,allow_nan=False))
