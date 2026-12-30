#!/usr/bin/env python3
"""List remaining product routes alongside the A2 physical campaign. No pass or promotion inference."""
import argparse
from collections import Counter
import json
from pathlib import Path
import re
import subprocess
from tempfile import NamedTemporaryFile
from plan_a31_capture import Android, PACKAGE
from plan_v_phone_instrumentation import cases, verify
from plan_a2_qualification import digest, hex_id, require

COMMON = (
    "catalogue", "auth-refresh", "entitlement-denial", "live-timing", "replay", "live",
    "direct", "multiple-decoder", "protected-playback", "programme-audio", "captions", "radio",
    "background-return", "bluetooth", "cast", "relay", "network-change", "source-removal",
    "packet-loss", "low-storage", "restart", "long-race", "accessibility", "text-scaling",
    "presets", "backup-restore", "cold-start", "input-latency", "record-replay-clip",
    "hidden-player-retirement", "trim-pressure", "repeat-entry", "upper-feed-limit",
)
DEVICES = {
    "S22_ULTRA": ("touch", "rotation", "pip", "external-display", "cast-sender", "wifi-mobile"),
    "TCL_G09": ("remote-focus", "amlogic-codec-recreation", "cast-receiver", "tv-cadence"),
    "FOLDABLE": ("fold-unfold", "surface-resize"),
}


A4_ROUTES = (
    "search", "navigation", "saved-state", "camera-picker", "layout-editor", "map", "tower",
    "onboard-cards", "commentary", "quality", "playback-speed", "single-6", "process-recreation",
    "rotation-during-edit", "surface-loss", "sleep-wake", "invalid-stream", "seek-during-edit",
    "legacy-avc-2", "legacy-avc-4", "legacy-avc-8", "legacy-avc-mixed-1080-quality-change",
    "legacy-avc-programme-removal", "clear-multiview", "protected-multiview",
)


def theme_routes():
    # Derive fixed appearances from the actual shipped settings.
    path = Path(__file__).resolve().parents[1]/"app/src/main/java/app/grandvisor/Settings.kt"
    enum = path.read_text().split("enum class AppStyle(", 1)[1].split("{", 1)[1].split(";", 1)[0]
    styles = re.findall(r'([A-Z_]+)\("[^"]+"(?:, AppAppearance\.(LIGHT|DARK))?\)', enum)
    require(styles and len(styles) == enum.count('("'), "Unknown theme declaration")
    return [f"theme-{style}-{mode}" for style, fixed in styles
            for mode in ((fixed,) if fixed else ("LIGHT", "DARK"))]


def inventory(a4=False, *, exclude_avc=False):
    if a4:
        devices = dict(DEVICES, TABLET=("touch", "rotation", "pip", "external-display", "split-screen"))
        devices["TCL_G09"] += ("dpad-camera-entry", "dpad-panel-return", "dpad-navigation-rail")
        routes = tuple(route for route in A4_ROUTES if not (exclude_avc and route.startswith("legacy-avc-")))
        shared = COMMON + routes + tuple(f"single-{n}" for n in (1,2,3,4,5,7,8)) + tuple(theme_routes())
        return [f"{device}/{case}" for device, specific in devices.items() for case in shared+specific]
    return [f"{device}/{case}" for device, specific in DEVICES.items()
            for case in (specific if device == "FOLDABLE" else
                         COMMON + specific + tuple(f"single-{n}" for n in (1,2,3,4,5,7,8)))]


