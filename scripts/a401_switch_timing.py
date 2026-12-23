"""Offline A4-01 timing audit. Read local summaries or a device ZIP without extraction."""
import argparse
from bisect import bisect_left
from datetime import datetime, timedelta
import json
import math
from pathlib import Path
import statistics
from collections import Counter
from typing import NamedTuple
import re
import zipfile


def summaries(path):
    if path.suffix.lower() != ".zip":
        yield json.loads(path.read_bytes())
        return
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if entry.filename.endswith("-a401-summary.json"):
                if entry.file_size > 32 * 1024 * 1024:
                    raise ValueError("Oversized benchmark summary")
                yield json.loads(archive.read(entry))


def queue_ownership_windows(events, counts):
    """Temporal context only. A SurfaceTexture log ID is not a Java surface ID."""
    terminal = {}
    warnings = []
    for line, repeats in events.items():
        is_terminal = "SCENE_TERMINAL_DETACH " in line or "SCENE_TERMINAL_RELEASE " in line
        if not is_terminal and not ("BufferQueueProducer:" in line and
                ("detachBuffer: slot" in line or "cancelBuffer: slot" in line)):
            continue
        try:
            day, clock, pid = line.split(None, 3)[:3]
            when = datetime.strptime("2000 " + day + " " + clock, "%Y %m-%d %H:%M:%S.%f")
        except ValueError:
            counts["ownershipUnknownTime"] += repeats
            continue
        if is_terminal:
            terminal.setdefault(pid, []).append(when)
        else:
            warnings.append((pid, when, repeats))
    for times in terminal.values():
        times.sort()
    for pid, when, repeats in warnings:
        times = terminal.get(pid, [])
        if not times:
            counts["ownershipNoTerminalReceipt"] += repeats
            continue
        i = bisect_left(times, when)
        near = any(abs((when - t).total_seconds()) <= .25 for t in times[max(i-1, 0):i+1])
        counts["ownershipNearTerminal250ms" if near else "ownershipOutsideTerminal250ms"] += repeats


def codec_generation_windows(events, counts):
    """Correlate by PID, generation and time. Never equate a Java ID with a codec generation."""
    configured, starts, releases, stale = {}, {}, {}, []
    for line in sorted(events):
        if not any(marker in line for marker in ("SCENE_TERMINAL_BEGIN ", "SCENE_TERMINAL_RELEASE ",
                                                  "setting surface generation to ", "receiving stale buffer:")):
            continue
        try:
            day, clock, pid = line.split(None, 3)[:3]
            when = datetime.strptime("2000 " + day + " " + clock, "%Y %m-%d %H:%M:%S.%f")
        except ValueError:
            continue
        if "MediaCodec:" in line and re.search(r"hevc|avc", line, re.I):
            match = re.search(r"setting surface generation to (\d+)", line)
            if match:
                configured.setdefault((pid, match[1]), []).append((when, "HEVC" if "hevc" in line.lower() else "AVC"))
        elif "Codec2-OutputBufferQueue:" in line:
            match = re.search(r"receiving stale buffer: generation (\d+)", line)
            stale.append((pid, when, match[1] if match else None, events[line]))
        elif "SCENE_TERMINAL_" in line:
            fields = dict(re.findall(r"(\w+)=(\d+)", line))
            if "surfaceId" not in fields:
                continue
            owner = (pid, fields["surfaceId"], fields.get("playerId"))
            if "SCENE_TERMINAL_BEGIN " in line:
                starts[owner] = when
            else:
                start = starts.pop(owner, None)
                elapsed = int(fields.get("elapsedUs", "0"))
                if start is None and 0 < elapsed <= 10_000_000:
                    start = when - timedelta(microseconds=elapsed)
                if start is not None and 0 <= (when-start).total_seconds() <= 10:
                    releases.setdefault(pid, []).append((start, when))
    for pid, when, generation, n in stale:
        counts["codecStaleBuffers"] += n
        transitions = configured.get((pid, generation), [])
        if len(transitions) != 1 or transitions[0][0] > when:
            counts["staleUnknownGeneration"] += n
            continue
        configured_at, family = transitions[0]
        counts["staleCodec_" + family] += n
        if (when - configured_at).total_seconds() <= .020:
            counts["staleWithin20msOfSurfaceChange_" + family] += n
        windows = releases.get(pid, [])
        matches = sum(start <= configured_at <= when <= end for start, end in windows)
        if matches == 1:
            counts["staleGenerationDuringRelease"] += n
        elif matches or not windows:
            counts["staleUnknownRelease"] += n
        else:
            counts["staleOutsideRecordedRelease"] += n


def codec_owner_events(events, counts):
    """Keep client index leases separate from Android native BufferQueue slots."""
    owners, codec_threads = set(), {}
    for line in sorted(events):
        if not any(marker in line for marker in ("CODEC_OWNER_", "CCodec ", "CCodec:",
                "LegacyMessageQueue: Handler (android.media.MediaCodec$EventHandler)")):
            continue
        _, _, pid, tid, _ = line.split(None, 4)
        thread = pid, tid
        if re.search(r"CCodec *:", line):
            match = re.search(r"allocate\(([^)]+)\)", line)
            if match:
                name = match[1].lower().split(".")
                codec_threads[thread] = ("AAC" if "aac" in name else "HEVC" if "hevc" in name else "other")
            elif "state->set(RELEASED)" in line:
                codec_threads.pop(thread, None)
        elif "LegacyMessageQueue:" in line:
            counts["deadHandlerSender_" + codec_threads.get(thread, "unknown")] += events[line]
        else:
            fields = dict(re.findall(r"(\w+)=([\w.-]+)", line))
            if fields.get("role") not in ("video", "audio") or not fields.get("generation", "").isdigit():
                continue
            identity = pid, fields["role"], fields["generation"]
            if "CODEC_OWNER_STARTED " in line:
                owners.add(identity)
                counts["clientCodecStarted_" + fields["role"]] += 1
            elif "CODEC_OWNER_RETIRED " in line:
                if identity not in owners:
                    counts["clientCodecMissingStart"] += 1
                owners.discard(identity)
                counts["clientCodecReleased_" + fields["role"] if fields.get("released") == "true"
                       else "clientCodecReleaseUnconfirmed"] += 1
                for key in ("leaseViolations", "reclaimedByCodec", "discardedAtRelease"):
                    if fields.get(key, "").isdigit():
                        counts[key] += int(fields[key])
            elif "CODEC_OWNER_INVALID_RETURN " in line:
                counts["clientInvalidIndexReturn"] += events[line]
    # May simply be an active codec at the end of a partial recording.
    if owners:
        counts["clientCodecWithoutReleaseReceipt"] += len(owners)


def selection_health(events, counts):
    """Count overlapping symptoms only within paired selection windows in the same PID."""
    active = {}
    markers = {
        "CAMERA_AUDIO_UNDERRUN ": "audioUnderrun",
        "dequeueBuffer: waitForFreeSlotThenRelock: timeout": "dequeueTimeout",
        "detachBuffer: slot": "detachWarning",
        "cancelBuffer: slot": "cancelWarning",
        "MAIN_THREAD_STALL ": "mainStall",
        "CAMERA_HANDOFF refused=": "handoffRefused",
        "CAMERA_PRECOMMIT_PAUSED ": "handoffPaused",
        "phase=REBUFFER ": "rebuffer",
        "Skipped ": "skippedReport",
        "CAMERA_METADATA_PLAN ": "metadataPlan",
        "CAMERA_METADATA_RESIZE ": "metadataResize",
    }
    for line in sorted(events):
        parts = line.split(None, 5)
        if len(parts) < 6 or not parts[2].isdigit():
            continue
        pid = parts[2]
        begin = re.search(r"SELECTION_BEGIN id=(\d+)\b", line)
        if begin:
            if pid in active:
                counts["selectionUnpaired"] += 1
            active[pid] = (begin[1], Counter())
            continue
        if pid not in active:
            continue
        key, symptoms = active[pid]
        if "SELECTION_RESULT_SUMMARY " in line:
            try:
                end = json.loads(line.split("SELECTION_RESULT_SUMMARY ", 1)[1])
            except ValueError:
                continue
            if isinstance(end, dict) and str(end.get("id")) == key:
                counts["selectionPaired"] += 1
                counts.update(symptoms)
                del active[pid]
            continue
        for marker, name in markers.items():
            if marker in line:
                symptoms["selectionOverlap_" + name] += events[line]
    if active:
        counts["selectionUnpaired"] += len(active)


def avc_swaps(proof, labels, trace=None):
    """A matched first submission, subsequent swap and texture update, never scanout."""
    if not isinstance(proof, dict) or proof.get("scope") != "AVC_MATCHED_EGL_SWAPS":
        return False
    if trace is None:
        trace = {}
    sources = proof.get("sources")
    retained = proof.get("retainedProjection", False)
    if type(retained) is not bool:
        return False
    if "avcGeneration" in trace and (type(trace["avcGeneration"]) is not int or
                                    trace["avcGeneration"] != proof.get("generation")):
        return False
    minimum = 1 if retained and trace.get("operation") == "REMOVE" else 2
    if not all(isinstance(ids, list) and minimum <= len(ids) <= 8 and
               all(isinstance(label, str) and label.strip() for label in ids) and len(set(ids)) == len(ids)
               for ids in (labels, sources)) or set(labels) != set(sources):
        return False
    if retained:
        timing = trace.get("switchTiming")
        if timing is not None and not isinstance(timing, dict):
            return False
        commit = (timing or {}).get("projectionCommit")
        if commit is not None and (not isinstance(commit, dict)
                or type(commit.get("generation")) is not int or commit["generation"] != proof.get("generation")
                or ("visible" in commit and (type(commit["visible"]) is not int or commit["visible"] != len(labels)))):
            return False
    first, confirmed, texture = (proof.get(k) for k in ("firstMs", "confirmedMs", "textureMs"))
    return (all(type(v) in (int, float) and math.isfinite(v) for v in (first, confirmed, texture))
            and 0 <= first < confirmed <= texture
            and type(proof.get("generation")) is int and proof["generation"] > 0
            and type(proof.get("latestProgrammeUs")) is int and proof["latestProgrammeUs"] >= 0)


def active_avc_owner(receipt, generation):
    """A released earlier codec may be reported alongside the current owner."""
    if not isinstance(receipt, str):
        return False
    match = re.fullmatch(
        rf"generation={generation} owned=1 running=1 interruptedOrFailed=[0-9]+ releaseFailures=0"
        r"(?: terminalGeneration=([1-9][0-9]{0,18}) inputAcquired=[0-9]+ inputQueued=[0-9]+"
        r" outputAcquired=[0-9]+ outputReturned=[0-9]+ unmatchedOutput=[0-9]+"
        r" terminalInterruptedOrFailed=(?:true|false) terminalReleased=true)?", receipt)
    return bool(match and (match[1] is None or int(match[1]) < generation))


def matched_submission(row):
    proof = row.get("avcMotion")
    atlas = row.get("eglMotionEvidence") == "MATCHED_ATLAS_MOTION"
    if proof is None:
        return atlas and row.get("frameEvidenceScope") != "AVC_MATCHED_EGL_SWAPS"
    ids = row.get("requestedChannelIds")
    if (atlas or row.get("frameEvidenceScope") != "AVC_MATCHED_EGL_SWAPS"
            or not isinstance(ids, list) or type(row.get("targetFeeds")) is not int or len(ids) != row["targetFeeds"]
            or not all(type(i) is int for i in ids)
            or not avc_swaps(proof, [f"channel-{i}" for i in ids], row)):
        return False
    if "avcDescriptors" in row or "parkedAvcPlayers" in row:
        parked, descriptors, players = (row.get(k) for k in ("parkedAvcPlayers", "avcDescriptors", "localPlayers"))
        if (not all(type(n) is int and n >= 0 for n in (parked, descriptors, players))
                or parked + descriptors != len(ids) - 1 or players != parked + 1):
            return False
    if (row.get("avcPhase") != "SINGLE_ACTIVE" or type(row.get("observedVideoDecoders")) is not int
            or row["observedVideoDecoders"] != 1
            or not active_avc_owner(row.get("avcCodecOwnership"), proof["generation"])):
        return False
    # The trace uses tap time. Both handler-relative observations must share an offset.
    elapsed = edit_breakdown(row)["motionMs"]
    update = row.get("handlerToAvcTextureUpdateMs")
    return (elapsed is not None and elapsed >= proof["firstMs"] and
            type(update) in (int, float) and math.isfinite(update) and
            math.isclose(update - elapsed, proof["textureMs"] - proof["firstMs"], abs_tol=1e-6))


def switch_diagnostics(edit):
    """Only internal timestamps. Never credit a staged swap as displayed motion."""
    def valid(value):
        return type(value) in (float, int) and 0 <= value < 2**63 and math.isfinite(value)

    values = {}
    queue = edit.get("cameraQueue")
    if isinstance(queue, dict) and queue.get("scope") == "MEDIA3_QUEUE_TO_CODEC_CALLBACK_NOT_DISPLAY":
        resume = queue.get("swapToResumeNs")
        if valid(resume):
            values["swapToResume"] = resume / 1e6
        verified, published = queue.get("verifiedFromTapNs"), queue.get("publishedFromTapNs")
        if valid(verified) and valid(published) and published >= verified:
            values["verifyToPublish"] = (published - verified) / 1e6
    staged = edit.get("stagedEgl")
    if isinstance(staged, dict) and staged.get("scope") == "STAGED_TEXTURE_SWAPS_NOT_QUALIFICATION":
        gap = staged.get("maxBridgedSwapGapMs")
        frames, delta = staged.get("uniqueFrames"), staged.get("ptsAdvanceUs")
        if (staged.get("retainedMoving") is True and type(frames) is int and frames >= 2 and
                type(delta) is int and delta > 0 and valid(gap)):
            values["retainedSwapGap"] = gap
    timing = edit.get("switchTiming")
    activation = timing.get("verifiedReadinessAtActivation") if isinstance(timing, dict) else None
    if isinstance(activation, dict):
        supply = activation.get("incomingSupply")
        if isinstance(supply, list) and 1 <= len(supply) <= 8:
            for key in ("MASTER", "PLAYLIST", "INIT", "VIDEO", "RESIDENT", "UNKNOWN"):
                if key in supply:
                    values["supply_" + key] = supply.count(key)
    return values


class PickerCohort(NamedTuple):
    content: int
    visible: int
    installed: int
    speed: float
    readiness: str
    requested: tuple
    added: tuple
    supply: tuple
    flags: tuple
    heights: tuple
    queued_start_us: int | None


def picker_latency(edit):
    """Decompose measured time. Keep failures and incomplete edges out of matched counts."""
    def valid(n):
        return type(n) in (int, float) and math.isfinite(n) and n >= 0
    receipt = edit.get("input")
    timing = edit.get("switchTiming")
    if not isinstance(receipt, dict) or not isinstance(timing, dict):
        return None
    source = receipt.get("source")
    if source not in ("ANDROID_POINTER_DISPATCH", "ANDROID_KEY_DISPATCH", "APP_SCRIPTED_HANDLER", "NON_POINTER_BUTTON_ACTIVATION"):
        return None
    intent = timing.get("atIntent")
    proof = timing.get("verifiedReadinessAtActivation")
    if not isinstance(intent, dict) or not isinstance(proof, dict):
        return None
    requested, added = edit.get("requestedSources"), edit.get("addedSources")
    if not isinstance(requested, list) or not isinstance(added, list) or not added or not all(
            isinstance(name, str) for name in requested + added):
        return None
    supply = proof.get("incomingSupply")
    if not isinstance(supply, list) or not all(isinstance(item, str) for item in supply):
        return None
    tap, handler = edit.get("tapMonotonicNs"), receipt.get("handlerNs")
    motion, arms = edit.get("firstMovingRequestedAtlasEglMs"), timing.get("arms")
    if (edit.get("outcome") != "MOVING_REQUESTED_ATLAS" or edit.get("hasMovingRequestedEglEdge") is not True
            or type(handler) is not int or type(tap) is not int or not 0 < handler <= tap
            or not valid(motion) or not isinstance(arms, list) or not arms or not isinstance(arms[-1], dict)):
        return None
    arm = arms[-1].get("atMs")
    if not valid(arm) or arm > motion:
        return None
    # Match only within this export. A match still cannot control for network
    # timing, thermal state, or distance to the next safe cut.
    if (not requested or len(set(requested)) != len(requested) or len(set(added)) != len(added)
            or not set(added).issubset(requested) or not all(requested)
            or any(type(n) is not int or n <= 0 for n in (
                edit.get("contentId"), intent.get("visibleCount"), intent.get("installedCount")))):
        return None
    flags = intent.get("advancing"), proof.get("retainedVerified"), proof.get("warmReady")
    if any(flag is not None and type(flag) is not bool for flag in flags):
        return None
    heights = edit.get("observedRenditionHeights")
    quality = tuple(heights.get(name) for name in requested) if isinstance(heights, dict) else ()
    if not all(type(h) is int and h > 0 for h in quality):
        quality = ()
    queued = intent.get("firstQueuedInternalStartUs")
    cohort = PickerCohort(edit["contentId"], intent["visibleCount"], intent["installedCount"],
                          intent.get("playbackSpeed"), proof.get("state"), tuple(requested),
                          tuple(added), tuple(supply), flags, quality,
                          queued if type(queued) is int and queued >= 0 else None)
    if (not valid(cohort.speed) or cohort.speed == 0 or not isinstance(cohort.readiness, str)
            or cohort.readiness in ("", "UNVERIFIED") or len(supply) != len(added)
            or any(value in ("", "UNKNOWN", "UNVERIFIED") for value in supply)):
        return None
    dispatch = receipt.get("remoteKeyUpDispatchToHandlerMs" if source == "ANDROID_KEY_DISPATCH" else "touchUpDispatchToHandlerMs")
    return cohort, source, {
        "upToHandler": dispatch if valid(dispatch) else None,
        "handlerToArm": (tap - handler) / 1e6 + arm,
        "armToSubmission": motion - arm,
        "handlerToSubmission": (tap - handler) / 1e6 + motion,
    }