def review(records, root, source, apk, a4=False, *, exclude_avc=False):
    require(hex_id(source,40) and hex_id(apk,64), "expected exact source and APK")
    required = set(inventory(a4, exclude_avc=exclude_avc))
    held = set(inventory(a4)) - required
    pending = required.copy()
    history, tags, artifacts = {}, {}, set()
    for r in records:
        case = r["case"]
        require(case in required or case in held, "unknown case")
        device = case.split("/")[0]
        require(r.get("appSourceSha") == source and r.get("apkSha256") == apk, "stale source or APK")
        tag = r["physicalDeviceTag"]
        require(isinstance(tag,str) and tag.strip() and tags.setdefault(device,tag) == tag
                and list(tags.values()).count(tag) == 1, "device changed or substituted")
        if a4:
            for field in ("bootEpochTag", "route", "replayId", "protection", "configurationSha256", "testVersion"):
                require(isinstance(r.get(field), str) and r[field].strip(), "Missing " + field)
            require(hex_id(r["configurationSha256"], 64) and type(r.get("speed")) in (float, int)
                    and r["speed"] in (0.25, 0.5, 1, 1.25, 1.5, 1.75, 2), "Invalid configuration or speed")
        outcome = r["outcome"]
        require(outcome in ("OBSERVED", "FAILED", "UNAVAILABLE", "CANCELLED"), "invalid outcome")
        require(outcome == "OBSERVED" or str(r.get("reason") or "").strip(), "missing reason")
        file = (root/r["artifact"]).resolve()
        require(file.is_relative_to(root.resolve()) and file.is_file() and file.stat().st_size > 0
                and digest(file) == r["sha256"] and r["sha256"] not in artifacts, "missing, changed or reused capture")
        artifacts.add(r["sha256"])
        history.setdefault(case, []).append(outcome)
        if case in held:
            continue
        if outcome == "OBSERVED":
            pending.discard(case)
        else:
            pending.add(case)
    return dict(cases=len(required), latest=Counter(v[-1] for case, v in history.items() if case in required),
                history=history, remaining=sorted(pending), physicalAcceptance="PENDING",
                scope="RECEIPT_COVERAGE_ONLY", promotion="NONE", held=sorted(held))


RUNNER = PACKAGE + ".test/app.grandvisor.tiled.MinifiedNativeProofRunner"

# Discover newly declared cases as well, but never silently shrink a known gate.
A4_AVC_FIXTURES = {
    "app.grandvisor.tiled.AvcTemporalDecoderAndroidTest": {
        "directPlaneCropStrideAndOwnership",
        "batchPlaneCopyHonorsReadableWindowsAndRejectsPartialFrames",
        "twoCameras", "threeReorderedCameras", "fourCameras",
        "eightMixedCamerasChangeResolutionOnOneDecoder",
        "expandsFromTwoToEightMixedCamerasOnSameDecoderAtIdr",
        "removesFirstCameraAndKeepsTwoSurvivingCamerasOnSameDecoderAtIdr",
        "moves1080pBetweenCamerasInMixedWideHeaderGroupsOnOneDecoder",
        "actualExtractorPtsDriveSynchronizedMixedResolutionFrames",
        "cancelledPresentationJoinsCodecProducerBeforeExtractorTeardown",
        "audioPositionDrivesOneSwapForTwoIndependentPictures",
    },
    "app.grandvisor.tiled.AvcPhasedTransportAndroidTest": {"keepsStaggeredPicturesAndRetiresOnlyAfterTheNextOriginalIdr"},
}