def picker_comparison(rows):
    scripted, manual = {}, []
    for cohort, source, times in rows:
        if source == "APP_SCRIPTED_HANDLER":
            if cohort.heights and None not in cohort.flags and cohort.queued_start_us is not None:
                scripted.setdefault(cohort, []).append(times)
        else:
            manual.append((cohort, source, times))
    for cohort, source, times in manual:
        comparison = scripted.get(cohort, [])
        print("Picker observation", source, "visible", cohort.visible, "added", len(cohort.added),
              "supply", list(cohort.supply), "heights", list(cohort.heights) or "UNVERIFIED",
              "queuedStartUs", cohort.queued_start_us,
              "matchedScriptedCohort", bool(comparison),
              "ms", {key: round(n, 2) if n is not None else None for key, n in times.items()})
        if comparison:
            stages = ("handlerToArm", "armToSubmission", "handlerToSubmission")
            baseline = {key: statistics.median(row[key] for row in comparison) for key in stages}
            print("Matched scripted edits", len(comparison),
                  "medianMs", {key: round(n, 2) for key, n in baseline.items()},
                  "manualMinusMedianMs", {key: round(times[key] - baseline[key], 2) for key in stages})


def prepared_apply_logs(events, reports):
    """Find the raw warmup and handoff receipts for each supplemental Apply."""
    applies, warmups = {}, {}
    for line in sorted(events):
        match = re.match(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d+) +(\d+) +\d+ [A-Z] PitwallPlanT: "
                         r"(SELECTION_BEGIN|PICKER_WARM|PICKER_ARCHIVE_PREPARATION(?:_DECLINED)?) (.*)$", line)
        if not match:
            continue
        when, pid, event, message = match.groups()
        fields = dict(re.findall(r"\b(\w+)=([\w.-]+)", message))
        if event == "SELECTION_BEGIN" and fields.get("origin") == "PICKER_APPLY":
            key = (pid, fields.get("content"), fields.get("id"))
            applies.setdefault(key, []).append((when, fields))
        elif "epoch" in fields and fields["epoch"].isdigit():
            warmups.setdefault((pid, fields["epoch"]), []).append((when, event, fields))

    for report in reports:
        measurement = (report.get("preparedPickerProbe") or {}).get("measurement") or {}
        trace, handler = measurement.get("traceId"), measurement.get("handlerNs")
        pid = re.fullmatch(r"(\d+)-\d+", report.get("captureId") or "")
        if not pid or type(trace) is not int or type(handler) is not int or handler <= 0:
            continue
        key = (pid[1], str(report.get("contentId")), str(trace))
        candidates = [(when, fields) for when, fields in applies.get(key, []) if fields.get("tapNs", "").isdigit()
                      and 0 <= int(fields["tapNs"])-handler <= 250_000_000 and fields.get("warmEpoch", "").isdigit()]
        row = dict(run=report.get("run"), trace=trace, scope="RAW_PICKER_EVENTS_ONLY")
        if len(candidates) != 1:
            yield dict(row, status="NO_UNIQUE_APPLY")
            continue
        when, apply = candidates[0]
        epoch = apply["warmEpoch"]
        observed = warmups.get((pid[1], epoch), [])
        prior = [fields for at, event, fields in observed if at <= when and event == "PICKER_WARM"]
        promotion = [fields for fields in prior if fields.get("result") in ("PROMOTED", "PROMOTION_SCOPE_MISMATCH")]
        lookup = [fields for at, event, fields in observed if at >= when and event == "PICKER_WARM"
                  and fields.get("result") == "FOREGROUND_LOOKUP"]
        staged = [fields.get("group") for at, event, fields in observed if at <= when
                  and event == "PICKER_ARCHIVE_PREPARATION" and fields.get("state") == "STAGED"]
        declines = [fields.get("reason", fields.get("type", "UNRECORDED")) for at, event, fields in observed
                    if at <= when and event == "PICKER_ARCHIVE_PREPARATION_DECLINED"]
        latest = promotion[0] if len(promotion) == 1 else {}
        start = [fields.get("positionMs", "") for fields in prior if fields.get("result") == "SCHEDULED"]
        delta = latest.get("replayAdvanceMs", "")
        if not delta and len(start) == 1 and start[0].isdigit() and apply.get("positionMs", "").isdigit():
            delta = str(int(apply["positionMs"]) - int(start[0]))
        fragments = lookup[0].get("fragmentConsumption", "") if len(lookup) == 1 else ""
        exact = latest.get("exactResidentParent")
        yield dict(row, status="OBSERVED", epoch=int(epoch), promotion=latest.get("result", "UNVERIFIED"),
                   replayAdvanceMs=int(delta) if re.fullmatch(r"-?\d{1,19}", delta) else None,
                   exactResidentParent=exact == "true" if exact in ("true", "false") else None,
                   stagedGroups=staged, stagingDeclines=declines,
                   foregroundFragmentReads=int(fragments) if fragments.isdigit() else None)