A4_ACTIVE_FIXTURES = {
    "app.grandvisor.CampaignButtonsAndroidTest": {"fiveStartsAndTwoResumesExplainRefusalsWithoutPlayback"},
    "app.grandvisor.Media3TimelinePreflightAndroidTest": {
        "realAndroidSamePlayerTimelineLeaseTransfersWithoutRepreparing",
        "actualRollingDashWindowReanchorsTheReceiverWithoutStartingADecoder",
    },
    "app.grandvisor.PlanA2NativeSessionShadowAndroidTest": {
        "metadataIndexAcceptsFullMembershipAndReturnsEveryRetirementAcrossJni",
        "metadataLookupCandidateUsesFreshExactMembershipAndRetiresOnMismatch",
        "nativeArchiveLaneCandidateRunsActualFifoOwnerAndRetiresOnClose",
        "schedulerShadowRetiresExactGroupAcrossSeekGeneration",
        "nativeControlPreEffectsMatchKotlinAndRejectUnknownWire",
        "controlReceiptsProveCallbackOutcomeOnTheActualBoundReducer",
        "batchedNativeMapPoseMatchesActualKotlinDrawOwner",
        "shadowChannelChecksVersionAndOwnerGeneration",
    },
    "app.grandvisor.PlanA2SelectionShadowObserverAndroidTest": {
        "originRecoveryConsumesRustAdmissionOnFirstBodyRead",
        "stoppingAndReopeningSameReplayRejectsPriorReceiptsAndSeekTargets",
        "authoritativeCoordinatorObservesRealNativeEventsAndKeepsOldPresentation",
        "nativeCandidateAppliesSelectionAndLatestSeekBeforeKotlinEffects",
    },
    "app.grandvisor.OverlayRetainedRenderNodeAndroidTest": {
        "threeNativeRegionsAreIndependentlyInvalidatedAcrossFrameReplays",
        "retainedTowerNodeRecordsAndReplaysUntilVisualKeyOrSizeChanges",
    },
    "app.grandvisor.HudPanelParityAndroidTest": {
        "actualTrackEdgePitFullRawAndHwuiAlphaAndEndingParity",
        "splitTowerHwuiCommandsMatchUnsplitAtTheSameMediaTime",
        "actualTowerScrollMapTapHoldDpadAndPanelRecreation",
    },
    "app.grandvisor.tiled.ArchiveSegmentDeliveryAndroidTest": {
        "warmAndForegroundUseOneOwnedSegmentAndSeparateReaderCopy",
        "competingCacheEvictionsTerminateInsteadOfStarvingPlayback",
    },
    "app.grandvisor.tiled.HevcComposedPlaybackInstrumentationTest": {
        "playsComposedCmafThroughOneMedia3HardwareDecoderAndOneSurface",
    },
    "app.grandvisor.tiled.ArchiveStartupPlaybackAndroidTest": {
        "progressiveNativeCmafPresentsBeforeTailAndMatchesWholeParent",
        "preparedLeaseDemandSchedulesBoundedFollowingFragment",
        "matchedActualArchiveHandoffRetainsOnlyOneDecoderAndMeasuresFirstFrame",
        "visibleFallbackHandoffAndCancellationRestoreRealMedia3Decoder",
        "appScreenOffAndStopRetireArchiveNativeAndBakedOwnersEvenOnProducerFailure",
    },
    "app.grandvisor.SingleFeedRelayoutAndroidTest": {
        "deferredClearSourceDoesNotStartOrdinaryPlayer",
        "removingTheMainTileRefitsTheSurvivingDirectFeedAndKeepsItFittedOnResize",
        "removingFourOnboardsPresentsBroadcastOutToTheTowerWithoutTogglingIt",
    },
    "app.grandvisor.scene.PickerPredecodeBenchmarkAndroidTest": {
        "freshCameraThroughOneContinuouslyPlayingDecoder",
    },
    "app.grandvisor.scene.FiveSourceSceneRelayoutAndroidTest": {
        "retainedFourthSourceMovesAfterFiveWindowsBecomeOne",
    },
}


def a4_cases(*, exclude_avc=False):
    root = Path(__file__).resolve().parents[1]/"app/src/androidTest/java"
    selected = []
    fixtures = A4_ACTIVE_FIXTURES if exclude_avc else {**A4_ACTIVE_FIXTURES, **A4_AVC_FIXTURES}
    for cls, required in fixtures.items():
        source = root / Path(*cls.split(".")).with_suffix(".kt")
        require(source.is_file(), f"Missing A4 instrumentation source {cls}")
        text = re.sub(r"/\*.*?\*/", "", source.read_text(), flags=re.S)
        package, _, name = cls.rpartition(".")
        require(re.search(rf"(?m)^package\s+{re.escape(package)}\s*$", text)
                and re.search(rf"(?m)^class\s+{name}\b", text), f"Unexpected A4 test identity {cls}")
        methods = re.findall(r"(?m)^\s*@Test\s+fun\s+([A-Za-z_]\w*)\s*\(\s*\)", text)
        require(len(methods) == len(set(methods)) == len(re.findall(r"(?m)^\s*@Test\b", text)),
                f"Duplicate or unsupported A4 test declaration in {cls}")
        missing = required.difference(methods)
        require(not missing, f"Missing A4 gates in {cls}: {sorted(missing)}")
        selected.extend(f"{cls}#{method}" for method in methods)
    require(selected, "Empty A4 fixture scope")
    return selected