def runtime_evidence(path, picker_rows=None, prepared_rows=None):
    """Count direct logcat records once across overlapping exports in one ZIP."""
    events = Counter()
    pattern = re.compile(r"^\d\d-\d\d \d\d:\d\d:\d\d\.\d+ +\d+ +\d+ [A-Z] "
                         r"(MediaCodec|CCodec *|Codec2-OutputBufferQueue|BufferQueueProducer|GrandVisorSingleDecoder|PitwallPlayback|PitwallFrames|PitwallPlanT|LegacyMessageQueue|Choreographer|app\.grandvisor): ")
    with zipfile.ZipFile(path) as archive:
        for entry in archive.infolist():
            if not entry.filename.endswith(".log.txt"):
                continue
            if entry.file_size > 128 * 1024 * 1024:
                raise ValueError("Oversized device log")
            part = Counter()
            with archive.open(entry) as stream:
                for raw in stream:
                    if raw.startswith(b"SELECTION_RESULT {") and len(raw)<1024*1024:
                        try:
                            edit=json.loads(raw[17:])
                        except (ValueError, UnicodeError):
                            continue
                        if not isinstance(edit,dict):
                            continue
                        tap_id = edit.get("tapMonotonicNs")
                        if picker_rows is not None and type(tap_id) is int and tap_id not in picker_rows:
                            observed = picker_latency(edit)
                            if observed is not None:
                                picker_rows[tap_id] = observed
                        metrics = switch_diagnostics(edit)
                        if type(tap_id) is int and tap_id > 0 and metrics:
                            part[f"EDIT_TIMING tap={tap_id} " + " ".join(
                                f"{key}={value:.6f}" for key, value in metrics.items())] = 1
                        receipt=edit.get("input")
                        source=receipt.get("source") if isinstance(receipt,dict) else None
                        if source in ("ANDROID_POINTER_DISPATCH","ANDROID_KEY_DISPATCH","NON_POINTER_BUTTON_ACTIVATION",
                                      "TILE_HANDLER","TILE_MENU","MAP_ADD","MAP_REPLACE","MAP_REMOVE"):
                            ms=edit.get("firstMovingRequestedAtlasEglMs")
                            measured=(type(ms) in (float,int) and math.isfinite(ms) and ms>=0 and
                                      edit.get("hasMovingRequestedEglEdge") is True and
                                      edit.get("outcome") in (None, "MOVING_REQUESTED_ATLAS"))
                            proof = edit.get("avcMotion")
                            if proof is not None:
                                source = "AVC_" + source
                                measured = (edit.get("outcome") == "MOVING_REQUESTED_AVC" and
                                            edit.get("hasMovingRequestedEglEdge") is False and
                                            avc_swaps(proof, edit.get("requestedSources"), edit))
                                ms = proof["firstMs"] if measured else None
                            if isinstance(edit.get("tapMonotonicNs"),int):
                                tap = edit["tapMonotonicNs"]
                                details = ""
                                handler = receipt.get("handlerNs")
                                for field, key in (("handlerNs","handler"), ("touchDownDispatchNs","down"),
                                                   ("touchUpDispatchNs","activation")):
                                    tick = receipt.get(field)
                                    if measured and isinstance(tick, int) and 0 < tick <= tap:
                                        details += f" {key}={ms + (tap-tick)/1e6:.4f}"
                                feedback = receipt.get("feedbackFrameCommitNs")
                                if isinstance(handler, int) and isinstance(feedback, int) and 0 < handler <= feedback:
                                    details += f" feedback={(feedback-handler)/1e6:.4f}"
                                window = edit.get("uiWindow")
                                if isinstance(window, dict) and window.get("frames", 0):
                                    for field in ("worstNs", "layoutNs", "drawNs", "syncNs", "commandNs", "swapNs"):
                                        duration = window.get(field)
                                        if isinstance(duration, int) and duration >= 0:
                                            details += f" {field}={duration}"
                                outcome = edit.get("outcome")
                                if outcome in ("SUPERSEDED", "OUTPUT_CHANGED", "LOGGING_STOPPED", "TIMEOUT",
                                               "PLAYBACK_STOPPED", "PLAY_OFFER_UNAVAILABLE"):
                                    details += f" outcome={outcome}"
                                elif isinstance(outcome, str) and outcome.startswith("ARCHIVE_FAILED_"):
                                    details += " outcome=ARCHIVE_FAILED"
                                candidate = avc_picker_candidate(edit)
                                if candidate:
                                    details += " avcPicker=" + candidate["status"]
                                    if candidate["status"] == "STORED":
                                        records = candidate.get("candidates", [candidate])
                                        details += f" avcCandidateCount={len(records)}"
                                        details += " avcCandidateBytes=" + str(sum(c["bytes"] or 0 for c in records))
                                        details += " avcUnknownSizes=" + str(sum(c["bytes"] is None for c in records))
                                        details += " avcResident=" + str(sum(c.get("previouslyResident") is True for c in records))
                                        for i, record in enumerate(records):
                                            if "observedAgoMs" in record:
                                                details += f" avcAge{i}={record['observedAgoMs']}"
                                gop = avc_picker_gop(edit)
                                if gop:
                                    details += " avcGop=" + gop["status"]
                                    if gop["status"] == "OBSERVED":
                                        for field in ("cadenceUs", "groups", "maxFrames", "peakBytes", "incomingCount"):
                                            details += f" avcGop_{field}={gop[field]}"
                                bodies = avc_picker_bodies(edit)
                                if bodies:
                                    details += " avcBodies=" + bodies["status"]
                                    if bodies["status"] == "OBSERVED":
                                        for field in BODY_TOTALS:
                                            details += f" avcBodies_{field}={bodies[field]}"
                                timeline = avc_parent_timeline(edit)
                                if timeline:
                                    details += " avcParents=" + timeline["status"]
                                    for i, parent in enumerate(timeline.get("parents", [])):
                                        details += f" parent{i}={parent.get('reason', parent['stage'])}"
                                        if "armedNs" in parent:
                                            details += f" parent{i}_cutKind={parent['cutKind']}"
                                        for key in ("sampledNs", "armedNs", "claimedNs", "rejectedNs"):
                                            if key in parent:
                                                details += f" parent{i}_{key}={parent[key]}"
                                part[f"MANUAL source={source} tap={tap} ms={ms if measured else -1}{details}"] = 1
                        continue
                    if len(raw) > 4096:
                        continue
                    line = raw.decode("utf-8", "replace").rstrip()
                    # DiagnosticHistory stores additional occurrences and a
                    # sample, which is not an extra event. Merge before expanding.
                    if re.match(r"^BUFFER_QUEUE_TIMEOUT repeats=[0-9]{1,9} .*last=.*BufferQueueProducer: .*dequeueBuffer: waitForFreeSlot", line):
                        part[line] += 1
                        continue
                    if line.startswith(("SCENE_NATIVE_QUEUE scope=PROCESS_LOG_ORDER ",
                                        "SCENE_QUEUE_WINDOW scope=PROCESS_LOG_OVERLAP ", "A401_PICKER_HOST ")):
                        part[line] += 1
                        continue
                    match = pattern.match(line)
                    if match and any(marker in line for marker in (
                        "setting surface generation to ", "receiving stale buffer:", "SCENE_TERMINAL_BEGIN ",
                        "SELECTION_BEGIN ", "SELECTION_RESULT_SUMMARY ", "CAMERA_METADATA_PLAN ",
                        "CAMERA_PRECOMMIT_PAUSED ", "CAMERA_HANDOFF refused=", "CAMERA_METADATA_RESIZE ",
                        "CAMERA_CLAIM_RELEASE ", "CAMERA_CLAIM_RELEASE_FAILED ",
                        "CAMERA_CLAIM_RELEASE_DEFERRED ", "CAMERA_STAGED_REDUCTION ",
                        "CAMERA_PICKER_RETAIN ", "CAMERA_PICKER_TRANSFER ", "SCENE_ASYNC_FENCE_WAIT ",
                        "CAMERA_DISTANT_PREFETCH_DEFER ", "CAMERA_DISTANT_LOAD_HOLD ", "CAMERA_BOUNDARY ",
                        "CAMERA_CACHE_LOOKUP ", "CAMERA_CACHE_DISPOSITION ", "CAMERA_CACHE_RESIDENT ",
                        "CAMERA_CUT_MISSED ", "CAMERA_REFILL ", "CAMERA_SEEK_SUCCESSOR ", "CAMERA_EXPANSION_CONTINUES ",
                        "CODEC_OWNER_", "allocate(", "state->set(RELEASED)",
                        "BufferQueueProducer:", "SCENE_CODEC_INPUT_ATTACH ", "SCENE_CODEC_INPUT_DETACH ", "CAMERA_TRANSFER ",
                        "PICKER_WARM ", "PICKER_ARCHIVE_PREPARATION ", "PICKER_ARCHIVE_PREPARATION_DECLINED ",
                        "CAMERA_CACHE_TIER ", "SCENE_TERMINAL_DETACH",
                        "Choreographer: Skipped ", " GC freed ", "Long monitor contention with owner PitwallLogFlush ",
                        "CAMERA_CLEANUP ", "CAMERA_RETAIN_INPUTS ", "CAMERA_RETAIN_SKIPPED ",
                        "CAMERA_SEEK_SOURCE ", "CAMERA_SEEK_DELIVERY ", "CAMERA_AUDIO_UNDERRUN ", "CAMERA_RETENTION_COST ",
                        "CAMERA_SEEK_REBUILD ", "SCENE_TERMINAL_RELEASE ", "ARCHIVE_SPLICE_RETIRE_FAILED ",
                        "PICKER_ADMISSION ", "CAMERA_UNDO_YIELD ", "PICKER_PARENT_CONSUMED ",
                        "CAMERA_PROJECTION_DECLINED ", "CAMERA_HOST_RETAINED ", "CAMERA_SEEK_REUSE ",
                        "CAMERA_LOCAL_INDEX ", "ARCHIVE_VOD_FETCH_DETAIL ", "CAMERA_METADATA_PLAN ", "A2_MEDIA_REQUEST ",
                        "CAMERA_WINDOW ", "CAMERA_FEEDBACK ", "sending message to a Handler on a dead thread",
                        "CAMERA_STORE_DECLINED ", "CAMERA_SOURCE_STORE ", "VIEWER_FIRST_COMMIT ", "MAIN_THREAD_STALL ",
                        "SINGLE_DECODER_SCENE ", "PitwallFrames: role=player ", "CAMERA_GOP_INDEX ",
                        "CAMERA_SOURCE_CUT_REJECT ", "SCENE_CODEC_RELEASE ", "event=avcTrackInventory ", "AVC_OWNER ", "AVC_PROGRAMME_CLOCK ", "AVC_TRANSPORT_REJECT ", "CAMERA_EARLY_INPUT ", "AVC_PHASE_INPUT ", "AVC_PHASE_COST ", "TERMINAL_OWNER_RELEASE ", "AVC_WINDOW ", "AVC_SWAP ", "phase=REBUFFER ")):
                        part[line] += 1
            events |= part
    if prepared_rows is not None:
        prepared_rows.extend(prepared_apply_logs(events, summaries(path)))
    counts = Counter()
    selection_health(events, counts)
    queue_ownership_windows(events, counts)
    codec_generation_windows(events, counts)
    codec_owner_events(events, counts)
    transfer_ms = {}
    for line in events.elements():
        fields = dict(re.findall(r"(\w+)=([\w.-]+)", line))
        if line.startswith("EDIT_TIMING "):
            for key, value in fields.items():
                if key.startswith("supply_"):
                    counts[key] += int(float(value))
                elif key != "tap":
                    transfer_ms.setdefault(key, []).append(float(value))
        elif "GrandVisorSingleDecoder: AVC_PROGRAMME_CLOCK " in line:
            state = fields.get("result", "")
            if re.fullmatch("[A-Z_]{1,40}", state):
                counts["avcProgrammeClock_" + state] += 1
            for key in ("startDeltaUs", "durationDeltaUs"):
                delta = fields.get(key, "")
                if re.fullmatch("-?[0-9]{1,19}", delta):
                    counts["avcAbsMax_" + key] = max(counts["avcAbsMax_" + key], abs(int(delta)))
        elif "GrandVisorSingleDecoder: AVC_TRANSPORT_REJECT " in line:
            proof, camera, segment = (fields.get(k, "") for k in ("proof", "camera", "segment"))
            if re.fullmatch("[A-Z_]{1,48}", proof) and all(
                    re.fullmatch("[0-9]{1,10}", n) for n in (camera, segment)):
                counts[f"avcTransport_{proof}_camera{camera}_segment{segment}"] += 1
            else:
                counts["avcTransportIncomplete"] += 1
        elif "GrandVisorSingleDecoder: CAMERA_EARLY_INPUT " in line:
            if fields.get("result") == "DECLINED":
                counts["earlyInputDeclined"] += 1
            elif (fields.get("result") == "INSPECTED" and fields.get("origin") in ("CACHE", "FLIGHT")
                  and re.fullmatch("[1-9][0-9]{0,8}", fields.get("bytes", ""))):
                counts["earlyInputInspected"] += 1
                counts["earlyInputInspectedBytes"] += int(fields["bytes"])
                counts["earlyInputInspectedBytes_" + fields["origin"]] += int(fields["bytes"])
            elif fields.get("stored") in ("true", "false") and re.fullmatch("[0-9]{1,9}", fields.get("bytes", "")):
                counts["earlyInputReads"] += 1
                counts["earlyInputBytes"] += int(fields["bytes"])
                counts["earlyInputStored"] += fields["stored"] == "true"
            else:
                counts["earlyInputIncomplete"] += 1
        elif "GrandVisorSingleDecoder: AVC_PHASE_INPUT " in line:
            full, admitted = (fields.get(k, "") for k in ("fullBytes", "admittedBytes"))
            if all(re.fullmatch("[0-9]{1,19}", v) for v in (full, admitted)) and 0 <= int(admitted) <= int(full) and int(full):
                mode = "DECLINED" if not int(admitted) else "FULL" if int(admitted) == int(full) else "BOUNDED"
                counts["avcPhaseInput_" + mode] += 1
        elif "GrandVisorSingleDecoder: AVC_PHASE_COST " in line:
            for key in ("inputBytes", "heapBytes", "pictureBytes", "totalBytes", "codecRate"):
                value = fields.get(key, "")
                if re.fullmatch("[0-9]{1,19}", value):
                    counts["avcProjectedPeak_" + key] = max(counts["avcProjectedPeak_" + key], int(value))
        elif "PitwallPlayback: TERMINAL_OWNER_RELEASE " in line:
            if re.fullmatch("[0-9]{1,19}", fields.get("elapsedUs", "")):
                transfer_ms.setdefault("terminalOwnerRelease", []).append(int(fields["elapsedUs"]) / 1000)
        elif line.startswith("MANUAL "):
            lane="manual_"+fields["source"]
            for key in ("handler","activation","down","feedback"):
                if key in fields:
                    transfer_ms.setdefault(lane+"_"+key,[]).append(float(fields[key]))
            for key in ("worstNs", "layoutNs", "drawNs", "syncNs", "commandNs", "swapNs"):
                if key in fields:
                    transfer_ms.setdefault(lane+"_window_"+key[:-2], []).append(int(fields[key])/1e6)
            if "outcome" in fields:
                counts[lane+"_"+fields["outcome"]] += 1
            if "avcPicker" in fields:
                counts[lane+"_avcPickerBeforeApply_"+fields["avcPicker"]] += 1
                if "avcCandidateCount" in fields:
                    counts[lane+"_avcCandidatesObserved"] += int(fields["avcCandidateCount"])
                    for field, suffix in (("avcCandidateBytes", "BytesObserved"), ("avcUnknownSizes", "SizeUnknown"),
                                          ("avcResident", "PreviouslyResident")):
                        if int(fields[field]):
                            counts[lane+"_avcCandidate"+suffix] += int(fields[field])
                    for i in range(int(fields["avcCandidateCount"])):
                        if f"avcAge{i}" in fields:
                            transfer_ms.setdefault(lane+"_avcCandidateAge", []).append(int(fields[f"avcAge{i}"]))
            if "avcGop" in fields:
                prefix = lane + "_avcPickerGopBeforeApply_"
                counts[prefix + fields["avcGop"]] += 1
                if fields["avcGop"] == "OBSERVED":
                    counts[prefix + "cadenceUs_" + fields["avcGop_cadenceUs"]] += 1
                    for key in ("groups", "incomingCount"):
                        counts[prefix + key] += int(fields["avcGop_" + key])
                    for key in ("maxFrames", "peakBytes"):
                        counts[prefix + key] = max(counts[prefix + key], int(fields["avcGop_" + key]))
            if "avcBodies" in fields:
                prefix = lane + "_avcPickerBodiesBeforeApply_"
                counts[prefix + fields["avcBodies"]] += 1
                if fields["avcBodies"] == "OBSERVED":
                    for key in BODY_TOTALS:
                        counts[prefix + key] += int(fields["avcBodies_" + key])
            if "avcParents" in fields:
                prefix = lane + "_avcParents_"
                counts[prefix + fields["avcParents"]] += 1
                for i in range(24):
                    if f"parent{i}" not in fields:
                        break
                    counts[prefix + "outcome_" + fields[f"parent{i}"]] += 1
                    kind = fields.get(f"parent{i}_cutKind")
                    if kind:
                        counts[prefix + "armed_" + kind] += 1
                        if fields[f"parent{i}"] == "CLAIMED":
                            counts[prefix + "claimed_" + kind] += 1
                    for key in ("sampledNs", "armedNs", "claimedNs", "rejectedNs"):
                        stamp = fields.get(f"parent{i}_{key}")
                        if stamp:
                            transfer_ms.setdefault(prefix + key[:-2] + "FromIntent", []).append(int(stamp)/1e6)
            if float(fields["ms"])>=0:
                transfer_ms.setdefault(lane,[]).append(float(fields["ms"]))
            else:
                counts[lane+"_unverified"]+=1
        elif line.startswith("SCENE_NATIVE_QUEUE "):
            # Window sums are a breakdown of existing events. Never add them
            # to logcat counts or imply ownership of a particular native slot.
            for name in ("activePollOverlap","terminalPollOverlap","terminalOverlap","playbackOverlap",
                         "unclassified","releasePlaceholder","nativeFree","nativeAcquired","clientInvalidReturns"):
                if fields.get(name,"").isdigit():
                    counts["nativeWindow_"+name] += int(fields[name])
        elif "CAMERA_SEEK_SUCCESSOR " in line:
            counts["successor_"+fields.get("stage","unknown")] += 1
        elif "CAMERA_EXPANSION_CONTINUES " in line:
            counts["retainedPendingExpansion"] += 1
            counts["expansionClose_"+fields.get("stage", "UNRECORDED")] += 1
        elif line.startswith("A401_PICKER_HOST "):
            counts["pickerHost_"+fields.get("host","UNKNOWN")+"_"+fields.get("reason","UNRECORDED")] += 1
        elif "CAMERA_STAGED_REDUCTION " in line:
            counts["stagedReduction_"+fields.get("state","UNKNOWN")+"_"+fields.get("result","UNKNOWN")] += 1
        elif "CAMERA_CLAIM_RELEASE " in line and fields.get("scope") == "OLD_VIDEO_CACHE":
            # This event concerns old compressed pictures only. Publication
            # and observed single-source operation have independent deadlines.
            counts["claimVideoReleases"] += 1
            if fields.get("releasedBytes","").isdigit():
                counts["claimVideoReleasedBytes"] += int(fields["releasedBytes"])
            if fields.get("elapsedUs","").isdigit():
                transfer_ms.setdefault("claimVideoRelease", []).append(int(fields["elapsedUs"])/1e3)
        elif "CAMERA_CLAIM_RELEASE_FAILED " in line:
            counts["claimVideoReleaseFailed"] += 1
        elif "CAMERA_CLAIM_RELEASE_DEFERRED " in line:
            counts["claimVideoReleaseDeferred"] += 1
        elif "CAMERA_PICKER_RETAIN " in line:
            counts["pickerRetained"] += 1
            if fields.get("ageMs", "").isdigit():
                transfer_ms.setdefault("pickerRetainedAge", []).append(int(fields["ageMs"]))
        elif "CAMERA_PICKER_TRANSFER " in line:
            result = fields.get("result","UNKNOWN")
            counts["pickerTransfer_"+result] += 1
            if result in ("JOINED", "CACHE") and fields.get("bytes", "").isdigit():
                counts["pickerTransferBytes_"+result] += int(fields["bytes"])
            if fields.get("elapsedMs", "").isdigit():
                transfer_ms.setdefault("pickerTransfer_"+result, []).append(int(fields["elapsedMs"]))
        elif "CAMERA_DISTANT_PREFETCH_DEFER " in line:
            # This is a scheduling decision. It cannot establish bytes saved.
            counts["distantDefer_"+fields.get("stage", "UNKNOWN")] += 1
        elif "CAMERA_DISTANT_LOAD_HOLD " in line:
            if fields.get("enabled") == "true":
                counts["loadHold_"+fields.get("reason", "UNKNOWN")] += 1
        elif "CAMERA_BOUNDARY " in line:
            stage = fields.get("stage", "UNKNOWN")
            counts["boundary_"+stage+"_"+fields.get("reason", "UNKNOWN")] += 1
            wait = fields.get("minimumWaitMs", "")
            if re.fullmatch(r"[0-9]+(?:[.][0-9]+)?", wait):
                transfer_ms.setdefault("firstUnreadWait_"+stage, []).append(float(wait))
        elif line.startswith("SCENE_QUEUE_WINDOW "):
            # Consecutive windows are correlated by surface. Native producer
            # identity is unknown, and raw logcat events were already counted.
            counts["queueWindows"] += 1
            for key in ("polls", "multiAcquired", "submitted", "callbackGaps", "displayGaps",
                        "latchContention", "epochs"):
                if fields.get(key,"").isdigit():
                    counts["queueWindow_"+key] += int(fields[key])
            if (fields.get("polls","").isdigit() and int(fields["polls"]) > 0 and
                    fields.get("callbackGaps") == fields.get("displayGaps") == "0"):
                counts["pollWindowsWithoutGaps"] += 1
        elif "SCENE_ASYNC_FENCE_WAIT " in line:
            for key in ("waits", "totalNs", "duplicateSignalsSkipped", "latchLockBusy",
                        "sampleFencePending", "ingressPriority", "textureIneligible"):
                if fields.get(key,"").isdigit():
                    counts["asyncFence_"+key] += int(fields[key])
            if fields.get("maxNs","").isdigit():
                transfer_ms.setdefault("asyncFenceWindowPeak", []).append(int(fields["maxNs"])/1e6)
        elif "MAIN_THREAD_STALL " in line:
            counts["uiSampledStalls"] += 1
            if fields.get("pendingMs","").isdecimal():
                transfer_ms.setdefault("mainHeartbeatDelayMs",[]).append(int(fields["pendingMs"]))
        elif "PICKER_WARM " in line:
            counts["picker_"+fields.get("result","unknown")] += 1
            if fields.get("result")=="FOREGROUND_LOOKUP":
                for key in ("joined","consumption","initConsumption","fragmentConsumption"):
                    if fields.get(key,"").isdigit():
                        counts["picker_"+key]+=int(fields[key])
        elif "PICKER_ADMISSION " in line and fields.get("result") == "REJECTED":
            counts["pickerRejected_" + fields.get("reason", "UNKNOWN")] += 1
        elif "CAMERA_UNDO_YIELD " in line:
            counts["retirementYielded"] += 1
        elif "PICKER_PARENT_CONSUMED " in line:
            counts["pickerParent_" + fields.get("role", "UNKNOWN")] += 1
        elif "CAMERA_CACHE_TIER " in line:
            counts["cacheTierBytes_"+fields.get("bytes","unknown")]+=1
        elif "Choreographer: Skipped " in line:
            skipped = re.search(r"Skipped (\d+) frames", line)
            if skipped:
                counts["choreographerSkipped"] += int(skipped[1])
        elif " GC freed " in line:
            counts["gcReports"] += 1
            parts = re.search(r"paused ([\d.,a-z ]+?) total ",line)
            if parts:
                for duration, unit in re.findall(r"(\d+(?:\.\d+)?)(ms|us|s)", parts[1]):
                    transfer_ms.setdefault("gcPause", []).append(float(duration)*{"us":.001,"ms":1,"s":1000}[unit])
        elif "Long monitor contention with owner PitwallLogFlush " in line:
            counts["logFlushContention"] += 1
        elif "CAMERA_CLEANUP " in line:
            lane = "cleanupOffThread" if fields.get("background") == "true" else "cleanupInline"
            counts[lane] += 1
            for key in ("workUs", "queuedUs"):
                if key in fields:
                    transfer_ms.setdefault(lane+"_"+key, []).append(int(fields[key])/1000)
        elif "CAMERA_RETAIN_INPUTS " in line:
            counts["undoKeys"] += int(fields.get("keys", 0))
            counts["undoProtected"] += int(fields.get("retained", 0))
        elif "CAMERA_RETAIN_SKIPPED " in line:
            counts["undoProtectionError"] += 1
        elif "ARCHIVE_SPLICE_RETIRE_FAILED " in line:
            counts["cleanupError"] += 1
        elif "SCENE_TERMINAL_RELEASE " in line:
            counts["terminalRelease"] += 1
            if "elapsedUs" in fields:
                transfer_ms.setdefault("terminalRelease", []).append(int(fields["elapsedUs"])/1000)
        elif "CAMERA_RETENTION_COST " in line:
            # These process/UID windows include all app work, not marginal
            # per-source costs. Keep unknown network samples out of sums.
            key = "retained_" + fields.get("hidden", "unknown") + "_"
            counts[key+"windows"] += 1
            for field in ("elapsedMs", "cpuMs", "heapDeltaBytes", "nativeDeltaBytes", "uidRxBytes"):
                if field in fields and (field != "uidRxBytes" or int(fields[field]) >= 0):
                    counts[key+field] += int(fields[field])
                else:
                    counts[key+"missing_"+field] += 1
        elif "CAMERA_AUDIO_UNDERRUN " in line:
            counts["programmeUnderruns"] += 1
            if "callbackMs" in fields and "eventMs" in fields:
                latency = int(fields["callbackMs"]) - int(fields["eventMs"])
                if latency >= 0:
                    transfer_ms.setdefault("underrunCallbackDelay", []).append(latency)
        elif "CAMERA_SEEK_SOURCE " in line:
            direction = "rewind" if fields.get("rewind") == "true" else "otherSeek"
            counts[direction+"Sources"] += 1
            for key in ("cacheHits", "cacheBytes", "joined", "networkReads"):
                if key in fields:
                    counts[direction+"_"+key] += int(fields[key])
        elif "CAMERA_SEEK_DELIVERY " in line:
            direction = "rewind" if fields.get("rewind") == "true" else "otherSeek"
            counts[direction+"LocalReads"] += 1
            if fields.get("reusedComposition") == "true":
                counts[direction+"PriorCompositionRead"] += 1
        elif "CAMERA_SEEK_REBUILD " in line:
            counts["seekRebuilt"] += 1
        elif "SCENE_TERMINAL_DETACH" in line:
            counts["terminalDetachFailed" if "DETACH_FAILED" in line else "terminalDetach"]+=1
        elif "CAMERA_PROJECTION_DECLINED " in line:
            counts["projectionDeclined_"+fields.get("reason","unknown")] += 1
        elif "CAMERA_HOST_RETAINED " in line:
            counts["hostRetained"] += 1
        elif "CAMERA_SEEK_REUSE " in line:
            counts["seekReused"] += 1
        elif "BufferQueueProducer:" in line:
            for marker in ("dequeueBuffer: waitForFreeSlot", "detachBuffer: slot", "cancelBuffer: slot"):
                if marker in line:
                    occurrences = int(fields["repeats"]) if line.startswith("BUFFER_QUEUE_TIMEOUT ") else 1
                    counts[marker.split(":")[0]] += occurrences
                    if marker.startswith("dequeueBuffer") and (fields.get("kind") == "NONBLOCKING_REFUSAL"
                            or re.search(r"mDequeueTimeout:\s*0\b", line)):
                        counts["nonblockingDequeues"] += occurrences
        elif "ARCHIVE_VOD_FETCH_DETAIL " in line:
            budget = int(fields.get("sourceReuseBudget", "0"))
            counts[f"groupsAt{budget//1048576}MiB"] += 1
            counts["sourceHits"] += int(fields.get("sourceCacheHits", "0"))
            hits=int(fields.get("sourceCacheHits", "0"))
            counts[f"hitsAt{budget//1048576}MiB"] += hits
            if "initialWorkers" in fields and "workers" in fields:
                start,end=int(fields["initialWorkers"]),int(fields["workers"])
                if start!=end:
                    counts[f"workers_{start}_to_{end}"] += 1
            counts["joinedReads"] += int(fields.get("sourceJoinedReads", "0"))
            # Only divide stats from a single epoch and the same snapshot.
            # A maximum from one owner may not match other owners' maxima.
            if "storedBytes" in fields and "usefulBytes" in fields:
                stored, useful = int(fields["storedBytes"]), int(fields["usefulBytes"])
                if stored > 0 and 0 <= useful <= stored:
                    counts["cacheUseSnapshots"] += 1
                    counts["max_snapshotUsefulPermille"] = max(counts["max_snapshotUsefulPermille"],
                                                                useful * 1000 // stored)
            # Cumulative within an owner. Never sum recurring snapshots.
            for name in ("storedBytes","usefulBytes","reusedBytes","rewindProtected","rewindHits","residentBytes","promotedBytes","peakBytes","promotions","deferredGroups",
                         "undoHits","reclaimedPlayedBytes","distantReclaimedBytes","fullDeferrals",
                         "distantBypassBytes","clockDeferrals","deferredForecastBytes"):
                if name in fields:
                    counts["max_"+name] = max(counts["max_"+name], int(fields[name]))
        elif "CAMERA_CACHE_LOOKUP " in line:
            counts["lookup_" + fields.get("reason", "unknown")] += 1
        elif "CAMERA_CACHE_DISPOSITION " in line:
            counts["disposition_" + fields.get("reason", "unknown")] += 1
        elif "CAMERA_CACHE_RESIDENT " in line:
            counts["cacheResidentWrites"] += 1
        elif "CAMERA_CUT_MISSED " in line:
            counts["missedCut_" + fields.get("reason", "unknown")] += 1
        elif "CAMERA_REFILL " in line and "inputPacedRenders" in fields:
            for key in ("inputPacedRenders", "guardedBurstRenders"):
                if re.fullmatch("[0-9]{1,19}", fields.get(key, "")):
                    counts["max_" + key] = max(counts["max_" + key], int(fields[key]))
        elif "CAMERA_STORE_DECLINED " in line:
            counts["storeDeclined_" + fields.get("reason", "unknown")] += 1
        elif "CAMERA_SOURCE_STORE " in line:
            role = "background" if fields.get("optional") == "true" else "foreground"
            counts[role+"Attempts"] += 1
            counts[role+"Stored"] += fields.get("stored") == "true"
        elif "CAMERA_METADATA_PLAN " in line:
            counts["metadataWorkers_" + fields.get("workers", "unknown")] += 1
            if "capacity" in fields:
                counts["metadataCapacity_" + fields["capacity"]] += 1
        elif "CAMERA_METADATA_RESIZE " in line:
            if "from" in fields and "to" in fields:
                counts["metadataResize_" + fields["from"] + "_to_" + fields["to"]] += 1
        elif "GrandVisorSingleDecoder: AVC_WINDOW " in line or "GrandVisorSingleDecoder: AVC_SWAP " in line:
            # Selection runs a segment ahead. Never attribute a requested size
            # to the decoder until the corresponding output row reaches EGL.
            swap = "GrandVisorSingleDecoder: AVC_SWAP " in line
            key = "heights" if swap else "selected"
            match = re.search(rf" {key}=([0-9]{{1,4}}(?:,[0-9]{{1,4}}){{1,7}})(?:\s|$)", line)
            prefix = "avcSwap" if swap else "avcWindow"
            if match and all(0 < int(v) <= 1080 for v in match[1].split(",")):
                counts[prefix + "Heights_" + match[1]] += 1
            else:
                counts[prefix + "Invalid"] += 1
        elif "GrandVisorSingleDecoder: AVC_OWNER " in line:
            state = fields.get("state", "UNKNOWN")
            counts["avcOwner_" + state] += 1
            if state == "RETIRED":
                for field in ("submitted", "late"):
                    value = fields.get(field, "")
                    if value.isdecimal() and len(value) <= 19:
                        counts["avcRows_" + field] += int(value)
            elif state in ("ROLLBACK", "RESTORE_FAILED", "DECLINED"):
                counts["avcFailure_" + fields.get("reason", "UNKNOWN")] += 1
        elif "PitwallPlayback: event=avcTrackInventory " in line:
            # Count observations, not sessions. Never use dimensions or keyframe
            # alignment alone as evidence of single-decoder presentation.
            counts["avcInventory_" + fields.get("result", "UNKNOWN")] += 1
            counts["avcHls_" + fields.get("avcHls", "NOT_RECORDED")] += 1
            sync = fields.get("sync", "NOT_RECORDED")
            if sync == "TIMESTAMPS_ONLY":
                try:
                    frames = int(fields["framesPerLane"])
                    duration = int(fields["durationUs"])
                    size = int(fields["groupYuvBytes"])
                    if not (frames > 1 and size > 0 and duration > 0 and duration % frames == 0):
                        raise ValueError
                except (KeyError, ValueError):
                    sync = "INVALID"
                else:
                    counts[f"avcPeriodUs_{duration // frames}"] += 1
                    counts["avcPeakGroupYuvBytes"] = max(counts["avcPeakGroupYuvBytes"], size)
                    transfer_ms.setdefault("avcKeyframeInterval", []).append(duration / 1000)
            counts["avcSync_" + sync] += 1
        elif "CAMERA_LOCAL_INDEX " in line:
            counts["localIndexRebuilt" if int(fields["pieces"]) > 1 else "localIndexFallback"] += 1
        elif "CAMERA_GOP_INDEX " in line:
            counts["indexPieces_" + fields.get("pieces", "unknown")] += 1
        elif "A2_MEDIA_REQUEST " in line:
            role = "SPECULATIVE" if fields.get("role") == "SPECULATIVE" else fields.get("priority",fields.get("role","unknown"))
            failure = fields.get("failure", "NONE")
            if failure != "NONE":
                counts[role+"_"+failure] += 1
            if fields.get("event") == "ADMISSION_REJECTED" and "elapsedMs" in fields:
                transfer_ms.setdefault(role+"_failedAdmissionMs",[]).append(int(fields["elapsedMs"]))
            for name in ("admissionMs","firstBodyMs"):
                value = int(fields.get(name,"-1"))
                if value >= 0:
                    transfer_ms.setdefault(role+"_"+name,[]).append(value)
        elif "PitwallFrames: role=player " in line:
            for key in ("frames","slow","frozen700ms","missedReports"):
                counts["ui_"+key] += int(fields.get(key,"0"))
            counts["ui_maxMs"] = max(counts["ui_maxMs"],int(fields.get("maxFrameMs","0")))
        elif "LegacyMessageQueue: Handler (android.media.MediaCodec$EventHandler)" in line:
            counts["deadMediaCodecHandler"] += 1
        elif "CAMERA_WINDOW " in line:
            counts["selectedLane_"+fields.get("origin","unknown")] += 1
        elif "CAMERA_FEEDBACK " in line:
            for key in ("applyToDrawUs","drawToCommitUs"):
                if key in fields and int(fields[key])>=0:
                    transfer_ms.setdefault("feedback_"+key[:-2],[]).append(int(fields[key])/1000)
        elif "VIEWER_FIRST_COMMIT " in line:
            for key in ("composeUs","commitUs","applyToDrawUs","drawToCommitUs"):
                if key in fields and int(fields[key])>=0:
                    transfer_ms.setdefault("viewer_"+key[:-2],[]).append(int(fields[key])/1000)
        elif "SINGLE_DECODER_SCENE " in line:
            for key in ("surfaceTimestampRegressions","displayGaps45ms","callbackGaps45ms"):
                counts[key] += int(fields.get(key,"0"))
            for key in ("crossEpochBacksteps", "timestampEpochTransitions"):
                if key in fields:
                    counts[key] += int(fields[key])
            if "maxTimestampBackstepNs" in fields:
                counts["maxTimestampBackstepNs"] = max(counts["maxTimestampBackstepNs"],
                                                       int(fields["maxTimestampBackstepNs"]))
        elif "SCENE_CODEC_INPUT_DETACH " in line or "SCENE_CODEC_INPUT_ATTACH " in line:
            attach = "SCENE_CODEC_INPUT_ATTACH " in line
            counts["surfaceAttach" if attach else "surfaceDetach"] += 1
            if "staleTotal" in fields:
                counts["maxStaleIngress"] = max(counts["maxStaleIngress"], int(fields["staleTotal"]))
            for key in ("attachUs","detachUs"):
                if key in fields:
                    transfer_ms.setdefault("surface_"+key[:-2],[]).append(int(fields[key])/1000)
        elif "SCENE_CODEC_RELEASE " in line:
            counts["lateReleaseCallbacks"] += int(fields.get("callbacksAfterReleaseTime", "0"))
            for key in ("mediaBacksteps", "plannedBacksteps", "lateOverFrame"):
                if key in fields:
                    counts[key] += int(fields[key])
            for key in ("releaseCorrectionsTotal", "releaseDiscontinuitiesTotal"):
                if key in fields:
                    counts["max_" + key] = max(counts["max_" + key], int(fields[key]))
            if "maxLateNs" in fields:
                counts["maxLateNs"] = max(counts["maxLateNs"], int(fields["maxLateNs"]))
        elif "phase=REBUFFER " in line:
            counts["rebuffer"] += 1
            counts["rebufferMs"] += int(fields.get("durationMs", "0"))
        elif "CAMERA_SOURCE_CUT_REJECT " in line:
            counts["cutRejected_" + fields.get("reason", "unknown")] += 1
        elif "CAMERA_TRANSFER " in line:
            lane = ("camera" if fields.get("candidate") == "true" else
                    "lookahead" if fields.get("optional") == "true" else "programme")
            if fields.get("result") != "COMPLETE":
                counts[lane + "Incomplete"] += 1
                continue
            overlap = int(fields.get("activeAtOpen", "1")) - int(fields.get("camerasAtOpen", "0"))
            if lane == "camera" and overlap > 0:
                lane = "cameraWithOtherReadsAtOpen"
            transfer_ms.setdefault(lane, []).append(int(fields["elapsedUs"]) / 1000)
    if counts["picker_PROMOTED"] and not counts["picker_fragmentConsumption"]:
        counts["pickerNoVideoUse" if counts["picker_FOREGROUND_LOOKUP"] else "pickerUseUnverified"] += 1
    return counts, transfer_ms


def next_cut_ms(position_ms, cadence_ms, lead_ms):
    """Ideal 1x grid anchored at zero. Match the player's strictly-future condition."""
    if position_ms < 0 or cadence_ms <= 0 or lead_ms < 0:
        raise ValueError("Invalid replay position, cadence or lead")
    return ((position_ms + lead_ms) // cadence_ms + 1) * cadence_ms - position_ms


def paired_indexed_waits(row):
    """Hold observed preparation and clock constant. Vary only queue lead.
    This is an opportunity estimate. The recording cannot prove unread samples.
    """
    timing = row.get("switchTiming") or {}
    if timing.get("dropped") or (timing.get("atIntent") or {}).get("playbackSpeed") != 1:
        return None
    arms = timing.get("arms") or []
    if not arms or not arms[-1].get("internal"):
        return None
    arm = arms[-1]
    starts = [g for g in timing.get("groups", []) if g.get("group") == arm.get("group")]
    if len(starts) != 1 or not isinstance(arm.get("positionMs"), (int, float)):
        return None
    pieces = starts[0].get("pieceStartsUs", [])
    queued = set(arm.get("queuedCutsUs", []))
    common = sorted(queued.intersection(pieces[1:]))
    if arm.get("cutUs") not in common:
        return None
    waits = [start/1000-arm["positionMs"] for start in common]
    def first(lead):
        return next((wait for wait in waits if wait > lead), None)
    return first(350), first(225)


def client_phases(row):
    """Reconstruct comparable pre-arm occupancy from historical captures."""
    timing = row.get("switchTiming") or {}
    queue = row.get("cameraQueue") or {}
    arms = timing.get("arms") or []
    if timing.get("dropped") != 0 or not arms or arms[-1].get("group") != queue.get("group"):
        return None
    marks = [queue.get(k) for k in ("armedFromTapNs", "claimFromTapNs", "openedFromTapNs", "submittedFromTapNs")]
    if any(type(v) is not int or v < 0 for v in marks) or marks != sorted(marks):
        return None
    arm, claim, opened, callback = [v / 1e6 for v in marks]
    joined, network = [], []
    for read in timing.get("reads", []):
        if read.get("source") == "CACHE":
            continue
        start, end = read.get("beginMs"), read.get("endMs")
        shared = read.get("source") == "JOINED"
        duration = read.get("waitMs")
        if shared and start is None and all(isinstance(v,(float,int)) and math.isfinite(v)
                                            and v >= 0 for v in (duration,end)):
            start = max(0,end-duration)
        if not all(isinstance(v,(float,int)) and math.isfinite(v) for v in (start,end)) or not 0 <= start <= end:
            return None
        if start < arm:
            (joined if shared else network).append((start,min(arm,end)))
    def union(intervals):
        occupied = through = 0
        for start,end in sorted(intervals):
            occupied += max(0,end-max(through,start))
            through = max(through,end)
        return occupied
    occupied=union(joined+network)
    result = dict(readUnionMs=occupied, networkUnionMs=union(network), joinedUnionMs=union(joined),
                  otherPreArmMs=max(0, arm-occupied), armToClaimMs=claim-arm,
                  claimToOpenMs=opened-claim, openToCallbackMs=callback-opened)
    wait = arms[-1].get("expectedWaitMs")
    if type(wait) in (float, int) and math.isfinite(wait) and wait >= 0:
        # A codec can queue the picture before its planned display time.
        # Keep the sign. This residual includes clock estimation and playback stalls.
        result.update(scheduledAtArmMs=wait, callbackMinusScheduleMs=callback-arm-wait)
        # The handler and tap have different time origins. Subtract the
        # handler-relative arm before comparing motion to the queue clock.
        parts = edit_breakdown(row)
        if (parts["beforeArmMs"] is not None and row.get("allRequestedFramesVerified") is True
                and row.get("eglMotionEvidence") == "MATCHED_ATLAS_MOTION"
                and not row.get("failureReason") and row.get("reason") != "ACTION_FAILED"):
            elapsed = parts["motionMs"] - parts["beforeArmMs"]
            result.update(motionMinusScheduleMs=elapsed-wait, motionMinusCallbackMs=elapsed-(callback-arm))
    return result


def earlier_pieces(row, lead_ms=350):
    """Earlier indexed replacement starts absent from the queue snapshot.
    Neither a matching incumbent IDR nor unread samples can be inferred.
    """
    timing=row.get("switchTiming") or {}
    if timing.get("dropped"):
        return []
    gaps=[]
    for arm in timing.get("arms",[]):
        position,cut=arm.get("positionMs"),arm.get("cutUs")
        if position is None or cut is None or "queuedCutsUs" not in arm:
            continue
        starts=[start for group in timing.get("groups",[]) if group.get("group")==arm.get("group")
                for start in group.get("pieceStartsUs",[])[1:]
                if (position+lead_ms)*1000 < start < cut and start not in arm["queuedCutsUs"]]
        if starts:
            gaps.append((cut-min(starts))/1000)
    return gaps


def standby_opportunity(rows, limit_ms=8000):
    """Optimistic ceiling for one previously authorized, same-height camera.
    No ID guessing. This cannot infer decoder capacity or freshness.
    """
    previous, removed = {}, {}
    eligible = tested = 0
    for row in rows:
        at = row.get("handlerNs")
        before = set(row.get("priorChannelIds") or ())
        after = set(row.get("requestedChannelIds") or ())
        heights = row.get("renditionHeights") or {}
        if not at or not before or not after or row.get("verdict") == "UNVERIFIED":
            previous, removed = {}, {}
            continue
        for channel in before - after:
            removed[channel] = (at, previous.get(f"channel-{channel}"))
        added = after - before
        if added and row.get("preparedAtActivation") == "NOT_INSTALLED":
            tested += 1
            if len(added) == 1:
                camera = next(iter(added))
                start, height = removed.get(camera, (at, None))
                if height and height == heights.get(f"channel-{camera}") and 0 < at-start <= limit_ms*1000000:
                    eligible += 1
        for channel in after:
            removed.pop(channel, None)
        previous = heights
    return eligible, tested


def stats(values, *, signed=False, unit="ms"):
    data = sorted(v for v in values if isinstance(v,(float,int)) and not isinstance(v,bool)
                  and math.isfinite(v) and (signed or v>=0))
    if not data:
        return "unknown"
    extent = f"min={data[0]:.1f} max={data[-1]:.1f}" if signed else f"worst={data[-1]:.1f}"
    return (f"n={len(data)} median={statistics.median(data):.1f} "
            f"p95={data[math.ceil(.95 * len(data)) - 1]:.1f} {extent} {unit}"
            + (" exploratory (<20)" if len(data)<20 else " independence unverified"))


def edit_breakdown(row):
    """Split elapsed time at arm. Header wait overlaps other work and is never added to it."""
    timing = row.get("switchTiming") or {}
    intent = next((b for b in timing.get("boundaries", []) if b.get("stage") == "INTENT"), {})
    motion = row.get("handlerToMovingLayoutSubmissionMs")
    arm = row.get("handlerToArmMs")
    def valid(value):
        return isinstance(value, (float, int)) and not isinstance(value, bool) and math.isfinite(value) and value >= 0
    split = valid(arm) and valid(motion) and arm <= motion
    reads = [r.get("requestToResponseHeadersMs") for r in timing.get("reads", [])]
    starts = intent.get("minimumWaitMs")
    return {
        "trace": row.get("traceId"),
        "motionMs": motion if valid(motion) else None,
        "beforeArmMs": arm if split else None,
        "afterArmMs": round(motion-arm, 3) if split else None,
        "firstUnreadCandidateMs": starts if valid(starts) else None,
        "longestObservedHeaderWaitMs": max((v for v in reads if valid(v)), default=None),
        "abandonedGroups": [b.get("group") for b in timing.get("abandonedParents", [])],
        "droppedRecords": timing.get("dropped"),
    }


def boundary_progress(row):
    """Compare queue snapshots in media time, never infer incoming decodability."""
    timing = row.get("switchTiming") or {}
    arms = timing.get("arms") or []
    intents = [b for b in timing.get("boundaries", []) if b.get("stage") == "INTENT"]
    if timing.get("dropped") != 0 or len(intents) != 1 or len(arms) != 1:
        return None
    intent, arm = intents[0], arms[0]
    queue = row.get("cameraQueue") or {}
    group = arm.get("group")
    if type(group) is not int or group < 0 or group != queue.get("group"):
        return None
    position, first, read = (intent.get(k) for k in ("positionUs", "firstUnreadUs", "rendererReadUs"))
    cut, later = arm.get("cutUs"), arm.get("rendererReadUs")
    wait = intent.get("minimumWaitMs")
    if (any(type(v) is not int or v < 0 for v in (position, first, read, cut, later))
            or first <= max(position,read) or later < read or cut <= later
            or type(wait) not in (int,float) or not math.isfinite(wait) or wait <= 0):
        return None
    # Crossing the old candidate need not imply that the incoming lane
    # could have used it. Keep the sign for a shorter pinned handoff.
    return dict(firstWaitMs=wait, shiftMediaMs=(cut-first)/1000,
                crossedAtArm=later >= first)


def renderer_rearm(row):
    """A selected handoff crossed the renderer fence before the actual arm."""
    timing = row.get("switchTiming") or {}
    if boundary_progress(row) is None:
        return None
    points = timing.get("boundaries") or []
    handoffs = [p for p in points if p.get("stage") == "HANDOFF"]
    retries = [p for p in points if p.get("stage") == "REARM"]
    misses = timing.get("missedCuts") or []
    if len(handoffs) != 1 or len(retries) != 1 or len(misses) != 1:
        return None
    handoff, retry, miss, arm = handoffs[0], retries[0], misses[0], timing["arms"][0]
    before, after = handoff.get("selectedUs"), retry.get("selectedUs")
    reads = [p.get("rendererReadUs") for p in (handoff, miss, retry, arm)]
    times = [p.get("atMs") for p in (handoff, miss, retry, arm)]
    if (any(type(v) is not int or v < 0 for v in [before, after, *reads])
            or any(type(v) not in (int, float) or not math.isfinite(v) or v < 0 for v in times)
            or times != sorted(times) or reads != sorted(reads) or before <= reads[0] or after <= before
            or miss.get("cutUs") != before or miss.get("reason") != "RENDERER_ADVANCED"
            or retry.get("reason") != "RENDERER_FENCE" or arm.get("cutUs") != after):
        return None
    return dict(handoffToMissMs=round(times[1]-times[0], 3),
                headroomAtHandoffMs=(before-reads[0])/1000,
                headroomAtMissMs=(before-reads[1])/1000, movedInMediaMs=(after-before)/1000)


def picker_record(row, receipt, *, per_camera):
    if isinstance(receipt, dict):
        height, start = receipt.get("height"), receipt.get("startUs")
        size = receipt.get("bytes")
        resident = receipt.get("previouslyResident")
        sized = type(size) is int and 0 < size < 2**63
        valid_storage = (sized or "bytes" not in receipt) if "previouslyResident" not in receipt else (
            resident is True and size is None or resident is False and sized
        )
        if (type(height) is int and 2 <= height <= 1080 and height % 2 == 0
                and type(start) is int and 0 <= start < 2**63 and valid_storage):
            result = dict(status="STORED", height=height, startUs=start, bytes=size)
            if "previouslyResident" in receipt:
                result["previouslyResident"] = resident
            if per_camera or "channelId" in receipt or "observedAgoMs" in receipt:
                channel, age = receipt.get("channelId"), receipt.get("observedAgoMs")
                if (type(channel) is not int or not 0 <= channel < 2**31
                        or type(age) is not int or not 0 <= age < 2**63
                        or type(resident) is not bool or "bytes" not in receipt
                        or size is not None and size >= 2**31):
                    return None
                ids = row.get("requestedChannelIds")
                labels = row.get("requestedSources")
                if ids is not None and (not isinstance(ids, list)
                        or any(item is not None and type(item) is not int for item in ids)
                        or ids.count(channel) != 1):
                    return None
                if labels is not None and (not isinstance(labels, list) or labels.count(f"channel-{channel}") != 1):
                    return None
                result.update(channelId=channel, observedAgoMs=age)
            return result
    return None


def avc_picker_candidate(row):
    """Historical storage only. The singular compatibility field repeats the final camera."""
    timing = row.get("switchTiming")
    if not isinstance(timing, dict):
        return None
    single, multiple = "avcPickerStoredBeforeApply", "avcPickerCandidatesBeforeApply"
    if multiple not in timing:
        if single not in timing:
            return None
        return picker_record(row, timing[single], per_camera=False) or dict(status="INVALID")
    raw = timing[multiple]
    if not isinstance(raw, list) or not 1 <= len(raw) <= 8:
        return dict(status="INVALID")
    records = [picker_record(row, item, per_camera=True) for item in raw]
    if (None in records or len({item["channelId"] for item in records}) != len(records)
            or single in timing and picker_record(row, timing[single], per_camera=True) != records[-1]):
        return dict(status="INVALID")
    return dict(status="STORED", candidates=records)


def avc_parent_timeline(row):
    """Validate parent transitions independently of HEVC groups and displayed motion."""
    timing = row.get("switchTiming")
    if not isinstance(timing, dict) or "avcParents" not in timing or timing["avcParents"] == []:
        return None
    events = timing["avcParents"]
    invalid = dict(status="INVALID")
    if not isinstance(events, list) or len(events) > 24:
        return invalid
    if type(timing.get("dropped")) is not int or timing["dropped"] < 0:
        return invalid
    if timing["dropped"]:
        return dict(status="INCOMPLETE")
    reasons = {"NO_OVERLAP_BUDGET", "WORKER_BUSY", "PROGRAMME_CHANGED", "METADATA_PENDING",
               "STALE_SELECTION", "INCUMBENT_CHANGED", "NOT_SCHEDULED", "LATE",
               "PREPARATION_FAILED", "VALIDATION_FAILED", "CLAIM_REFUSED", "ABANDONED"}
    parents = []
    previous_ns = -1
    for event in events:
        if not isinstance(event, dict):
            return invalid
        start, end, ns = (event.get(k) for k in ("parentStartUs", "parentEndUs", "fromIntentNs"))
        # Historical receipts had only parent-start cuts. The media position
        # can advance at arm, but it cannot change after the owner fence.
        cut = event.get("cutUs", start)
        if (any(type(v) is not int or not 0 <= v < 2**63 for v in (start, end, cut, ns))
                or not start <= cut < end or ns < previous_ns):
            return invalid
        previous_ns = ns
        stage = event.get("stage")
        if stage != "REJECTED" and "reason" in event:
            return invalid
        if stage == "SAMPLED":
            if cut != start:
                return invalid
            if parents:
                prior = parents[-1]
                # One adoption retry can use an unread parent whose metadata
                # was still pending during lookahead. No read began on that miss.
                retry = (prior.get("reason") == "METADATA_PENDING"
                         and (start, end) == (prior["parentStartUs"], prior["parentEndUs"])
                         and (len(parents) < 2 or parents[-2]["parentStartUs"] != start))
                if prior["stage"] != "REJECTED" or start < prior["parentEndUs"] and not retry:
                    return invalid
            parents.append(dict(parentStartUs=start, parentEndUs=end, stage=stage, sampledNs=ns,
                                fromIntentNs=ns, cutUs=cut, cutOffsetUs=0, cutKind="PARENT_START"))
            continue
        if not parents:
            return invalid
        parent = parents[-1]
        if start != parent["parentStartUs"] or end != parent["parentEndUs"]:
            return invalid
        prior = parent["stage"]
        if stage == "ARMED" and prior == "SAMPLED":
            parent.update(armedNs=ns, sampleToArmNs=ns-parent["sampledNs"],
                          cutUs=cut, cutOffsetUs=cut-start, cutKind="INTERNAL" if cut > start else "PARENT_START")
        elif cut != parent["cutUs"]:
            return invalid
        elif stage == "CLAIMED" and prior == "ARMED":
            parent.update(claimedNs=ns, armToClaimNs=ns-parent["armedNs"])
        elif stage == "REJECTED" and prior in ("SAMPLED", "ARMED"):
            reason = event.get("reason")
            if (not isinstance(reason, str) or reason not in reasons
                    or reason == "CLAIM_REFUSED" and prior != "ARMED"
                    or prior == "ARMED" and reason not in ("CLAIM_REFUSED", "VALIDATION_FAILED")):
                return invalid
            parent.update(rejectedNs=ns, reason=reason)
        else:
            return invalid
        parent.update(stage=stage, fromIntentNs=ns)
    # Count only explicit, completed AVC reads on this parent. A read alone
    # cannot establish adoption, and startup reads may have no edit parent.
    for read in timing.get("reads") or []:
        if (not isinstance(read, dict) or read.get("role") != "VIDEO" or read.get("completed") is not True
                or read.get("avcExpansion") is not True
                or type(read.get("avcParentStartUs")) is not int or "group" in read):
            continue
        for parent in reversed(parents):
            if parent["parentStartUs"] == read["avcParentStartUs"] and parent.get("reason") != "METADATA_PENDING":
                if read.get("source") == "CACHE":
                    parent["cacheReads"] = parent.get("cacheReads", 0) + 1
                elif "source" not in read:
                    parent["networkReads"] = parent.get("networkReads", 0) + 1
                break
    complete = parents[-1]["stage"] in ("REJECTED", "CLAIMED")
    return dict(status="OBSERVED" if complete else "INCOMPLETE", parents=parents)


def avc_picker_gop(row):
    """Compressed incoming groups alone establish neither decoder readiness nor reuse."""
    timing = row.get("switchTiming")
    if not isinstance(timing, dict) or "avcPickerGopBeforeApply" not in timing:
        return None
    receipt = timing["avcPickerGopBeforeApply"]
    candidates = (avc_picker_candidate(row) or {}).get("candidates")
    # Benchmark rows declare targetFeeds and manual traces carry requestedSources.
    # The staging cap follows the complete layout, including retained cameras.
    target = row.get("targetFeeds")
    for key in ("requestedChannelIds", "requestedSources"):
        if key not in row:
            continue
        requested = row[key]
        if not isinstance(requested, list):
            return dict(status="INVALID")
        if target is None and "targetFeeds" not in row:
            target = len(requested)
        if len(requested) != target:
            return dict(status="INVALID")
    # Mirror AvcHlsSegments.attestPickerGroup and AvcArchiveSamples.inputBytes.
    # Each group includes an eight-byte header and a nonempty wire payload per input.
    if (not candidates or not isinstance(receipt, dict)
            or type(target) is not int or not 2 <= target <= 8 or len(candidates) > target
            or receipt.get("scope") != "INCOMING_COMPRESSED_GOPS"
            or type(receipt.get("cadenceUs")) is not int or receipt["cadenceUs"] not in (20000, 40000)
            or type(receipt.get("incomingCount")) is not int or receipt["incomingCount"] != len(candidates)
            or type(receipt.get("groups")) is not int or not 1 <= receipt["groups"] <= 256
            or type(receipt.get("maxFrames")) is not int or not 2 <= receipt["maxFrames"] <= 100
            or type(receipt.get("peakBytes")) is not int
            or not 8 + len(candidates) <= receipt["peakBytes"] <= max(4, target) * 2 * 1024 * 1024):
        return dict(status="INVALID")
    return dict(status="OBSERVED", scope=receipt["scope"], cadenceUs=receipt["cadenceUs"],
                incomingCount=len(candidates), groups=receipt["groups"],
                maxFrames=receipt["maxFrames"], peakBytes=receipt["peakBytes"])


BODY_TOTALS = ("incumbentCount", "incomingCount", "incumbentBytes", "incomingBytes")


def avc_picker_bodies(row):
    """Count observed compressed bodies, independently of reads, reuse and decoding."""
    timing = row.get("switchTiming")
    if not isinstance(timing, dict) or "avcPickerBodiesBeforeApply" not in timing:
        return None
    receipt = timing["avcPickerBodiesBeforeApply"]
    invalid = dict(status="INVALID")
    candidates = (avc_picker_candidate(row) or {}).get("candidates")
    if (not candidates or not isinstance(receipt, dict)
            or receipt.get("scope") != "TARGET_COMPRESSED_BODIES"):
        return invalid
    start, duration = receipt.get("parentStartUs"), receipt.get("durationUs")
    if (type(start) is not int or start < 0 or type(duration) is not int
            or duration <= 0 or start + duration >= 2**63):
        return invalid
    lanes = {}
    ids = set()
    for role in ("incumbent", "incoming"):
        records = receipt.get(role)
        if not isinstance(records, list) or not 1 <= len(records) <= 8 - len(ids):
            return invalid
        lanes[role] = {}
        for body in records:
            if not isinstance(body, dict):
                return invalid
            channel, size = body.get("channelId"), body.get("bytes")
            if (type(channel) is not int or not 0 <= channel < 2**31 or channel in ids
                    or type(size) is not int or not 0 < size < 2**31):
                return invalid
            ids.add(channel)
            lanes[role][channel] = size
    incoming = lanes["incoming"]
    if len(incoming) != len(candidates):
        return invalid
    for candidate in candidates:
        channel = candidate["channelId"]
        if (channel not in incoming or candidate["startUs"] != start
                or candidate["bytes"] is not None and candidate["bytes"] != incoming[channel]):
            return invalid
    if not any(key in row for key in ("targetFeeds", "requestedChannelIds", "requestedSources")):
        return invalid
    target = row.get("targetFeeds", len(ids))
    if type(target) is not int or target != len(ids):
        return invalid
    for key, kind, expected in (("requestedChannelIds", int, ids),
                                ("requestedSources", str, {f"channel-{i}" for i in ids})):
        if key in row:
            requested = row[key]
            if (not isinstance(requested, list) or len(requested) != target
                    or any(type(item) is not kind for item in requested) or set(requested) != expected):
                return invalid
    return dict(status="OBSERVED", scope=receipt["scope"], parentStartUs=start, durationUs=duration,
                incumbentCount=len(lanes["incumbent"]), incomingCount=len(incoming),
                incumbentBytes=sum(lanes["incumbent"].values()), incomingBytes=sum(incoming.values()))


READY_FLAGS = ("pickerAllReadyBeforeApply", "pickerPromoted", "pickerFragmentBeforeApply")


def submission_route(row):
    """Only identify an observed route. A direct codec callback is not motion."""
    if matched_submission(row):
        return "AVC" if row.get("avcMotion") is not None else "ATLAS"
    callback = row.get("handlerToDirectCodecCallbackMs")
    if (type(row.get("targetFeeds")) is int and row["targetFeeds"] == 1
            and type(callback) in (int, float) and math.isfinite(callback) and callback >= 0
            and row.get("avcMotion") is None and row.get("frameEvidenceScope") != "AVC_MATCHED_EGL_SWAPS"
            and row.get("eglMotionEvidence") != "MATCHED_ATLAS_MOTION"):
        return "DIRECT"
    return "UNKNOWN"


def intent_class(row):
    revised = row.get("releaseTiming") or {}
    if revised.get("policy") == "A4_01_READINESS_V1":
        return {
            "REMOVAL": "REMOVAL",
            "INSTALLED": "INSTALLED_AT_INTENT",
            "PREPARED": "ALL_READY",
            "CACHED": "ALL_INPUTS_RESIDENT",
            "COLD_OR_PARTIAL": "MISSING_INPUTS",
        }.get(revised.get("readiness"), "UNKNOWN")
    return legacy_intent_class(row)


def legacy_intent_class(row):
    """Only observations available at activation. A resident fragment does
    not prove that every lane has a usable keyframe, even for a single add."""
    if row.get("operation") == "REMOVE":
        return "REMOVAL"
    timing = row.get("switchTiming") or {}
    intent = timing.get("atIntent") or {}
    count, installed = intent.get("incomingCount"), intent.get("incomingAlreadyInstalled")
    known = type(count) is int and type(installed) is int and 0 <= installed <= count and count > 0
    if (known and installed == count and intent.get("requestedMissingFromAtlas") == 0
            or row.get("activationEvidence") in ("INSTALLED", "INSTALL_NOT_VERIFIED")
            or row.get("preparedAtActivation") == "ALREADY_INSTALLED"):
        return "INSTALLED_AT_INTENT"
    if row.get("operation") == "ADD" and all(timing.get(key) is True for key in READY_FLAGS):
        return "ALL_READY"
    if known and installed:
        return "PARTLY_INSTALLED"
    candidate = avc_picker_candidate(row)
    if candidate:
        return "AVC_CANDIDATE_STORED" if candidate["status"] == "STORED" else "UNKNOWN"
    if not known:
        return "UNKNOWN"
    if timing.get("pickerFragmentBeforeApply") is True:
        return "RESIDENT_VIDEO"
    if timing.get("pickerFragmentBeforeApply") is False:
        if timing.get("pickerPlaylistsBeforeApply") or timing.get("pickerInitsBeforeApply"):
            return "METADATA_ONLY"
        return "NO_PICKER_VIDEO"
    return "UNKNOWN"


def activation_budget(row):
    """Describe where 500 ms went without adding overlapping waits.

    A queued candidate is a scheduling observation, not proof of a usable
    random-access point. Keep the analysis separate from the cold limits.
    """
    if intent_class(row) in ("REMOVAL", "INSTALLED_AT_INTENT"):
        return "PROJECTION"
    if row.get("failureReason") or row.get("reason") == "ACTION_FAILED":
        return "FAILED"
    if (row.get("allRequestedFramesVerified") is not True or not matched_submission(row) or
            row.get("verdict") not in ("WITHIN_INTERNAL_LIMIT", "SLOW")):
        return "UNKNOWN"
    parts = edit_breakdown(row)
    if parts["motionMs"] is None:
        return "UNKNOWN"
    if parts["motionMs"] <= 500:
        return "WITHIN_500"
    if parts["beforeArmMs"] is None:
        return "MISSING_ARM"
    if parts["beforeArmMs"] > 500:
        return "OVER_BEFORE_ARM"
    return "OVER_AFTER_ARM"


def addition_readiness(rows):
    """Readiness at Apply is independent of subsequent failure or missing motion."""
    groups = {}
    for row in rows:
        if row.get("operation") != "ADD":
            continue
        state = intent_class(row)
        timing = row.get("switchTiming") or {}
        for route in ("ALL", submission_route(row)):
            group = groups.setdefault(route, dict(attempts=0, ready=0, unknown=0))
            group["attempts"] += 1
            if state == "ALL_READY":
                group["ready"] += 1
            elif ((row.get("releaseTiming") or {}).get("policy") == "A4_01_READINESS_V1"
                  and state == "UNKNOWN"):
                group["unknown"] += 1
            elif state != "INSTALLED_AT_INTENT" and not row.get("releaseTiming") and (
                    avc_picker_candidate(row) or not all(type(timing.get(k)) is bool for k in READY_FLAGS)):
                group["unknown"] += 1
    return groups


def intent_cohorts(rows):
    groups = {}
    for row in rows:
        previous = row.get("priorChannelIds")
        direction = f"{len(previous) if isinstance(previous,list) else '?'}->{row.get('targetFeeds','?')}"
        classification = intent_class(row)
        route = submission_route(row)
        key = (row.get("inputKind") or "UNKNOWN", row.get("operation") or "UNKNOWN", direction, route, classification)
        group = groups.setdefault(key, dict(attempts=0, failures=0, unverified=0, within=0, over=0, times=[]))
        group["attempts"] += 1
        elapsed = row.get("handlerToMovingLayoutSubmissionMs")
        if row.get("failureReason") or row.get("reason") == "ACTION_FAILED":
            group["failures"] += 1
            continue
        if (route not in ("ATLAS", "AVC") or row.get("allRequestedFramesVerified") is not True
                or type(elapsed) not in (int,float)
                or not math.isfinite(elapsed) or elapsed < 0
                or row.get("verdict") not in ("WITHIN_INTERNAL_LIMIT","SLOW")):
            group["unverified"] += 1
            continue
        group["times"].append(elapsed)
        # Screen the 500 ms opportunity even if the picker fragment later
        # goes unused. Never promote a cold edit based on a later cache hit.
        target = 100 if classification in ("REMOVAL", "INSTALLED_AT_INTENT") else 500
        group["within" if elapsed <= target else "over"] += 1
    return groups


def verified_internal_hits(report):
    """One credit per unique submission in a run. Missing steps stay in the denominator."""
    planned = report["plannedSwitches"]
    rows = report["switches"]
    if type(planned) is not int or planned < len(rows):
        raise ValueError("Invalid planned switch count")
    ids = Counter(row.get("traceId") for row in rows if type(row.get("traceId")) is int)
    hits = 0
    for row in rows:
        trace = row.get("traceId")
        if (type(trace) is not int or trace <= 0 or ids[trace] != 1
                or row.get("verdict") != "WITHIN_INTERNAL_LIMIT"
                or row.get("allRequestedFramesVerified") is not True
                or not matched_submission(row)
                or row.get("failureReason") or row.get("reason") == "ACTION_FAILED"):
            continue
        elapsed = edit_breakdown(row)["motionMs"]
        limit = row.get("internalLimitMs")
        if elapsed is None or type(limit) not in (int, float) or not math.isfinite(limit) or limit <= 0:
            continue
        state = legacy_intent_class(row)
        if state in ("REMOVAL", "INSTALLED_AT_INTENT"):
            hits += elapsed <= min(100, limit)
        elif state == "ALL_READY":
            hits += elapsed <= min(500, limit)
        elif row.get("operation") in ("ADD", "READD", "REPLACE"):
            prior = row.get("priorChannelIds")
            if isinstance(prior, list) and prior and row.get("targetFeeds") == len(prior) + 1:
                limit = min(1500, limit)
            hits += elapsed < limit
    return hits


def receipt_budget_v1(row):
    """Independently reconstruct the A4_01_READINESS_V1 gate at Apply."""
    timing = row.get("switchTiming") or {}
    intent = timing.get("atIntent") or {}
    evidence = timing.get("verifiedReadinessAtActivation") or {}
    incoming, installed, missing = (intent.get(k) for k in
        ("incomingCount", "incomingAlreadyInstalled", "requestedMissingFromAtlas"))
    known = (all(type(n) is int for n in (incoming, installed, missing))
             and 0 <= installed <= incoming and missing >= incoming - installed)
    if row.get("operation") == "REMOVE":
        return "REMOVAL", 100
    if known and incoming > 0 and installed == incoming and missing == 0 and row.get("installedProjectionVerified") is True:
        return "INSTALLED", 100
    target = row.get("targetFeeds")
    large = type(target) is int and target > 4 and (not known or missing >= 2)
    limit = 4500 if large else 3500
    state = evidence.get("state")
    wait = evidence.get("cutWaitMs")
    if state == "VERIFIED_CUT" and type(wait) in (float, int) and 0 <= wait <= 500:
        return "PREPARED", 500
    if state == "ALL_INPUTS_RESIDENT":
        return "CACHED", 2500 if known and missing == 1 else limit
    if state == "MISSING_INPUTS":
        return "COLD_OR_PARTIAL", limit
    return "UNVERIFIED", limit


def prepared_picker_observation(report):
    """Independently score the supplemental probe without crediting a ladder row."""
    probe = report.get("preparedPickerProbe")
    if not isinstance(probe, dict):
        return None
    row = probe.get("measurement") or {}
    readiness, limit = receipt_budget_v1(row)
    cut = (row.get("switchTiming") or {}).get("verifiedReadinessAtActivation") or {}
    if not row:
        status = probe.get("status")
        if status not in ("INSUFFICIENT_RUNWAY_OR_BASELINE", "NO_CLEAR_ARCHIVE_BASELINE", "INCOMPLETE"):
            status = "UNVERIFIED"
        return dict(outcome=status, physicalAcceptance="UNVERIFIED")
    if row.get("failureReason") or row.get("reason") == "ACTION_FAILED":
        return dict(outcome="SELECTION_FAILED", physicalAcceptance="UNVERIFIED")
    result = dict(readiness=readiness, cutWaitMs=cut.get("cutWaitMs"), physicalAcceptance="UNVERIFIED")
    if readiness != "PREPARED":
        return dict(result, outcome="NO_PROVED_CUT_AT_APPLY")
    trace = row.get("traceId")
    elapsed = row.get("handlerToMovingLayoutSubmissionMs")
    if (type(trace) is not int or trace <= 0 or any(x.get("traceId") == trace for x in report.get("switches", []))
            or row.get("allRequestedFramesVerified") is not True
            or type(row.get("observedVideoDecoders")) is not int or row["observedVideoDecoders"] != 1
            or row.get("verdict") not in ("WITHIN_INTERNAL_LIMIT", "SLOW") or not matched_submission(row)
            or type(elapsed) not in (int, float) or not math.isfinite(elapsed) or elapsed < 0):
        return dict(result, outcome="UNVERIFIED")
    return dict(result, outcome="WITHIN_SUBMISSION_LIMIT" if elapsed <= limit else "OVER_LIMIT", submissionMs=elapsed)


def revised_submission_counts(report):
    """Check the versioned release screen without changing legacy scores."""
    summary = report.get("releaseTiming")
    if summary is None:
        return None
    policy = "A4_01_READINESS_V1"
    scope = "EGL_SUBMISSION_NOT_PRESENTATION"
    rows = report["switches"]
    planned = report["plannedSwitches"]
    if (summary.get("policy") != policy or summary.get("scope") != scope
            or summary.get("physicalAcceptance") != "UNVERIFIED"
            or type(planned) is not int or planned < len(rows)
            or summary.get("notRun") != planned - len(rows)
            or summary.get("planned") != planned or summary.get("attempted") != len(rows)):
        raise ValueError("Invalid revised A4-01 timing summary")
    counts = Counter()
    ids = Counter(row.get("traceId") for row in rows if type(row.get("traceId")) is int)
    for row in rows:
        timing = row.get("releaseTiming") or {}
        state, outcome = timing.get("readiness"), timing.get("outcome")
        if (timing.get("policy") != policy or timing.get("scope") != scope
                or state not in {"REMOVAL", "INSTALLED", "PREPARED", "CACHED", "COLD_OR_PARTIAL", "UNVERIFIED"}
                or outcome not in {"WITHIN_SUBMISSION_LIMIT", "OVER_LIMIT", "FAILED",
                                   "UNVERIFIED", "READINESS_UNVERIFIED"}):
            raise ValueError("Invalid revised A4-01 timing row")
        if outcome in {"WITHIN_SUBMISSION_LIMIT", "OVER_LIMIT", "READINESS_UNVERIFIED"}:
            elapsed, limit = timing.get("submissionMs"), timing.get("limitMs")
            if ((state, limit) != receipt_budget_v1(row) or row.get("failureReason") is not None
                    or row.get("reason") == "ACTION_FAILED" or row.get("verdict") not in ("SLOW", "WITHIN_INTERNAL_LIMIT")):
                raise ValueError("Revised timing conflicts with the original activation receipt")
            if (type(elapsed) not in (float, int) or not math.isfinite(elapsed) or elapsed < 0
                    or elapsed != row.get("handlerToMovingLayoutSubmissionMs")
                    or type(limit) is not int or limit <= 0 or row.get("allRequestedFramesVerified") is not True
                    or type(row.get("observedVideoDecoders")) is not int or row["observedVideoDecoders"] != 1):
                raise ValueError("Revised timing row lacks a matching submission")
            expected = ("OVER_LIMIT" if elapsed > limit else "READINESS_UNVERIFIED"
                        if state == "UNVERIFIED" else "WITHIN_SUBMISSION_LIMIT")
            if expected != outcome:
                raise ValueError("Revised A4-01 outcome differs from its evidence")
        counts[outcome] += 1
    if dict(counts) != summary.get("outcomes"):
        raise ValueError("Revised A4-01 outcomes differ from their total")
    # A repeated trace cannot earn independent timing credit.
    verified = sum(row.get("releaseTiming", {}).get("outcome") == "WITHIN_SUBMISSION_LIMIT"
                   and type(row.get("traceId")) is int and row["traceId"] > 0 and ids[row["traceId"]] == 1
                   and matched_submission(row)
                   for row in rows)
    return dict(outcomes=dict(counts), verified=verified, planned=planned)


def revised_cohorts(report):
    """Keep missed, repeated and readiness-unknown attempts in each denominator."""
    if revised_submission_counts(report) is None:
        return {}
    groups = {}
    rows = report["switches"]
    ids = Counter(r.get("traceId") for r in rows if type(r.get("traceId")) is int)
    for row in rows:
        timing = row["releaseTiming"]
        prior = row.get("priorChannelIds")
        direction = f"{len(prior) if isinstance(prior, list) else '?'}->{row.get('targetFeeds', '?')}"
        key = (row.get("operation", "UNKNOWN"), direction, submission_route(row), timing["readiness"],
               timing.get("limitMs"))
        group = groups.setdefault(key, dict(attempts=0, within=0, times=[], outcomes=Counter()))
        group["attempts"] += 1
        outcome = timing["outcome"]
        trace = row.get("traceId")
        if outcome in ("WITHIN_SUBMISSION_LIMIT", "OVER_LIMIT", "READINESS_UNVERIFIED"):
            if type(trace) is not int or trace <= 0 or ids[trace] != 1 or not matched_submission(row):
                outcome = "UNVERIFIED"
            else:
                group["times"].append(timing["submissionMs"])
        group["outcomes"][outcome] += 1
        group["within"] += outcome == "WITHIN_SUBMISSION_LIMIT"
    return groups


def revised_settlements(rows):
    """A removed tile may disappear long before the old source retires."""
    counts = Counter()
    for row in rows:
        if row.get("retirementCheck") != "SETTLE":
            if row.get("retirementOutcome") == "SUPERSEDED_STILL_INSTALLED":
                counts["superseded"] += 1
            continue
        bound = row.get("handlerToSingleObservationUpperBoundMs")
        if (row.get("singleSourceObserved") is not True or row.get("targetFeeds") != 1
                or type(bound) not in (float, int) or not math.isfinite(bound) or bound < 0):
            counts["unverified"] += 1
        else:
            counts["within" if bound <= 2500 else "over"] += 1
    return counts


def measured_edit_budget(row):
    """Split a verified edit at the matching group and arm. No modeled delay.
    Reads describe occupied wall time, not exclusive causes of the delay.
    """
    timing = row.get("switchTiming") or {}
    if (row.get("operation") not in {"ADD", "READD", "REPLACE"} or
            row.get("allRequestedFramesVerified") is not True or
            row.get("installedProjectionVerified") or row.get("failureReason") or
            timing.get("dropped") != 0 or len(timing.get("arms") or []) != 1):
        return None

    def valid(n):
        return type(n) in (float, int) and math.isfinite(n) and n >= 0

    arm = timing["arms"][0]
    group = arm.get("group")
    if type(group) is not int or group < 0:
        return None
    done = [g for g in timing.get("groups", []) if g.get("group") == group]
    if len(done) != 1:
        return None
    ready, armed = done[0].get("readyMs"), arm.get("atMs")
    revised = (row.get("releaseTiming") or {}).get("policy") == "A4_01_READINESS_V1"
    readiness, limit = receipt_budget_v1(row) if revised else ("LEGACY", row.get("internalLimitMs"))
    tap_arm = row.get("handlerToArmMs")
    motion = row.get("handlerToMovingLayoutSubmissionMs")
    if not all(map(valid, (ready, armed, limit, tap_arm, motion))) or not limit:
        return None
    if not ready <= armed or not tap_arm <= motion:
        return None
    # switchTiming and the handler have different time origins. Only subtract
    # stamps on the same clock. Do not shift a read using the arm timestamp.
    intervals = {"prerequisite": [], "video": []}
    for read in timing.get("reads", []):
        if read.get("source") in {"CACHE", "JOINED"}:
            continue
        role = read.get("role")
        if role not in {"MASTER", "INIT", "VIDEO_PLAYLIST", "PROGRAMME", "VIDEO"}:
            return None
        begin, end = read.get("beginMs"), read.get("endMs")
        if not valid(begin) or not valid(end) or begin > end:
            return None
        if begin < ready:
            intervals["video" if role == "VIDEO" else "prerequisite"].append((begin, min(ready, end)))

    def union(windows):
        total = high = 0
        for lo, hi in sorted(windows):
            total += max(0, hi - max(lo, high))
            high = max(high, hi)
        return total

    meta, video = intervals["prerequisite"], intervals["video"]
    both = union(meta + video)
    inclusive = revised or legacy_intent_class(row) in ("ALL_READY", "INSTALLED_AT_INTENT")
    def missed(value):
        return value > limit if inclusive else value >= limit
    phase = "BEFORE_ARM" if missed(tap_arm) else "AFTER_ARM" if missed(motion) else "WITHIN"
    if readiness == "UNVERIFIED" and phase == "WITHIN":
        phase = "READINESS_UNVERIFIED"
    return dict(group=group, limitMs=limit, readiness=readiness, phase=phase,
                handlerToArmMs=round(tap_arm, 2), armToMotionMs=round(motion-tap_arm, 2),
                readyToArmMs=round(armed-ready, 2), prerequisiteReadMs=round(union(meta), 2),
                videoReadMs=round(union(video), 2),
                overlapMs=round(max(0, union(meta)+union(video)-both), 2),
                traceToReadyOutsideReadsMs=round(max(0, ready-both), 2))


def observed_preparation(rows):
    """Join only unambiguous receipts from the same selection and media group."""
    def valid(v):
        return type(v) in (int, float) and math.isfinite(v) and v >= 0
    for row in rows:
        timing = row.get("switchTiming") or {}
        forecasts = timing.get("forecasts") or []
        for f in forecasts:
            group = f.get("group")
            if type(group) is not int or group < 0 or not valid(f.get("atMs")):
                continue
            observed = [g for g in timing.get("groups") or [] if g.get("group") == group
                        and valid(g.get("readyMs")) and g["readyMs"] >= f["atMs"]]
            result = dict(action=row.get("action"), group=group, status="NO_MATCHING_COMPLETION")
            if timing.get("dropped") or len(observed) > 1 or sum(
                    x.get("group") == group for x in forecasts) != 1:
                result["status"] = "AMBIGUOUS"
            elif observed and valid(f.get("forecastMs")) and valid(observed[0].get("fetchWallMs")):
                actual = observed[0]["readyMs"] - f["atMs"]
                result.update(status="MEASURED", decisionToReadyMs=round(actual, 2),
                              fetchWallMs=observed[0]["fetchWallMs"], forecastMs=f["forecastMs"],
                              elapsedMinusForecastMs=round(actual-f["forecastMs"], 2))
            yield result


def ownership_coverage(report):
    """Keep platform receipts and skipped policies distinct from consumed Rust results."""
    manifest = report.get("authorityManifest")
    evidence = report.get("operationOwnership")
    if manifest is None and evidence is None:
        return None
    if not isinstance(manifest, dict) or not isinstance(evidence, dict):
        return {"invalid": ["missing manifest or evidence"]}
    operations = evidence.get("operations")
    groups = manifest.get("operations")
    if (not isinstance(operations, dict) or not isinstance(groups, list) or not groups or
            any(not isinstance(group, dict) or not isinstance(group.get("ids"), list) or
                not group["ids"] or any(not isinstance(i, str) or not i for i in group["ids"]) for group in groups)):
        return {"invalid": ["invalid manifest or evidence"]}
    ids = [i for group in groups for i in group["ids"]]
    invalid = [k for k, n in Counter(ids).items() if n > 1]
    sampled, consumed, skipped, total = set(), set(), {}, 0
    unused, references = {}, {}
    platforms = set()
    for name, routes in operations.items():
        if not isinstance(routes, dict) or not routes:
            invalid.append(name)
            continue
        for route, row in routes.items():
            keys = ("records", "invoked", "accepted", "consumed", "reference")
            if (not isinstance(row, dict) or any(type(row.get(k)) is not int or row[k] < 0 for k in keys)
                    or not row["records"] >= row["invoked"] >= row["accepted"] >= row["consumed"]
                    or row["accepted"] + row["reference"] > row["records"]
                    or name == "platform.media" and any(row[k] for k in keys[1:])):
                invalid.append(f"{name}/{route}")
                continue
            total += row["records"]
            if row["records"]:
                sampled.add(name)
            if row["consumed"]:
                consumed.add(name)
            if name == "platform.media" and row["records"]:
                platforms.add(name)
            if row["reference"]:
                references[f"{name}/{route}"] = row["reference"]
            if row["accepted"] > row["consumed"]:
                unused[f"{name}/{route}"] = row["accepted"] - row["consumed"]
            if row["records"] > row["invoked"] and name != "platform.media":
                skipped[f"{name}/{route}"] = row["records"] - row["invoked"]
    if type(evidence.get("recorded")) is not int or total != evidence.get("recorded"):
        invalid.append("record count")
    for key in ("discarded", "findings", "unfinishedNativeSelections", "unmatchedOriginProbes",
                "unmatchedArchiveClaims", "unmatchedPermissions", "metadataPayloadMismatches"):
        if key in evidence and (type(evidence[key]) is not int or evidence[key] < 0):
            invalid.append(key)
    return dict(scope="SAMPLED_ONLY", declared=len(set(ids)), sampled=len(sampled.intersection(ids)),
                missing=sorted(set(ids) - sampled), undeclared=sorted(set(operations) - set(ids)),
                nativeConsumed=sorted(consumed.intersection(ids)), platformObserved=sorted(platforms),
                observedWithoutNativeConsumption=sorted(sampled.intersection(ids) - consumed - platforms),
                acceptedWithoutConsumption=unused, referenceRecords=references,
                skipped=skipped, invalid=sorted(invalid),
                discarded=evidence.get("discarded"), findings=evidence.get("findings"))


MATCHED_FIELDS = ("contentId", "layout", "mapMode", "tower", "tv", "thermalAdaptation",
                  "testSchemaVersion", "bootCount", "videoProtection", "route", "qualityOverrides",
                  "matchedConfiguration", "clearSurfaceRequested", "appVersion", "appVersionCode")


def unique_switching_reports(reports):
    unique = {}
    for report in reports:
        if report.get("kind") != "A4_01_SWITCHING":
            continue
        key = report["sourceSha"], report["run"]
        if unique.setdefault(key,report) != report:
            raise ValueError("Conflicting summaries for the same run")
    return unique.values()


def analyze(reports, cadence_ms=None, lead_ms=350):
    unique = list(unique_switching_reports(reports))
    if not unique:
        raise ValueError("No A4-01 summary")
    # Never pool different versions, playback rates or devices into one estimate.
    if len({(d["sourceSha"], d["device"], d["playbackSpeed"]) for d in unique}) > 1:
        raise ValueError("Analyze each build, device and speed separately")
    for field in MATCHED_FIELDS:
        if len({json.dumps(d.get(field), sort_keys=True) for d in unique}) > 1:
            raise ValueError("Separate reports with different " + field)
    hashes = {d.get("apkSha256") or "unknown" for d in unique}
    if len(hashes)>1:
        raise ValueError("Different APK hashes for one commit. Compare the exports separately.")
    first=unique[0]
    print("Source",first["sourceSha"],"version",first.get("appVersion","unknown"),
          "APK SHA-256",next(iter(hashes),"unknown"))
    rows = [row for d in unique for row in d["switches"]]
    planned = sum(d["plannedSwitches"] for d in unique)
    for report in unique:
        coverage = ownership_coverage(report)
        if coverage is not None:
            print("Operation coverage", report["run"], json.dumps(coverage, sort_keys=True))
        for row in report["switches"]:
            if row.get("switchTiming"):
                print("Edit breakdown", report["run"], edit_breakdown(row))
                timeline = avc_parent_timeline(row)
                if timeline:
                    print("AVC parent transitions", report["run"], "trace", row.get("traceId"),
                          timeline, "programme-relative us, elapsed ns from intent, presentation unverified")
                candidate = avc_picker_candidate(row)
                if candidate:
                    print("AVC picker candidate before Apply", report["run"], "trace", row.get("traceId"),
                          candidate, "historical storage only, reuse and readiness unverified")
                gop = avc_picker_gop(row)
                if gop:
                    print("AVC compressed GOPs before Apply", report["run"], "trace", row.get("traceId"),
                          gop, "incoming only, reuse and readiness unverified")
                bodies = avc_picker_bodies(row)
                if bodies:
                    print("AVC compressed bodies before Apply", report["run"], "trace", row.get("traceId"),
                          bodies, "storage only, network, cache hits, decoding and presentation unverified")
        if report.get("dependentStepsSkipped"):
            print("Run", report["run"], "skipped dependent steps", report["dependentStepsSkipped"])
        # Keep each rejection attached to its actual predecessor in the same
        # run. This is an admission interval, never a moving-camera timing.
        history = report.get("actions", [])
        for i, action in enumerate(history):
            if action.get("result") != "SELECTION_NOT_ADMITTED":
                continue
            prior = history[i - 1] if i else {}
            before, after = prior.get("intentAtElapsedMs"), action.get("intentAtElapsedMs")
            gap = after - before if isinstance(before, int) and isinstance(after, int) and after >= before else None
            print("Admission rejected", report["run"], action.get("action"), "after", prior.get("action"),
                  "intent gap (ms)", gap, "rejection (ms)", action.get("actionTotalMs"))
    for row in rows:
        if row.get("failureReason"):
            print("Failed action", row.get("action"), row["failureReason"], "programme reserve before/after (ms)",
                  row.get("bufferBeforeMs"), row.get("bufferAfterMs"), "thermal", row.get("thermalBefore"))

    met = sum(row.get("verdict") == "WITHIN_INTERNAL_LIMIT" for row in rows)
    print(f"Legacy comparison only — {len(unique)} runs, {len(rows)}/{planned} recorded, {met}/{planned} within app limits")
    verified = sum(verified_internal_hits(report) for report in unique)
    if planned:
        print(f"Legacy matched submissions within historical limits {verified}/{planned} ({verified/planned:.1%})")
    for report in unique:
        revised = revised_submission_counts(report)
        if revised is not None:
            print("Revised A4-01 submission screen", report["run"],
                  f"{revised['verified']}/{revised['planned']} unique submissions within limits",
                  revised["outcomes"], "physical presentation unverified")
            print("Revised single-source observations within 2500 ms", report["run"],
                  dict(revised_settlements(report["switches"])))
            for key, group in revised_cohorts(report).items():
                bound = "upper bound only" if key[3] == "UNVERIFIED" else "limit"
                print("Revised cohort", report["run"], *key[:4], bound, key[4], "ms",
                      f"within={group['within']}/{group['attempts']}", dict(group["outcomes"]), stats(group["times"]))
    if any(row.get("avcMotion") is not None for row in rows):
        print("Matched submission types", dict(Counter(
            ("AVC_RETAINED_PROJECTION" if row["avcMotion"].get("retainedProjection") else "AVC_MOVING_TEXTURE")
            if row.get("avcMotion") is not None else "ATLAS"
            for row in rows if matched_submission(row))))
    print("Exploratory pooled timings. No physical presentation or release verdict.")
    for route, group in sorted(addition_readiness(rows).items()):
        print("Fully prepared additions at Apply", route, f"{group['ready']}/{group['attempts']}",
              "attempted, readiness unknown", group["unknown"])
    for key, group in sorted(intent_cohorts([r for r in rows if not r.get("releaseTiming")]).items()):
        target = 100 if key[-1] in ("REMOVAL", "INSTALLED_AT_INTENT") else 500
        print("Legacy activation diagnostic", *key, f"within {target}ms={group['within']}/{group['attempts']}",
              f"over={group['over']} failures={group['failures']} unknown={group['unverified']}",
              stats(group["times"]))
    for action in ("ADD", "READD", "REPLACE"):
        edits = [r for r in rows if r.get("operation") == action]
        if edits:
            print("500 ms diagnostic", action, dict(Counter(activation_budget(r) for r in edits)))
    # Historical scoring granted 2s to 3→4 and 500ms to an installed
    # reveal. Preserve recorded verdicts and print stricter failures separately.
    exceptions = []
    for report in unique:
        for row in report["switches"]:
            elapsed = row.get("handlerToMovingLayoutSubmissionMs")
            if row.get("verdict") != "WITHIN_INTERNAL_LIMIT" or not isinstance(elapsed,(float,int)):
                continue
            if row.get("activationEvidence") == "INSTALLED":
                missed = elapsed > 100
            else:
                prior = row.get("priorChannelIds") or []
                missed = (row.get("operation") == "ADD" and prior and
                          row.get("targetFeeds") == len(prior)+1 and elapsed >= 1500)
            if missed:
                exceptions.append((report.get("run"),row.get("action"),round(elapsed,1)))
    if exceptions:
        print(f"Legacy single-add and installed limits {met-len(exceptions)}/{planned}, affected rows",exceptions)
    windows = [row["uiWindow"] for row in rows if isinstance(row.get("uiWindow"),dict)]
    if windows:
        print("Sampled edit window frames",sum(w.get("frames",0) for w in windows),
              "over deadline",sum(w.get("overDeadline",0) for w in windows),
              "lost reports",sum(w.get("lostReports",0) for w in windows))
        for key in ("worstNs","layoutNs","drawNs","syncNs","commandNs","swapNs"):
            print("Slowest sampled frame per edit",key[:-2],stats([w[key]/1e6 for w in windows
                if isinstance(w.get(key),int) and w[key]>=0]))

    # Keep edits known only after Apply separate from activation evidence.
    # A partial cache receipt never proves an aligned, independently usable picture.
    for report in unique:
        declared = report["plannedSwitches"]
        recorded = report["switches"]
        for row in recorded:
            rearm = renderer_rearm(row)
            if rearm:
                print("Selected cut lost at renderer", report["run"], row.get("action"), rearm)
            measured = measured_edit_budget(row)
            if measured:
                print("Measured edit budget", report["run"], row.get("action"), measured)
        for measurement in observed_preparation(recorded):
            print("Same-group preparation", report["run"], measurement)
        counts = Counter(r.get("verdict") or "UNKNOWN" for r in recorded)
        good = counts["WITHIN_INTERNAL_LIMIT"]
        denominator = max(declared, len(recorded))
        print("Legacy run outcomes", report["run"], f"within={good}/{denominator}",
              f"missing={denominator-len(recorded)}", dict(counts))
        for key in ("FRAGMENT_STORE_BYTES", "FRAGMENT_COPY_OUT_BYTES", "FRAGMENT_TRANSFER_BYTES",
                    "FRAGMENT_FOREGROUND_READ_BYTES", "METADATA_COPY_OUT_BYTES"):
            values = [(r.get("cacheLookupDeltas") or {}).get(key) for r in recorded]
            valid = [v for v in values if type(v) is int and v>=0]
            if valid:
                print("Observed edit bytes", key, sum(valid), f"coverage={len(valid)}/{denominator}")
    cohorts = {}
    for row in rows:
        before = row.get("priorChannelIds")
        direction = f"{len(before) if isinstance(before, list) else '?'}->{row.get('targetFeeds', '?')}"
        key = (row.get("operation") or "UNKNOWN", direction, row.get("activationEvidence") or "UNKNOWN",
               row.get("inputKind") or "UNKNOWN", row.get("videoReadPath") or "UNKNOWN")
        cohorts.setdefault(key, []).append(row)
    for key, cohort in sorted(cohorts.items()):
        good = sum(r.get("verdict") == "WITHIN_INTERNAL_LIMIT" for r in cohort)
        failed = sum(bool(r.get("failureReason")) or r.get("reason")=="ACTION_FAILED" for r in cohort)
        sampled = [row["uiWindow"] for row in cohort if (row.get("uiWindow") or {}).get("frames")]
        ui_total = sum(w["frames"] for w in sampled)
        ui_late = sum(w.get("overDeadline", 0) for w in sampled)
        print("Legacy cohort", *key, f"within={good}/{len(cohort)} failed={failed}",
              stats(r.get("handlerToMovingLayoutSubmissionMs") for r in cohort),
              f"UI late={ui_late}/{ui_total}" if ui_total else "UI unknown")
    for path in sorted({r["prerequisiteReadPath"] for r in rows if r.get("prerequisiteReadPath")}):
        changes = [r for r in rows if r.get("prerequisiteReadPath") == path and r.get("operation")!="REMOVE"]
        if changes:
            print("Prerequisite path", path, "video", dict(Counter(r.get("videoReadPath") for r in changes)),
                  "handler to arm", stats(r.get("handlerToArmMs") for r in changes))
    metadata = [r["switchTiming"] for r in rows if "pickerPlaylistsBeforeApply" in (r.get("switchTiming") or {})]
    if metadata:
        print("Promoted picker receipts at Apply", len(metadata),
              "with playlist", sum(m.get("pickerPlaylistsBeforeApply", 0)>0 for m in metadata),
              "with init", sum(m.get("pickerInitsBeforeApply", 0)>0 for m in metadata),
              "with video", sum(bool(m.get("pickerFragmentBeforeApply")) for m in metadata))
    for report in unique:
        if report.get("readinessCohorts"):
            print("Readiness observed", report["run"], report["readinessCohorts"])
        probe = report.get("installedProbe") or {}
        if probe:
            print("Immediate installed probe",report["run"],"motion",probe.get("status","UNKNOWN"),
                  "same player",probe.get("samePlayer"),"between handlers ms",probe.get("betweenHandlersMs"),
                  "hide ms",(probe.get("hide") or {}).get("handlerToMovingLayoutSubmissionMs"),
                  "reveal ms",(probe.get("reveal") or {}).get("handlerToMovingLayoutSubmissionMs"),
                  "hide feedback ms",(probe.get("hide") or {}).get("handlerToFeedbackSubmissionMs"),
                  "reveal feedback ms",(probe.get("reveal") or {}).get("handlerToFeedbackSubmissionMs"))
            if "hideFeedbackObservation" in probe:
                print("Installed hide receipt", report["run"], probe["hideFeedbackObservation"],
                      "motion to reveal handler ms", probe.get("hideMotionToRevealHandlerMs"))
        for row in report["switches"]:
            if row.get("installedProjectionOutcome") or row.get("nextApplyToSingleVideoRetirementMs") is not None:
                print("Selection ownership", report["run"], row.get("action"), row.get("installedProjectionOutcome"),
                      "decline ms", row.get("handlerToInstalledDeclineMs"), "retirement", row.get("retirementOutcome"),
                      "next Apply to retirement ms", row.get("nextApplyToSingleVideoRetirementMs"))
            if row.get("afterSingleRetirement") is not None:
                print("1->8 after verified retirement",report["run"],row["afterSingleRetirement"],
                      "motion ms",row.get("handlerToMovingLayoutSubmissionMs"))
        for action in report.get("actions",[]):
            if action.get("postSeekAudio"):
                print("Post-seek audio", report["run"], action.get("action"), action["postSeekAudio"])
            if action.get("uninterruptedHide"):
                print("Uninterrupted hide", report["run"], action["uninterruptedHide"])
            span=action.get("playerBuffering") or {}
            if span and (span.get("events") or span.get("complete") is not True or
                    action.get("action") in ("A4_POST_RESTORE","A4_RESTORED_EIGHT_HOLD","A4_BURST_RETURN")):
                print("Continuity",report["run"],action.get("action"),span,
                      "underruns",action.get("audioUnderrunDelta"),"verdict",action.get("programmeVerdict"))
        if report.get("pacingComparison"):
            print("Supplemental pacing comparison", report["run"], report["pacingComparison"])
        prepared = prepared_picker_observation(report)
        if prepared is not None:
            print("Supplemental prepared picker", report["run"], prepared)
        for row in report.get("pacingEdits", []):
            print("Pacing probe", report["run"], row["action"], "deferred", row.get("pacedRenders"),
                  "video", row.get("videoReadPath"), "prerequisites", row.get("prerequisiteReadPath"),
                  "motion", row.get("handlerToMovingLayoutSubmissionMs"), "gap", row.get("longestObservedEglGapWithinInteractionMs"),
                  "underruns", row.get("audioUnderrunDelta"), "UI", row.get("uiWindow"))
        for row in report["switches"] + report.get("pacingEdits", []):
            if row.get("audioUnderrunDelta"):
                print("Underrun callback phases", report["run"], row["action"],
                      dict(Counter(e["callbackPhase"] for e in row.get("audioUnderrunCallbacks", []))),
                      "missing", row.get("missingUnderrunCallbacks"))
        audit = report.get("switchAudit") or {}
        print("Checks", report["run"], audit.get("status", "NOT_RECORDED"),
              "missed", audit.get("missed", "unknown"), "unknown", audit.get("unknown", "unknown"))
        arms = [arm for row in report["switches"] for arm in (row.get("switchTiming") or {}).get("arms", [])
                if isinstance(arm.get("expectedWaitMs"), (int, float))]
        print("Chosen boundaries beyond 500 ms at arm (all attempts)",
              sum(arm["expectedWaitMs"] > 500 for arm in arms), "of", len(arms))
    for operation in ("ADD", "REPLACE", "READD", "REMOVE"):
        print(operation, stats(r.get("handlerToMovingLayoutSubmissionMs") for r in rows
                               if r.get("operation") == operation))
    singles = [r for r in rows if r.get("targetFeeds") == 1]
    checked = [r for r in singles if r.get("singleObservedWithin650ms") is not None]
    print("Legacy single-source observations within 650 ms", sum(
        r["singleObservedWithin650ms"] is True for r in checked), "of",len(checked),
        "timed observations, unresolved",len(singles)-len(checked))
    for report in unique:
        if report.get("playbackSpeed")==1:
            gaps=[(r.get("traceId"),gap) for r in report["switches"] for gap in earlier_pieces(r)]
            print("Earlier replacement starts absent from queue snapshot (trace, ms, eligibility unknown)",gaps)
        print("Same-height re-add opportunities inside 8s (optimistic, uninstalled only)",
              standby_opportunity(report["switches"]))
        for phase in ("SEEK","RESTORE","RAPID","ACTION","PACING","INSTALLED"):
            actions = [a for a in report.get("actions",[]) if ((a.get("resources") or {}).get("phase")
                       or ("RESTORE" if a.get("action","").startswith(("RESTORE_","A4_RECOVER_"))
                           else "SEEK" if a.get("seekTargetMs") is not None else None)) == phase]
            if actions:
                rx = [(a.get("resources") or {}).get("uidRxDelta") for a in actions]
                print(report["run"],phase,stats(a.get("elapsedMs") for a in actions),
                      "UID received bytes",sum(rx) if None not in rx else "unknown")
        if "rapidCameraStatus" in report:
            print("Rapid camera edits", report["run"], report["rapidCameraStatus"],report.get("rapidCameraEdits",[]))
        for key in ("javaUsedBytes","nativeAllocatedBytes"):
            values = [r["memoryAfter"][key] for r in report["switches"] if key in (r.get("memoryAfter") or {})]
            if values:
                print(report["run"],key,"first/peak/last",values[0],max(values),values[-1])
    outcomes = Counter(r.get("retirementOutcome") for r in singles if r.get("retirementOutcome"))
    if outcomes:
        print("Retirement outcomes", dict(outcomes))
    for check in ("INTERMEDIATE","SETTLE"):
        group = [r for r in singles if r.get("retirementCheck")==check]
        if group:
            print(check,"single source observed",sum(r.get("singleSourceObserved") is True for r in group),"of",len(group))
    for evidence in sorted({r["activationEvidence"] for r in rows if r.get("activationEvidence")}):
        print("Activation evidence",evidence,stats(r.get("handlerToMovingLayoutSubmissionMs") for r in rows
              if r.get("activationEvidence")==evidence))
    for path in sorted({r["videoReadPath"] for r in rows if r.get("videoReadPath")}):
        print("Read path",path,stats(r.get("handlerToMovingLayoutSubmissionMs") for r in rows
              if r.get("videoReadPath")==path and r.get("operation")!="REMOVE"))
    changes = [r for r in rows if r.get("cameraQueue")]
    print("Submitted media lead at selection",stats(
        r["cameraQueue"]["submittedPtsUs"]/1000-r["selectionPositionMs"] for r in changes
        if isinstance(r.get("selectionPositionMs"),(float,int)) and isinstance(r["cameraQueue"].get("submittedPtsUs"),int)))
    print("Handler to arm", stats(r.get("handlerToArmMs") for r in changes))
    print("Arm to callback", stats(r.get("armToCodecCallbackMs") for r in changes))
    boundaries = [sample for row in changes if (sample := boundary_progress(row))]
    if boundaries:
        print("First unread queue candidate at intent (eligibility unproven)",
              stats(b["firstWaitMs"] for b in boundaries),
              "within 500 ms", sum(b["firstWaitMs"] <= 500 for b in boundaries), "of", len(boundaries),
              "unclassified", len(changes)-len(boundaries))
        shifted = [b for b in boundaries if b["shiftMediaMs"] > 0]
        print("Armed minus first unread in media time", stats((b["shiftMediaMs"] for b in boundaries), signed=True),
              "later", len(shifted), "already reached by renderer", sum(b["crossedAtArm"] for b in shifted))
    phases = [phase for row in changes if (phase := client_phases(row))]
    if phases:
        for name in dict.fromkeys(k for phase in phases for k in phase):
            print("Client phase", name, stats((p.get(name) for p in phases),
                  signed=name in ("callbackMinusScheduleMs", "motionMinusScheduleMs", "motionMinusCallbackMs")))
        offsets = [p["callbackMinusScheduleMs"] for p in phases if "callbackMinusScheduleMs" in p]
        if offsets:
            print("Codec callback later than estimated cut", sum(ms > 0 for ms in offsets), "of", len(offsets),
                  "(includes clock drift and stalls)")
    pairs = [pair for row in changes if (pair := paired_indexed_waits(row))]
    if pairs:
        print("Model only, 350 vs 225 ms on matched indexed starts",len(pairs),"pairs,",
              sum(a is not None and b is not None and a>b for a,b in pairs),"earlier,",
              sum(a is None and b is not None for a,b in pairs),"only within shorter lead")
    timing = [r["switchTiming"] for r in rows if r.get("switchTiming")]
    print("Rows with client read instrumentation", len(timing), "dropped events",
          sum(t.get("dropped", 0) for t in timing))
    reads = [item for t in timing for item in t["reads"]]
    forecasts = [v for t in timing for v in t.get("forecasts", [])]
    if forecasts:
        print("Attempted parent forecasts", len(forecasts), "prefer next parent",
              sum(v.get("preferNextParent") is True for v in forecasts),
              "ready lanes before load", stats((v.get("readyLanes") for v in forecasts), unit="lanes"))
        print("Cut misses", dict(Counter(v["reason"] for t in timing for v in t.get("missedCuts", []))))
    moved = [v for t in timing for v in t.get("abandonedParents", [])]
    if moved:
        print("Parent attempts abandoned", dict(Counter(v["reason"] for v in moved)),
              "completed network bytes", sum(v.get("completedNetworkBytes", 0) for v in moved))
    failed = [v for v in reads if v.get("completed") is False]
    print("Discarded response body bytes on failed reads",
          sum(v["discardedBodyBytes"] for v in failed if "discardedBodyBytes" in v),
          "unmeasured reads", sum("discardedBodyBytes" not in v for v in failed))
    print("Single video retirement ms", stats(r.get("handlerToSingleVideoRetirementMs") for r in rows))
    for role in sorted({item["role"] for item in reads}):
        lane = [v for v in reads if v["role"] == role]
        print(role, "reads", len(lane), "failed", sum(not v["completed"] for v in lane),
              "cache or joined", sum(v.get("source") in ("CACHE","JOINED") for v in lane))
        for field in ("requestToResponseHeadersMs","upstreamToFirstByteMs"):
            print(" ", field, stats(v.get(field) for v in lane if v["completed"]))
    if cadence_ms is None:
        return
    if first["playbackSpeed"] != 1:
        raise ValueError("The cadence model requires 1x replay")
    # Deliberately separate observed handoffs from this optimistic thought
    # experiment. No delivery, composition or render cost. No synthetic passes.
    print(f"Model only, instantly ready, zero-aligned {cadence_ms} ms cuts, {lead_ms} ms lead")
    for size in sorted({v["targetFeeds"] for v in changes}):
        waits = [(next_cut_ms(v["selectionPositionMs"],cadence_ms,lead_ms),v["internalLimitMs"])
                 for v in changes if v["targetFeeds"] == size and v.get("selectionPositionMs") is not None]
        print(size,"feeds",sum(wait < limit for wait,limit in waits),"of",len(waits),
              "could fit before display overhead,", stats(wait for wait,_ in waits))


def analyze_exports(paths, cadence_ms=None, lead_ms=350):
    reports = []
    identities = {}
    for path in paths:
        for d in summaries(path):
            reports.append(d)
            if d.get("apkSha256"):
                identities.setdefault(d["apkSha256"],set()).add(path)
    if any(len(paths)>1 for paths in identities.values()):
        print("Same APK across exports. These are repeat measurements of one binary.")
    groups = {}
    for report in unique_switching_reports(reports):
        key = (report["sourceSha"], report["device"], report["playbackSpeed"],
               report.get("apkSha256") or "unknown", *(json.dumps(report.get(field), sort_keys=True)
                    for field in MATCHED_FIELDS))
        groups.setdefault(key, []).append(report)
    scripted = bool(groups)
    if scripted or cadence_ms is not None:
        if not groups:
            raise ValueError("No A4-01 summary")
        for number, group in enumerate(groups.values(), 1):
            if len(groups) > 1:
                print("Matched group", number, "of", len(groups), "content", group[0].get("contentId"),
                      "runs", [r["run"] for r in group])
            analyze(group, cadence_ms, lead_ms)

    probes = [d for d in reports if d.get("kind") == "A4_01_PAIRED_PICKS"]
    for probe in probes:
        print("Paired picks only, excluded from qualification", probe.get("run"), probe.get("result"),
              "capturedChannelOrder", probe.get("capturedChannelOrder"))
        for row in probe.get("switches", []):
            print("Paired edit", row.get("traceId"), row.get("operation"), row.get("targetFeeds"),
                  "submissionMs", row.get("handlerToMovingLayoutSubmissionMs"),
                  "feedbackMs", row.get("handlerToFeedbackSubmissionMs"),
                  "positionDeltaMs", row.get("recordedPositionDeltaMs"),
                  "qualityMatched", row.get("recordedQualityMatched"), row.get("releaseTiming"))
    manual = False
    for path in paths:
        if path.suffix.lower() == ".zip":
            picked = {}
            prepared = []
            counts, times = runtime_evidence(path, picked, prepared)
            picker_comparison(picked.values())
            for row in prepared:
                print("Prepared picker log correlation", row)
            manual |= any(key.startswith("manual_") for key in (*counts, *times))
            if counts or times:
                print("Device export", path.name)
            if counts:
                print("Device log events (entire export)", dict(sorted(counts.items())))
            for lane, values in sorted(times.items()):
                print("Device timing", lane, stats(values))
    if not scripted and not probes:
        if not manual:
            raise ValueError("No A4-01 summary or manual edit traces")
        print("Manual observations only. No A4-01 summary or qualification verdict.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("reports",type=Path,nargs="+")
    parser.add_argument("--cadence-ms",type=int,help="Optional hypothetical uniform IDR spacing at 1x")
    parser.add_argument("--lead-ms",type=int,default=350)
    args = parser.parse_args()
    analyze_exports(args.reports, args.cadence_ms, args.lead_ms)