def installed_pair(device):
    return dict(apkSha256=device.apk_digest(PACKAGE), testApkSha256=device.apk_digest(PACKAGE+".test"),
                bootEpochTag=device.boot_epoch(), deviceTag=device.device_tag)


def resume_fixture(directory, expected, scope, source, identity, held_fixtures):
    checkpoint = json.loads((directory/"checkpoint.json").read_text())
    require(checkpoint["scope"] == scope and checkpoint["sourceSha"] == source
            and checkpoint["installed"] == identity and checkpoint.get("heldFixtures", []) == held_fixtures,
            "Checkpoint scope, source, installed APKs, device or boot changed")
    # Older checkpoints store their attempted prefix plus the unattempted suffix.
    cases = checkpoint["cases"]
    recorded = checkpoint.get("expected", [row["case"] for row in cases] + checkpoint["remaining"])
    require(recorded == expected, "Checkpoint fixture list changed")
    attempts = checkpoint.get("attempts", cases[:])
    latest, artifacts = {}, set()
    for row in attempts:
        case, name = row["case"], row["artifact"]
        require(case in expected and row["outcome"] in ("OBSERVED", "FAILED")
                and name == Path(name).name and name not in artifacts, "Invalid checkpoint fixture receipt")
        path = directory/name
        require(path.resolve().is_relative_to(directory.resolve()) and path.is_file()
                and digest(path) == row["sha256"], "Checkpoint fixture log missing or changed")
        if row["outcome"] == "OBSERVED":
            verify(path.read_text(errors="replace"), [case])
        artifacts.add(name)
        latest[case] = row
    require(cases == [latest[case] for case in expected if case in latest]
            and checkpoint["remaining"] == [case for case in expected if case not in latest],
            "Inconsistent checkpoint fixture history")
    return latest, attempts


def fixture_progress(expected, scope, source, identity, held_fixtures, latest, attempts):
    return dict(scope=scope, sourceSha=source, installed=identity, expected=expected, heldFixtures=held_fixtures,
                cases=[latest[case] for case in expected if case in latest], attempts=attempts,
                remaining=[case for case in expected if case not in latest],
                pending=[case for case in expected if latest.get(case, {}).get("outcome") != "OBSERVED"])


def save_fixture_checkpoint(directory, progress):
    temporary = None
    try:
        with NamedTemporaryFile(mode="w", encoding="utf-8", dir=directory, delete=False) as temp:
            temporary = Path(temp.name)
            json.dump(progress, temp, indent=2)
        temporary.replace(directory/"checkpoint.json")
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def run_fixture(device, candidate, source, directory, invoke=subprocess.run, *, a4=False, exclude_avc=False, resume=False):
    require(hex_id(source,40) and candidate.get("sourceSha")==source and
            candidate.get("testSourceSha",source)==source, "Source differs from verified candidate metadata")
    keys=("apkSha256","testApkSha256")
    require(all(hex_id(candidate.get(k),64) for k in keys), "Missing candidate APK or test APK identity")
    expected = a4_cases(exclude_avc=exclude_avc) if a4 else cases()
    scope = "LOCAL_ANDROID_A4_FIXTURE_ONLY" if a4 else "LOCAL_ANDROID_FIXTURE_ONLY"
    held_fixtures = sorted(A4_AVC_FIXTURES) if exclude_avc else []
    identity=installed_pair(device)
    require(all(candidate[k]==identity[k] for k in keys), "Installed app or tests differ from candidate")
    if resume:
        latest, attempts = resume_fixture(directory, expected, scope, source, identity, held_fixtures)
    else:
        directory.mkdir(parents=True, exist_ok=False)
        latest, attempts = {}, []
    identity_changed=False
    progress = fixture_progress(expected, scope, source, identity, held_fixtures, latest, attempts)
    save_fixture_checkpoint(directory, progress)
    for ordinal,case in enumerate(expected,1):
        if latest.get(case, {}).get("outcome") == "OBSERVED":
            continue
        path=directory/f"{ordinal:02d}.txt"
        attempt = 1
        while path.exists():
            attempt += 1
            path = directory/f"{ordinal:02d}-attempt-{attempt}.txt"
        command=device.command+["am","instrument","-w","-r","-e","class",case,RUNNER]
        reason=None
        with path.open("xb") as log:
            try:
                result=invoke(command,stdout=log,stderr=subprocess.STDOUT,timeout=120,check=False)
                if result.returncode:
                    reason="INSTRUMENTATION_EXITED"
            except subprocess.TimeoutExpired:
                reason="INSTRUMENTATION_TIMEOUT"
            except OSError:
                reason="ADB_UNAVAILABLE"
        try:
            identity_changed=installed_pair(device)!=identity
        except ValueError:
            identity_changed=True
        if identity_changed:
            reason="DEVICE_OR_APK_CHANGED"
        if reason is None:
            try:
                verify(path.read_text(errors="replace"),[case])
            except ValueError:
                reason="MISSING_FAILED_OR_SKIPPED_CASE"
        row = dict(case=case, outcome="OBSERVED" if reason is None else "FAILED", reason=reason,
                   artifact=path.name, sha256=digest(path))
        latest[case] = row
        attempts.append(row)
        # Preserve completed rows even if the client itself is interrupted.
        progress = fixture_progress(expected, scope, source, identity, held_fixtures, latest, attempts)
        save_fixture_checkpoint(directory, progress)
        if identity_changed:
            break
    return dict(**progress, physicalAcceptance="PENDING", providerAcceptance="PENDING",
                outcome="INCOMPLETE" if identity_changed or progress["pending"] else "OBSERVED", promotion="NONE")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    modes=parser.add_mutually_exclusive_group()
    modes.add_argument("--receipts", type=Path)
    modes.add_argument("--run-installed-fixtures", type=Path, metavar="CANDIDATE_JSON")
    parser.add_argument("--a4", action="store_true",
                        help="Include tablet, foldable, themes and A4 playback routes. With --run-installed-fixtures, "
                             "run the local A4 fixtures from the candidate workflow.")
    parser.add_argument("--exclude-avc", action="store_true",
                        help="Hold the legacy AVC-specific A4 routes and fixtures outside this review.")
    parser.add_argument("--adb",default="adb")
    parser.add_argument("--serial")
    parser.add_argument("--output",type=Path)
    parser.add_argument("--resume", action="store_true", help="Resume an installed fixture sweep in its output directory.")
    parser.add_argument("--source")
    parser.add_argument("--apk")
    args = parser.parse_args()
    if args.exclude_avc and not args.a4:
        parser.error("--exclude-avc requires --a4")
    if args.resume and not args.run_installed_fixtures:
        parser.error("--resume requires --run-installed-fixtures")
    if args.run_installed_fixtures:
        if not args.serial or not args.output:
            parser.error("--run-installed-fixtures requires --serial and --output")
        result=run_fixture(Android(args.adb,args.serial),json.loads(args.run_installed_fixtures.read_text()),
                           args.source,args.output,a4=args.a4,exclude_avc=args.exclude_avc,resume=args.resume)
        (args.output/"summary.json").write_text(json.dumps(result,indent=2))
    elif args.receipts:
        result = review(json.loads(args.receipts.read_text()),args.receipts.parent,args.source,args.apk,args.a4,
                        exclude_avc=args.exclude_avc)
    else:
        result = inventory(args.a4, exclude_avc=args.exclude_avc)
    print(json.dumps(result,indent=2))
    if args.run_installed_fixtures and result["outcome"]!="OBSERVED":
        raise SystemExit(1)
