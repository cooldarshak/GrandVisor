import copy
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

import plan_a31_evidence as screen


def fixture():
    def row(candidate):
        return {"candidate": candidate, "pair": "MAP_POSE_1", "result": "OBSERVED",
                "cpuObservationMs": 12000, "cpuMs": 15000 if candidate else 17000,
                "systemSamples": [{"thermalStatus": 1, "pssKiB": 245760, "energyNwh": v,
                                   "deviceEvidence": {"batteryPlugged": 0}} for v in (2000000, 1500000)]}
    return {"cells": [row(True), row(False)], "networkRouteStable": True, "artifactIdentityVerified": True,
            "comparisons": [{"pair": "MAP_POSE_1", "status": "MATCHED_SCREENING_ONLY"}]}


def canvas_fixture():
    counts=[2,1,2,3,4,3,4,8,1,8]
    rows=[dict(feeds=n,graphAndOutputsRetained=True,decodedSources=n,codedWidth=n*100,codedHeight=100,
               exact1080And540Requested=i<3,activeSourceHeights=[1080]+[540]*(n-1)) for i,n in enumerate(counts)]
    return dict(result="OBSERVED_INTERNAL_ONLY",actions=rows,plannedCounts=[1]+counts)


def switch_actions(round_count):
    counters = {"audioEvents": 1, "audioTrackEvents": 1, "audioUnderruns": 0,
                "audioSinkErrors": 0, "audioPositionStarts": 1}

    def audio_endpoint(position):
        return dict(decoderLifecycle=dict(counters, activeAudioTracks=1,
            sink=dict(scope="MEDIA3_SINK_NOT_ACOUSTIC", owner=1, pauses=0, flushes=0,
                      discontinuities=0, regressions=0, acceptedBytes=position,
                      sampledNs=position, positionUs=position)))

    actions = []
    for index in range(round_count):
        previous = 1
        for name, count in screen.changes(index):
            keep = min(previous, count) if name.startswith("A22_CONTINUITY_") else 3
            previous = count
            windows = []
            for feed in range(count):
                row = dict(tile=feed, source=feed, expectedSource=feed, firstPtsUs=100, secondPtsUs=104,
                           firstSwapUs=30, secondSwapUs=34, maxAdvancingGapUs=4, submittedFrames=2, retained=feed < keep)
                if row["retained"]:
                    row.update(previousSource=feed, previousTile=feed, preCommandSwapUs=-1, previousSwapUs=26,
                               previousPtsUs=96, retainedPtsAdvanced=True, retainedSwitchGapUs=4)
                windows.append(row)
            actions.append(dict(action=name, result="READY", uiVisibilityDurationMs=dict.fromkeys(screen.WAIT_ROLES, 0),
                                before=audio_endpoint(10), after=audio_endpoint(20),
                                programmeAudioContinuity=dict(result="NO_AUDIO_DISRUPTION_EVENT_OBSERVED",
                                                              sinkProgress="ADVANCING", deltas=dict.fromkeys(counters, 0)),
                                motionEvidence=dict(peakActiveVideoDecoders=1, ownerChanges=0,
                                    eglWindowEvidence=dict(result="ADVANCING_SUBMISSIONS", sourceRevision=1,
                                                           expectedRevision=1, windows=windows))))
    return actions


def resume_fixture():
    source, apk = "a"*40, "b"*64
    scope = dict(sourceSha=source, apkSha256=apk, device="test-device", content="same replay",
                 configuration="config", mode="COMPLETE", anchor=1000, networkKey="test",
                 channels=list(range(8)), layout="AUTO", speed=1, qualityOverrides=[])
    original = dict(fixture(), sourceSha=source, apkSha256=apk, campaignMode="COMPLETE", run=100,
                    resumeSchema=31, resumeScope=scope)
    for row in original["cells"]:
        endpoint = dict(sourceRenditions={"main":"1080p"},route="clear",presentationPath="GL",outputDisplayId=0)
        row.update(feeds=1,geometryVerdict="PASS",durationMs=12000,advancedMs=12000,targetMeasurementStartMs=1000,
                   windowStartMediaMs=1000,samples=[],start=endpoint,end=dict(endpoint))
        for sample in row["systemSamples"]:
            sample["deviceEvidence"].update(displayId=0,displayModeId=1,displayRefreshHz=60,
                                           displayEvidenceScope="ATTACHED_VIDEO_OUTPUT")
        row["cell"] = row["pair"] + ("_CANDIDATE" if row["candidate"] else "_CONTROL")
    name = "MAP_POSE_1"
    original["sealedPairReceipts"] = [dict(pair=name, run=100, arms=original["cells"],
        comparison=original["comparisons"][0], networkStable=True, artifactVerified=True)]
    next_run = copy.deepcopy(dict(original, run=200, originalRun=100, cells=[], comparisons=[],
        resumedPairIds=[name], resumedPairCount=1, currentRequestedPairs=sorted(screen.PAIRS-{name})))
    return original, next_run


def metadata_fixture():
    report, _ = resume_fixture()
    name = screen.METADATA_PAIR
    actions = []
    keys = ("NATIVE_METADATA_PAYLOAD_STORED", "NATIVE_METADATA_PAYLOAD_READ", "INDEX_CANDIDATE_HIT")
    source_renditions = dict.fromkeys(("main", "radio", "north", "south"), [1920, 1080])

    def snapshot(n, stored, warm):
        return dict(sourceRenditions=source_renditions if n == 4 else {"main": [1920, 1080]},
                    finiteReplayCacheLifetimeTotals=dict(zip(keys, (stored, warm, warm))))

    for row in report["cells"]:
        candidate = row["candidate"]
        delta = int(candidate)
        cell = name + ("_CANDIDATE" if candidate else "_CONTROL")
        steps = [
            ("A2_SELECT_", snapshot(1, 4, 3), snapshot(4, 4 + delta, 3)),
            ("A3_METADATA_WARM_RELEASE_", snapshot(4, 4 + delta, 3), snapshot(1, 4 + delta, 3)),
            ("A3_METADATA_WARM_REUSE_", snapshot(1, 4 + delta, 3), snapshot(4, 4 + delta, 3 + delta)),
            ("A3_METADATA_WARM_SEEK_", snapshot(4, 4 + delta, 3 + delta), snapshot(4, 4 + delta, 3 + delta)),
        ]
        cycle = [dict(action=prefix + cell, result="READY", before=before, after=after)
                 for prefix, before, after in steps]
        cycle[-1]["seekTargetMs"] = 1000
        row.update(pair=name, cell=cell, feeds=4, replayAnchorMs=1000, warmReplayCycle="EXACT_SOURCE_RESELECTION",
                   actionIndexStartInclusive=len(actions), actionIndexEndExclusive=len(actions) + len(cycle),
                   actions=cycle, activationEvidence="ACTUAL_PROCESS_EVENT_OBSERVED" if candidate else "CONTROL_REQUEST_ONLY",
                   nativeActivation={"counts": {"INDEX_CANDIDATE_HIT": delta, "INDEX_CANDIDATE_MISS": delta,
                       "METADATA_NATIVE_PAYLOAD_READ": delta, "METADATA_NATIVE_MUTATION_APPLIED": delta}})
        for point in (row["start"], row["end"]):
            point["sourceRenditions"] = source_renditions
        actions.extend(cycle)
    report.update(actions=actions, comparisons=[dict(pair=name, status="MATCHED_SCREENING_ONLY")])
    return report


class Audit(unittest.TestCase):
    def test_post_seek_switch_requires_both_recovery_baselines(self):
        action = switch_actions(1)[0]
        probe = action["motionEvidence"]
        for audio, frame in [(True, False), (False, True), (True, True)]:
            with self.subTest(audio=audio, frame=frame):
                probe["postSeekContinuityBaseline"] = dict(programmeReady=audio, preCommandFrame=frame)
                issues = screen.switch_screen(action, action["action"], 2, 1)["issues"]
                self.assertEqual(not (audio and frame), "POST_SEEK_CONTINUITY_BASELINE_UNVERIFIED" in issues)

    def test_switch_reconciles_audio_proof_even_when_the_app_reports_pass(self):
        action = switch_actions(1)[0]
        self.assertEqual("VERIFIED_INTERNAL_ONLY", screen.programme_audio_screen(action))
        for field, value, reason in (
                ("audioPositionStarts", 2, "POSITION_START_CALLBACK_CHANGED"),
                ("audioUnderruns", 1, "LIFECYCLE_COUNTER_CHANGED"),
                ("audioTrackEvents", 2, "LIFECYCLE_COUNTER_CHANGED"),
                ("audioSinkErrors", False, "MISSING_LIFECYCLE_COUNTERS")):
            with self.subTest(field=field):
                changed = copy.deepcopy(action)
                changed["after"]["decoderLifecycle"][field] = value
                result = screen.switch_screen(changed, action["action"], 2, 1)
                self.assertEqual(reason, result["programmeAudioScreen"])
                self.assertIn("AUDIO_CHANGED_OR_UNVERIFIED", result["issues"])
        for field, value, reason in (
                ("owner", 2, "SINK_OWNER_CHANGED_OR_UNVERIFIED"),
                ("flushes", 1, "SINK_INTERRUPTION_COUNTER_CHANGED"),
                ("positionUs", 10, "SINK_PROGRESS_UNVERIFIED")):
            with self.subTest(field=field):
                changed = copy.deepcopy(action)
                changed["after"]["decoderLifecycle"]["sink"][field] = value
                self.assertEqual(reason, screen.programme_audio_screen(changed))
        self.assertEqual("AUDIO_RECEIPT_MISMATCH", screen.programme_audio_screen(
            dict(action, programmeAudioContinuity={"result": "NO_AUDIO_DISRUPTION_EVENT_OBSERVED"})))

    def test_reparsed_body_needs_both_warm_arms_and_a_native_match(self):
        report = metadata_fixture()
        for row in report["cells"]:
            row["metadataAdmissionDeltas"] = {"PARSE_BODY_REUSED": 1}
            for i, action in enumerate(row["actions"]):
                for stage in ("before", "after"):
                    warm = int(i > 2 or (i == 2 and stage == "after"))
                    action[stage]["finiteReplayCacheLifetimeTotals"].update(
                        PARSE_BODY_STORED=int(i > 0 or stage == "after"), PARSE_BODY_REUSED=warm,
                        PARSE_BODY_NATIVE_REUSED=warm * int(row["candidate"]))
        result = screen.pair_report(report, screen.METADATA_PAIR)
        self.assertEqual("REFETCHED_IDENTICAL_BODY", result["metadataReuse"]["mode"])
        candidate = next(row for row in report["cells"] if row["candidate"])
        candidate["actions"][2]["after"]["finiteReplayCacheLifetimeTotals"]["PARSE_BODY_NATIVE_REUSED"] = 0
        self.assertEqual("REFETCHED_PARSE_REUSE_UNVERIFIED", screen.pair_report(report, screen.METADATA_PAIR)["reason"])

    def test_metadata_match_proves_cold_store_and_warm_readback_on_the_reselected_feeds(self):
        report = metadata_fixture()
        result = screen.pair_report(report, screen.METADATA_PAIR)
        self.assertEqual("PAIRED_SCREEN_ONLY", result["screen"])
        self.assertTrue(result["metadataReuse"]["verified"])
        self.assertEqual(1, result["metadataReuse"]["candidate"]["NATIVE_METADATA_PAYLOAD_READ"])

        # There was a native read in the arm, but none during the actual warm reselection.
        warm = report["cells"][0]["actions"][2]
        warm["before"]["finiteReplayCacheLifetimeTotals"]["NATIVE_METADATA_PAYLOAD_READ"] = 4
        result = screen.pair_report(report, screen.METADATA_PAIR)
        self.assertEqual("PROVIDER_NATIVE_WARM_REUSE_UNVERIFIED", result["reason"])
        self.assertNotIn("cpuDeltaPoints", result)

    def test_metadata_rejects_unbound_actions_wrong_sources_or_unproven_counters(self):
        def reason(report):
            return screen.pair_report(report, screen.METADATA_PAIR)["reason"]

        report = metadata_fixture()
        candidate = report["cells"][0]
        candidate["actions"] = copy.deepcopy(candidate["actions"])
        report["actions"][2]["result"] = "FAILED"
        self.assertEqual("WARM_RESELECTION_UNVERIFIED", reason(report))

        report = metadata_fixture()
        report["actions"][2]["after"]["sourceRenditions"] = {str(i): [1920, 1080] for i in range(4)}
        self.assertEqual("WARM_RESELECTION_UNVERIFIED", reason(report))

        report = metadata_fixture()
        report["actions"][3]["seekTargetMs"] = 2000
        self.assertEqual("WARM_RESELECTION_UNVERIFIED", reason(report))

        report = metadata_fixture()
        del report["actions"][0]["after"]["finiteReplayCacheLifetimeTotals"]["NATIVE_METADATA_PAYLOAD_STORED"]
        self.assertEqual("METADATA_COUNTERS_UNVERIFIED", reason(report))

        report = metadata_fixture()
        report["cells"][1]["nativeActivation"]["counts"]["INDEX_CANDIDATE_MISS"] = 1
        self.assertEqual("METADATA_CONTROL_CONTAMINATION", reason(report))

    def test_short_qualification_keeps_an_unproven_reported_metadata_match_open(self):
        report = metadata_fixture()
        report.update(campaignMode="QUALIFICATION", focusedFollowUp=True,
                      qualification={"screenResult": "FOCUSED_CASES_COMPLETE", "scheduledPairs": [screen.METADATA_PAIR]},
                      operationEvidence={"scope": "SAMPLED_CALLER_RECEIPTS", "recorded": 1,
                                         "discarded": 0, "findings": 0})
        report["cells"][0]["nativeActivation"]["counts"]["METADATA_NATIVE_PAYLOAD_READ"] = 0
        checked = screen.audit(report)
        self.assertEqual([screen.METADATA_PAIR], checked["openPairs"])
        self.assertEqual("PARTIAL", checked["shortQualification"]["screenResult"])
        self.assertEqual("PROVIDER_NATIVE_WARM_REUSE_UNVERIFIED", checked["shortQualification"]["metadataReview"])
        report["cells"] = []
        checked = screen.audit(report)
        self.assertEqual("PARTIAL", checked["shortQualification"]["screenResult"])
        self.assertEqual("MISSING_OR_DUPLICATE_ARMS", checked["shortQualification"]["metadataReview"])

    def test_protection_evidence_covers_every_sample_in_both_arms(self):
        for expected, other in (("DRM", "CLEAR"), ("CLEAR", "DRM")):
            report = fixture()
            report["resumeScope"] = dict(videoProtection=expected)
            arms = report["cells"]
            for row in arms:
                row.update(start=dict(videoProtection=expected), end=dict(videoProtection=expected),
                           samples=[dict(videoProtection=expected)] * 2)
            self.assertTrue(screen.protection_matches(report, arms))
            self.assertFalse(screen.protection_matches({}, arms))
            for point in (arms[0]["start"], arms[1]["end"], arms[1]["samples"][1]):
                for bad in (other, None, "UNKNOWN"):
                    point["videoProtection"] = bad
                    self.assertEqual(screen.pair_report(report, "MAP_POSE_1")["reason"], "VIDEO_PROTECTION_UNVERIFIED")
                point["videoProtection"] = expected
            arms[0]["samples"] = []
            self.assertFalse(screen.protection_matches(report, arms))

    def test_drm_round_keeps_all_switches_and_cannot_credit_clear_canvas(self):
        report, _ = resume_fixture()
        report["resumeScope"]["videoProtection"] = "DRM"
        rows = [dict(action=name, videoBefore="DRM", videoAfter="DRM") for name, _ in screen.changes(0)]
        self.assertEqual(17, len(rows))
        report.update(actions=rows, adaptiveCanvasSelection=canvas_fixture(), continuity=[
            dict(index=0, candidate=False, result="OBSERVED_INTERNAL_ONLY", unsupportedCounts=[],
                 videoProtection="DRM", drmStartReady=True, adaptiveStartReady=False,
                 rapidSupersession=dict(seekDispatchObserved=True), actionStart=0, actionEnd=len(rows))])
        self.assertFalse(screen.valid_round(report, 0))
        rapid = report["continuity"][0]["rapidSupersession"]
        rapid.update(admitted=True, seekIssued=True, compositionPreparationObserved=True, videoProtection="DRM",
                     seekTargetMs=2000, firstPositionMs=2000, lastPositionMs=2100, firstElapsedMs=10, lastElapsedMs=110,
                     renderedDelta=3)
        self.assertTrue(screen.valid_round(report, 0))
        self.assertEqual(110, screen.rapid_recovery(report)["dispatchToObservedMotionMs"]["median"])
        rapid["renderedDelta"] = 0
        self.assertEqual(0, screen.rapid_recovery(report)["dispatchToObservedMotionMs"]["n"])
        rapid["renderedDelta"] = 3
        for key, bad in (("renderedDelta", 0), ("firstElapsedMs", True), ("lastPositionMs", 3500),
                         ("videoProtection", "CLEAR"), ("compositionPreparationObserved", False)):
            self.assertFalse(screen.rapid_verified({**rapid, key: bad}, "DRM"))
        self.assertFalse(screen.audit(report)["gates"]["canvas"])
        rows[-1]["videoAfter"] = "CLEAR"
        self.assertFalse(screen.valid_round(report, 0))
        self.assertIn("VIDEO_PROTECTION_CHANGED_OR_UNKNOWN", screen.switch_audit(report)["rows"][16]["issues"])
        rows[-1].pop("videoAfter")
        self.assertFalse(screen.valid_round(report, 0))


    def test_short_qualification_rechecks_capture_before_crediting_completion(self):
        original = {"screenResult": "FOCUSED_CASES_COMPLETE"}
        report = {"campaignMode": "QUALIFICATION", "qualification": original}
        self.assertEqual(original, screen.audit(report)["shortQualification"])
        good = {"scope": "SAMPLED_CALLER_RECEIPTS", "recorded": 2, "discarded": 0, "findings": 0}
        for evidence, status in (
            (good, "RECONCILED"), ({**good, "discarded": 1}, "TRUNCATED"),
            ({**good, "unmatchedArchiveClaims": 0}, "RECONCILED"),
            ({**good, "unmatchedArchiveClaims": 1}, "UNMATCHED_ARCHIVE_CLAIMS"),
            ({**good, "unmatchedArchiveClaims": 1, "findings": 1}, "CONFLICT"),
            ({**good, "unmatchedArchiveClaims": 2, "findings": 1}, "INVALID"),
            ({**good, "unmatchedArchiveClaims": True}, "INVALID"),
            ({**good, "unmatchedPermissions": 1}, "UNMATCHED_PERMISSIONS"),
            ({**good, "unmatchedPermissions": True}, "INVALID"),
            ({**good, "recorded": 0}, "EMPTY"), ({**good, "findings": 1}, "CONFLICT"),
            ({**good, "findings": True}, "INVALID"), ({**good, "findings": 3}, "INVALID"),
            ({**good, "recorded": 2**31}, "INVALID"), ({**good, "scope": "OTHER"}, "INVALID"),
            (None, "NOT_RECORDED"),
        ):
            with self.subTest(status=status, evidence=evidence):
                reviewed = screen.audit(dict(report, operationEvidence=evidence))["shortQualification"]
                self.assertEqual(status, reviewed["operationReconciliationStatus"])
                if status == "RECONCILED":
                    self.assertEqual(original["screenResult"], reviewed["screenResult"])
                else:
                    self.assertEqual("PARTIAL", reviewed["screenResult"])
                    self.assertEqual(original["screenResult"], reviewed["reportedScreenResult"])
        self.assertEqual("FOCUSED_CASES_COMPLETE", original["screenResult"])
        metadata = dict(report, qualification={"screenResult": "METADATA_PAIR_VERIFIED"},
                        operationEvidence={**good, "unmatchedArchiveClaims": 1})
        self.assertEqual("PARTIAL", screen.short_qualification(metadata)["screenResult"])

    def test_resume_needs_original_sealed_pair_and_keeps_independent_durations(self):
        prior, report = resume_fixture()
        report["resumeScope"]["speed"] = 1.0
        checked = screen.audit(report, prior=[prior])
        self.assertFalse(checked["gates"]["fullCurrentCampaign"])
        self.assertFalse(checked["gates"]["allCurrentPairs"])
        self.assertEqual(0, checked["pairedScreens"])
        self.assertEqual(15, len(checked["openPairs"]))
        info = checked["resume"]
        self.assertEqual([],info["issues"])
        self.assertEqual({"MAP_POSE_1":100},info["priorPairsByRun"])
        self.assertEqual(14, len(info["pendingPairs"]))
        for history in ([], [prior,prior], [dict(prior, sealedPairReceipts=[])],
                        [dict(prior, artifactIdentityVerified=False)]):
            self.assertIn("MAP_POSE_1",screen.audit(report,prior=history)["resume"]["pendingPairs"])

    def test_repeated_resume_must_chain_to_the_actual_source_and_excludes_older_builds(self):
        prior, second = resume_fixture()
        third = copy.deepcopy(dict(second, run=300, originalRun=200, historicalPairIds=["ATLAS_4"]))
        verified = screen.audit(third,prior=[prior,second])["resume"]
        self.assertEqual({"MAP_POSE_1":100},verified["priorPairsByRun"])
        self.assertIn("ATLAS_4",verified["pendingPairs"])
        self.assertEqual({},screen.audit(third,prior=[prior])["resume"]["priorPairsByRun"])
        for key, value in (("apkSha256","c"*64),("networkKey","new"),("speed",True),
                           ("channels",list(reversed(range(8)))),("anchor",1001)):
            wrong = copy.deepcopy(prior)
            wrong["resumeScope"][key]=value
            if key=="apkSha256":
                wrong[key]=value
            self.assertEqual({},screen.audit(third,prior=[wrong,second])["resume"]["priorPairsByRun"])

    def test_prior_comparison_is_not_a_substitute_for_matched_source_and_display(self):
        for edit in ("height","display","missing","timing","route","chain"):
            prior, second = resume_fixture()
            third = copy.deepcopy(dict(second,run=300,originalRun=200))
            for r in (prior,second,third):
                arm=r["sealedPairReceipts"][0]["arms"][0]
                if edit=="height":
                    arm["end"]["sourceRenditions"]={"main":"540p"}
                if edit=="display":
                    arm["systemSamples"][1]["deviceEvidence"]["displayModeId"]=2
                if edit=="missing":
                    del arm["samples"]
                if edit=="timing":
                    arm["advancedMs"]=100
                if edit=="route":
                    arm["samples"]=[dict(arm["start"],route="different")]
            if edit=="chain":
                second["sealedPairReceipts"].clear()
            info=screen.audit(third,prior=[prior,second])["resume"]
            self.assertIn("MAP_POSE_1",info["pendingPairs"],edit)
            self.assertTrue(info["issues"],edit)

    def test_stale_summary_swapped_or_replayed_arms_and_short_windows_remain_open(self):
        prior, report = resume_fixture()
        for edit in ("double","cpu","candidate","short","repeat","inventory"):
            r, p = copy.deepcopy(report), copy.deepcopy(prior)
            receipt = r["sealedPairReceipts"][0]
            if edit=="double":
                r["sealedPairReceipts"].append(receipt)
            if edit=="cpu":
                receipt["arms"][0]["cpuMs"] += 1
            if edit=="candidate":
                receipt["arms"][0]["candidate"]=1
            if edit=="short":
                receipt["arms"][1]["cpuObservationMs"]=p["cells"][1]["cpuObservationMs"]=11999
            if edit=="repeat":
                r["cells"]=p["cells"][:1]
            if edit=="inventory":
                r["currentRequestedPairs"].pop()
            result = screen.audit(r,prior=[p])["resume"]
            self.assertIn("MAP_POSE_1",result["pendingPairs"],edit)
            self.assertTrue(result["issues"])

    def test_rollback_checks_every_flag_and_an_owned_stop_not_just_empty_tiles(self):
        flags=dict.fromkeys(screen.TRANSIENT_FLAGS,False)
        report=dict(originalTransientFlags=flags,finalTransientFlags=flags,transientFlagsRestored=True,
                    rendererRequestRestored=True, rendererLeaseRetired=True,
                    terminalDisposition="OWNED_REPLAY_STOPPED",terminalViewerSelectionCleared=True)
        self.assertTrue(screen.audit(report)["gates"]["rollbackRequests"])
        for k in flags:
            result=screen.rollback(dict(report,finalTransientFlags=dict(flags,**{k:True})))
            self.assertFalse(result["flags"])
            self.assertEqual([k],result["changed"])
        for change in (dict(rendererLeaseRetired=False),dict(terminalDisposition="NOT_OWNED"),
                       dict(rendererRequestRestored=False),dict(finalTransientFlags={}),
                       dict(finalTransientFlags=dict(flags,mapPose=0))):
            self.assertFalse(screen.audit(dict(report,**change))["gates"]["rollbackRequests"])

    def test_benchmark_must_report_actual_flags_after_retiring_the_replay(self):
        initial = dict.fromkeys(screen.TRANSIENT_FLAGS, False)
        initial["selectionCandidate"] = True
        final = dict(initial, selectionCandidate=False)
        report = dict(originalTransientFlags=initial, finalTransientFlags=final,
                      transientFlagsRestored=True, selectionAuthorityDetached=True,
                      rendererRequestRestored=True, rendererLeaseRetired=True,
                      terminalDisposition="OWNED_REPLAY_STOPPED", terminalViewerSelectionCleared=True)
        self.assertTrue(screen.rollback(report)["selectionSessionDetached"])
        self.assertTrue(screen.audit(report)["gates"]["rollbackRequests"])
        for changes in (dict(terminalDisposition="UNKNOWN"), dict(selectionAuthorityDetached=False),
                        dict(finalTransientFlags=initial), dict(finalTransientFlags=dict(final, mapPose=True))):
            self.assertFalse(screen.audit(dict(report, **changes))["gates"]["rollbackRequests"])

    def test_owning_an_empty_viewer_cannot_substitute_for_retired_resources(self):
        row=dict(scope="PROCESS_MEDIA_AND_HUD_AFTER_OWNED_STOP",result="ZERO_OBSERVED",observedAtMs=50,
                 attempts=2,fragmentIdleBytes=100,engineActive=False,engineLiveExtents=False,hudLiveExtents=False,
                 videoDecoders=0,fragmentLiveBytes=0,hudOwners=0,media3Allocators=0,media3InUseBytes=0)
        report=dict(terminalDisposition="OWNED_REPLAY_STOPPED",terminalViewerSelectionCleared=True,
                    catalogueFrameMs=40,afterStop=row)
        self.assertTrue(screen.audit(report)["gates"]["retirementSnapshot"])
        for k in row:
            self.assertFalse(screen.observed_retirement(dict(report,afterStop=dict(row,**{k:None}))),k)
        for change in (dict(engineActive=True),dict(media3Allocators=1),dict(observedAtMs=39),
                       dict(fragmentLiveBytes=2),dict(videoDecoders=1),dict(result="STILL_LIVE")):
            self.assertFalse(screen.observed_retirement(dict(report,afterStop=dict(row,**change))))

    def test_after_stop_rejects_nonzero_registry_and_detached_audio(self):
        row=dict(scope="PROCESS_MEDIA_AND_HUD_AFTER_OWNED_STOP",result="ZERO_OBSERVED",observedAtMs=50,
                 attempts=2,fragmentIdleBytes=100,engineActive=False,engineLiveExtents=False,hudLiveExtents=False,
                 videoDecoders=0,fragmentLiveBytes=0,hudOwners=0,media3Allocators=0,media3InUseBytes=0)
        fence=dict(hostGeneration=2,audioDecoders=0,audioTracks=0,localPlayers=0,radio=False,
                   cast=False,externalDisplay=False,selection=False)
        registry=dict(schema=1,cronet=0,selection=0,scheduler=0,metadataIndex=0,archiveLane=0,
                      httpClient=0,httpResponses=0,progressiveDownload=0,replayIndices=0)
        report=dict(terminalDisposition="OWNED_REPLAY_STOPPED",terminalViewerSelectionCleared=True,
                    catalogueFrameMs=40,afterStop=dict(row,ownerFence=fence,playbackRegistries=registry))
        self.assertTrue(screen.rollback(report)["playbackRegistriesRetired"])
        for key in registry:
            invalid=dict(registry,**{key:7})
            self.assertFalse(screen.observed_retirement(dict(report,afterStop=dict(row,
                ownerFence=fence,playbackRegistries=invalid))))
        self.assertFalse(screen.observed_retirement(dict(report,afterStop=dict(row,
            ownerFence=dict(fence,audioTracks=1),playbackRegistries=registry))))

    def test_current_campaign_binds_stage_timing_to_the_tap_and_final_cleanup(self):
        actions = [dict(actionId="1000:1",intentAtElapsedMs=1050,
                        readinessObservedAtElapsedMs=1099,actionTotalMs=49)]
        report = dict(run=1000,stageSession="scope",dispatchDelayMs=40,stageJournalMs=10,
                      stageJournalFailures=0,cleanupStartedMs=100,actions=actions)
        self.assertTrue(screen.campaign_clock(report))
        for change in (dict(stageJournalFailures=1),dict(stageJournalMs=61),dict(dispatchDelayMs=51),
                       dict(actions=actions+actions),dict(actions=[dict(actions[0],actionId="1001:1")]),
                       dict(actions=[dict(actions[0],actionTotalMs=48)]),
                       dict(actions=[dict(actions[0],readinessObservedAtElapsedMs=1101,actionTotalMs=51)])):
            self.assertFalse(screen.campaign_clock(dict(report,**change)))
        self.assertTrue(screen.campaign_clock({}))

    def test_publication_alone_cannot_acknowledge_cleanup_or_notification(self):
        report=dict(terminalProtocol=1,terminalAttempt="attempt",terminalViewerSelectionCleared=True,
                    cleanupStartedMs=10,cleanupFinishedMs=20,catalogueFrameMs=30)
        receipt=dict(**report, terminalPhase="FINISHED",budgetMs=1_200_000,run=10,
                     sourceSha="a"*40,apkSha256="b"*64,archiveSha256="c"*64,
                     elapsedThroughZipPublicationMs=40, elapsedThroughReceiptAttemptMs=50,
                     elapsedThroughNotificationMs=60,notificationDispatched=True,
                     terminalWithinBudget=True,publicReceiptSaved=True,checkpointSaved=True,
                     terminalReceiptSaved=True,archiveReadbackVerified=True,zipPublished=True,
                     withinBudget=True,measurementResult="COMPLETE_SCREEN_ONLY")
        self.assertTrue(screen.terminal_actions(report,receipt))
        for change in (dict(terminalAttempt="stale"),dict(terminalPhase="ZIP_FINISHED"),dict(notificationDispatched=False),
                       dict(elapsedThroughNotificationMs=49),dict(elapsedThroughNotificationMs=1_200_001),
                       dict(catalogueFrameMs=31),dict(publicReceiptSaved=False)):
            self.assertFalse(screen.terminal_actions(report,dict(receipt,**change)))
        source=dict(terminalArchiveReceipt=dict(receipt,terminalPhase="ZIP_FINISHED"))
        with self.assertRaises(ValueError):
            screen.bind_completion(source,dict(receipt,run=11))
        with self.assertRaises(ValueError):
            screen.bind_completion(source,dict(receipt,terminalAttempt="stale"))
        screen.bind_completion(source,dict(terminalArchiveReceipt=receipt))
        self.assertEqual("FINISHED",source["terminalArchiveReceipt"]["terminalPhase"])

    def test_hud_uses_measured_costs_and_rejects_thermal_and_output_changes(self):
        rows=[]
        for name,cpu in (("AA_FIRST",18000),("AA_SECOND",18120),("HUD_OFF",12000),
                         ("MAP_ONLY",15600),("TOWER_ONLY",13200),("HUD_BOTH",18000)):
            output=dict(route="CLEAR",decoderMode="SINGLE",codedWidth=1920,codedHeight=2176,displayWidth=1920,
                        displayHeight=2160,activeSourceHeights=[540]*4,localActiveVideoDecoders=1)
            rows.append(dict(fixture()["cells"][0],name=name,feeds=4,targetMeasurementStartMs=150000,
                playbackSpeed=1,detailedObserver=False,renderedBuffers=600,cpuMs=cpu,start=output,end=dict(output),
                map=name not in ("HUD_OFF","TOWER_ONLY"),tower=name not in ("HUD_OFF","MAP_ONLY")))
        data=dict(baselineWindows=rows,artifactIdentityVerified=True,networkRouteStable=True,
            hudCpuEffects={k:dict(matched=True,cpuPercentagePointDelta=v) for k,v in
                           dict(AA_DRIFT=1,MAP_ONLY=30,TOWER_ONLY=10,HUD_BOTH=50).items()})
        report=screen.hud_costs(data)
        self.assertTrue(report["qualified"])
        self.assertAlmostEqual(1,report["rawAaDriftPoints"])
        self.assertAlmostEqual(6,report["deltas"]["MAP_ONLY"]["cpuMsPerBuffer"])
        rows[-1]["cpuMs"]=17000
        self.assertEqual("APP_EVIDENCE_MISMATCH",screen.hud_costs(data)["reason"])
        rows[-1]["end"]["codedHeight"]=1080
        self.assertEqual("OUTPUT_CHANGED_OR_UNKNOWN",screen.hud_costs(data)["reason"])
        rows[0]["systemSamples"][0]["thermalStatus"]=4
        self.assertEqual("THERMAL_STRESS_OR_UNKNOWN",screen.hud_costs(data)["reason"])


    def test_visible_process_ticks_and_lifetimes_are_separate_from_main_cpu(self):
        def sample(t):
            rows=[dict(pid=k,startTicks=15,cpuTicks=k*t,self=k==1,pssKiB=k*1024) for k in (1,2)]
            return dict(elapsedMs=t*20, thermalStatus=1,batteryTemperatureTenthsC=320+t//5,energyNwh=5000-4*t,
                        deviceEvidence=dict(batteryPlugged=0,processInventory=dict(ticksPerSecond=100,processes=rows)))
        samples=[sample(t) for t in (0,50,100)]
        result=screen.arm(dict(cpuMs=500,cpuObservationMs=2000,systemSamples=samples))
        self.assertEqual(25,result["cpuPct"])
        self.assertEqual(150,result["processInventory"]["cpuPct"])
        self.assertEqual(3,result["processInventory"]["sampledPeakPssMiB"])
        self.assertEqual(2,result["batteryRiseC"])
        # 400 nWh in two seconds is 0.012 mWh per minute.
        self.assertAlmostEqual(0.0432,result["inventoryDeviceJoulesPerMinute"])
        peer=samples[1]["deviceEvidence"]["processInventory"]["processes"][1]
        peer["pssKiB"]=None
        self.assertIsNone(screen.process_inventory(samples)["sampledPeakPssMiB"])
        peer["startTicks"]=42
        self.assertEqual("PROCESS_SET_CHANGED",screen.process_inventory(samples)["status"])
        peer["startTicks"]=15
        peer["cpuTicks"]=500
        self.assertEqual("COUNTER_RESET",screen.process_inventory(samples)["status"])

    def test_flat_energy_never_counts_as_free_playback(self):
        samples=fixture()["cells"][0]["systemSamples"]
        samples[-1]["energyNwh"]=samples[0]["energyNwh"]
        self.assertIsNone(screen.arm(dict(systemSamples=samples))["deviceDischargeMWh"])
        self.assertEqual("UNAVAILABLE",screen.process_inventory(samples)["status"])


    def test_raw_matched_numerators_are_preserved_in_either_order(self):
        data = fixture()
        for order in ["BA", "AB"]:
            result = screen.pair_report(data, "MAP_POSE_1")
            self.assertEqual(order, result["order"])
            self.assertAlmostEqual(-16.667, result["cpuDeltaPoints"])
            self.assertEqual(240, result["arms"][0]["peakPssMiB"])
            self.assertEqual(.5, result["arms"][1]["deviceDischargeMWh"])
            data["cells"].reverse()

    def test_hot_short_rejected_and_duplicate_trials(self):
        data = fixture()
        for row in data["cells"]:
            for sample in row["systemSamples"]:
                sample["thermalStatus"] = 3
        self.assertEqual("THERMAL_STRESS_DRIFT_OR_UNKNOWN", screen.pair_report(data, "MAP_POSE_1")["reason"])
        data["cells"][0]["cpuObservationMs"] = 11999
        self.assertEqual("WINDOW_INCOMPLETE", screen.pair_report(data, "MAP_POSE_1")["reason"])
        data["cells"].append(data["cells"][0])
        self.assertEqual("MISSING_OR_DUPLICATE_ARMS", screen.pair_report(data, "MAP_POSE_1")["reason"])

    def test_cpu_can_be_observed_without_energy_and_without_qualification(self):
        data = fixture()
        data["cells"][1]["systemSamples"][0]["deviceEvidence"]["batteryPlugged"] = 1
        pair = screen.pair_report(data, "MAP_POSE_1")
        self.assertNotIn("deviceDischargeDeltaMWh", pair)
        data["cells"][0]["nativeActivation"] = {"counts": {"MAP_FALLBACK": 1}}
        result = screen.audit(data)
        self.assertEqual(0, result["pairedScreens"])
        self.assertEqual(15, len(result["openPairs"]))
        self.assertEqual("NONE", result["promotion"])

    def test_transition_only_does_not_score_steady_cpu(self):
        data = fixture()
        data["comparisons"][0]["status"] = "MATCHED_TRANSITION_SCREEN_ONLY"
        self.assertNotIn("cpuDeltaPoints", screen.pair_report(data, "MAP_POSE_1"))

    def test_one_timeline_and_fourteen_steady_screens_can_finish(self):
        data = fixture()
        data["cells"], data["comparisons"] = [], []
        for name in screen.PAIRS:
            data["cells"].extend(dict(row, pair=name) for row in fixture()["cells"])
            status = "MATCHED_TRANSITION_SCREEN_ONLY" if name.startswith("A2_1") else "MATCHED_SCREENING_ONLY"
            data["comparisons"].append(dict(pair=name, status=status,
                selectionTransitionCpuDeltaMs=-5, selectionTransitionElapsedDeltaMs=1))
        result = screen.audit(data)
        self.assertTrue(result["gates"]["allCurrentPairs"])
        self.assertEqual(14, result["pairedScreens"])
        self.assertEqual(["A2_1_SOURCE_TIMELINE_4"], result["transitionScreens"])
        self.assertEqual([], result["openPairs"])
        for c in data["comparisons"]:
            c.pop("selectionTransitionCpuDeltaMs")
        self.assertFalse(screen.audit(data)["gates"]["allCurrentPairs"])

    def test_missing_motion_cannot_be_hidden_by_another_round(self):
        actions = switch_actions(6)
        self.assertEqual(77,len(actions))
        summary=screen.audit(dict(actions=actions))["switches"]
        self.assertEqual(77,summary["verified"])
        self.assertEqual(.034,summary["rows"][0]["lastAddedSecondSwapMs"])
        self.assertIsNone(summary["rows"][1]["lastAddedSecondSwapMs"])
        self.assertEqual(0,screen.audit({})["switches"]["verified"])
        # If the first 17 actions were done earlier the next round starts
        # from one again. It must not be interpreted as missing or shifted.
        prior, report = resume_fixture()
        prior.update(adaptiveCanvasSelection=canvas_fixture(),actions=actions[:17], continuity=[dict(index=0, candidate=False,
            result="OBSERVED_INTERNAL_ONLY", unsupportedCounts=[], adaptiveStartReady=True,
            rapidSupersession=dict(seekDispatchObserved=True), actionStart=0, actionEnd=17)])
        report.update(actions=actions[17:],previouslyObservedContinuity=[0])
        result=screen.audit(report, prior=[prior])
        self.assertEqual(60,result["switches"]["verified"])
        self.assertEqual({0:100},result["resume"]["priorRoundsByRun"])
        self.assertFalse(result["gates"]["advancingWindows"])
        self.assertFalse(result["gates"]["allRounds"])
        prior["continuity"][0]["actionEnd"]=16
        self.assertFalse(screen.audit(report,prior=[prior])["resume"]["priorRoundsByRun"])
        first=actions[0]
        first["uiVisibilityDurationMs"]["BUFFERING_RING"]=30
        window=first["motionEvidence"]["eglWindowEvidence"]["windows"][0]
        window["maxAdvancingGapUs"]=180000
        measured=screen.audit(dict(actions=actions))["switches"]
        self.assertEqual(76,measured["verified"])
        self.assertEqual(180,measured["rows"][0]["peakObservedGapMs"])
        self.assertEqual({"BUFFERING_RING":30},measured["rows"][0]["waitMs"])
        self.assertIn("VIDEO_GAP_OVER_100_MS",measured["rows"][0]["issues"])
        self.assertIn("VISIBLE_WAIT",measured["rows"][0]["issues"])
        window["maxAdvancingGapUs"]=4
        first["uiVisibilityDurationMs"]["BUFFERING_RING"]=0
        def passed(rows):
            return screen.audit(dict(actions=rows))["gates"]["advancingWindows"]
        self.assertTrue(passed(actions))
        window=actions[1]["motionEvidence"]["eglWindowEvidence"]["windows"][0]
        for k,v in (("expectedSource",99),("secondPtsUs",100),("retainedSwitchGapUs",5),("preCommandSwapUs",1),("retained",False),("previousPtsUs",100)):
            saved=window.copy()
            window[k]=v
            self.assertFalse(passed(actions))
            window.clear()
            window.update(saved)
        self.assertFalse(passed(actions[1:]))
        self.assertFalse(passed(actions+actions[-1:]))
        actions[0]["uiVisibilityDurationMs"]["BUFFERING_RING"]=1
        self.assertFalse(passed(actions))
        actions[0]["uiVisibilityDurationMs"].clear()
        self.assertFalse(passed(actions))
        actions[0]["uiVisibilityDurationMs"] = dict.fromkeys(screen.WAIT_ROLES, 0)
        self.assertTrue(passed(actions))
        actions[1]["motionEvidence"]["eglWindowEvidence"]["windows"][0]["maxAdvancingGapUs"]=100001
        self.assertFalse(passed(actions))

    def test_short_continuity_checks_both_rounds_without_crediting_rendition(self):
        actions = switch_actions(2)
        for action in actions:
            action.update(videoBefore="CLEAR", videoAfter="CLEAR")
        rapid = dict(admitted=True, seekIssued=True, seekDispatchObserved=True, compositionPreparationObserved=True,
                     videoProtection="CLEAR", seekTargetMs=2000, firstPositionMs=2000, lastPositionMs=2100,
                     firstElapsedMs=10, lastElapsedMs=110, renderedDelta=3)
        boundary = len(list(screen.changes(0)))
        rounds = [dict(index=i, candidate=bool(i), result="OBSERVED_INTERNAL_ONLY", unsupportedCounts=[],
                       videoProtection="CLEAR", adaptiveStartReady=True, rapidSupersession=dict(rapid),
                       actionStart=start, actionEnd=end)
                  for i, (start, end) in enumerate(((0, boundary), (boundary, len(actions))))]
        report = dict(campaignMode="QUALIFICATION", resumeScope=dict(videoProtection="CLEAR"), actions=actions,
                      continuity=rounds, adaptiveCanvasSelection=canvas_fixture())
        for focused in (False, True):
            with self.subTest(focused=focused):
                data = dict(report, focusedFollowUp=focused)
                result = screen.audit(data)
                self.assertEqual(29, result["switches"]["planned"])
                self.assertTrue(result["gates"]["advancingWindows"])
                self.assertTrue(result["gates"]["allRounds"])
                self.assertFalse(result["gates"]["quality"])
                self.assertFalse(result["gates"]["fullCurrentCampaign"])
                self.assertFalse(screen.audit(dict(data, continuity=rounds[:1]))["gates"]["allRounds"])
                self.assertFalse(screen.audit(dict(data, continuity=rounds + rounds[1:]))["gates"]["allRounds"])
                no_seek = dict(rounds[1], rapidSupersession=dict(rapid, seekDispatchObserved=False))
                self.assertFalse(screen.audit(dict(data, continuity=[rounds[0], no_seek]))["gates"]["allRounds"])
                no_frame = dict(actions[-1], motionEvidence={})
                bad = screen.audit(dict(data, actions=actions[:-1] + [no_frame]))
                self.assertFalse(bad["gates"]["allRounds"])
                self.assertEqual([True, False], [row["internalProofVerified"] for row in bad["switches"]["rounds"]])

    def test_loaded_track_must_reopen_on_both_simulated_canvases(self):
        from itertools import product
        rows=[dict(orientation=o,turn=t,scale=s,x=x,y=y,restored=True,inside=True,errorXPx=-.1,errorYPx=.2)
              for o,s,t,y,x in product(("PORTRAIT","LANDSCAPE"),(.5,1,1.5),(0,90),(0,.5,1),(0,.5,1))]
        report=dict(referenceCanvases=dict(scope="SIMULATED_CANVAS_AND_LAYOUT_RESTORE",
                                           shortPx=600,longPx=1280,positions=rows))
        self.assertTrue(screen.restored_canvases_complete(report))
        rows[-1]["errorXPx"]=1.01
        self.assertFalse(screen.restored_canvases_complete(report))
        rows[-1]=rows[0]
        self.assertFalse(screen.restored_canvases_complete(report))

    def test_quality_requires_confirmed_restoration(self):
        row=dict(sourceHeight=1080, requestedHeight=540, feedCount=4, result="READY", restored=True)
        self.assertTrue(screen.quality_complete(dict(exactRenditionTransition=row)))
        for key, value in (("restored",False),("feedCount",1),("result","INAPPLICABLE_NO_EXACT_1080_TO_540"),
                           ("requestedHeight",720),("sourceHeight",1440)):
            self.assertFalse(screen.quality_complete(dict(exactRenditionTransition=dict(row,**{key:value}))))

    def test_adaptive_canvas_requires_actual_heights_and_retirement(self):
        proof=canvas_fixture()
        rows=proof["actions"]
        self.assertTrue(screen.adaptive_canvas_complete(proof))
        for i,k,v in [(0,"activeSourceHeights",[1080,1080]),(1,"decodedSources",2),(7,"codedWidth",-1),
                      (9,"graphAndOutputsRetained",False)]:
            saved=rows[i][k]
            rows[i][k]=v
            self.assertFalse(screen.adaptive_canvas_complete(proof))
            rows[i][k]=saved

    def test_geometry_requires_exact_product_and_lock(self):
        from itertools import product
        rows=[dict(x=x,y=y,scale=s,turn=t,inside=True,edgeReached=True,result="GEOMETRY_PASS")
              for x,y,s,t in product((0,.5,1),(0,.5,1),(.5,1,1.5),(0,45,90,180))]
        data=dict(result="PASS_INTERNAL_GEOMETRY",lockPreserved=True,snapshotRoundTrip=True,positions=rows)
        self.assertTrue(screen.geometry_complete(data))
        self.assertFalse(screen.geometry_complete(dict(data,lockPreserved=False)))
        rows[-1]=rows[0]
        self.assertFalse(screen.geometry_complete(data))

    def test_publication_must_be_independent_and_for_exact_run(self):
        data = fixture()
        data.update(run=12, sourceSha="a"*40, apkSha256="b"*64,
                    terminalArchiveReceipt=dict(run=13, sourceSha="a"*40, apkSha256="b"*64, archiveSha256="c"*64,
            terminalReceiptSaved=True,
            checkpointSaved=True, zipPublished=True, withinBudget=True, archiveReadbackVerified=True,
            elapsedThroughZipPublicationMs=1199999))
        def passes(digest="c"*64):
            return screen.audit(data,archive_sha256=digest)["gates"]["publication"]
        self.assertFalse(passes())
        data["terminalArchiveReceipt"]["run"] = 12
        self.assertTrue(passes())
        self.assertFalse(passes(None))
        self.assertFalse(passes("d"*64))
        data["terminalArchiveReceipt"]["sourceSha"] = "e"*40
        self.assertFalse(passes())
        data["terminalArchiveReceipt"]["sourceSha"] = "a"*40
        data["terminalArchiveReceipt"]["elapsedThroughZipPublicationMs"] = 1200001
        self.assertFalse(passes())

    def test_read_only_summary_in_archive_and_exploratory_tail(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "benchmark.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("summary.json", json.dumps(fixture()))
                archive.writestr("ignored.log", "not valid JSON")
            self.assertEqual(fixture(), screen.read(path))
        self.assertTrue(screen.intervals([1, 4])["exploratory"])
        self.assertEqual(19, screen.intervals(range(1, 21))["p95"])

class CameraLatencies(unittest.TestCase):
    def test_only_measured_group_hits_establish_preparation(self):
        trace = dict(id=10,requestedSources=["main"],hasMovingRequestedEglEdge=True,
                     firstMovingRequestedAtlasEglMs=90,firstMovingFrameByFeed={"main":{"tapToEglMs":105,
                         "programmePtsUs":123,"atlasGeneration":3}},firstMovingAtlasGeneration=3,
                     firstMovingCodecEpoch=1,firstMovingCodecPtsUs=123,qualifiedEglFrames=2,
                     eglMotionEvidence="MATCHED_ATLAS_MOTION",
                     warmedMetadataConsumption=dict(fragments=1),longestObservedEglGapWithinInteractionMs=101)
        action = dict(action="A22_CONTINUITY_0_TO_1",result="READY",before=dict(feedCount=4),
                      after=dict(feedCount=1,latestFeedSelection=trace))
        def groups():
            return screen.latency_groups(dict(actions=[action,action]))["groups"]
        unknown = groups()["CHANGE_4_TO_1_UNKNOWN"]
        self.assertEqual(1,unknown["appearance"]["missing"])
        self.assertEqual(105,unknown["appearance"]["median"])
        self.assertEqual(1,unknown["over100ms"])
        trace["firstMovingAtlasGeneration"]=4
        self.assertEqual(0,groups()["CHANGE_4_TO_1_UNKNOWN"]["appearance"]["n"])
        trace["cameraPreparation"] = [dict(outcome="READY",retainedCacheHit=True)]
        self.assertEqual(500,groups()["CHANGE_4_TO_1_EXACT_CACHE_HIT"]["appearanceTargetMs"])
        trace["cameraPreparation"].insert(0,dict(outcome="BOUNDARY_MOVED"))
        self.assertEqual(1,groups()["CHANGE_4_TO_1_HIT_AFTER_RETRY"]["missedBoundaries"])

    def test_startup_probe_cannot_count_as_a_ready_at_tap_cache_hit(self):
        trace = dict(id=10,cameraStartupPreparation=[dict(outcome="BOUNDARY_MOVED", elapsedUs=800000),
                                                      dict(outcome="READY", elapsedUs=300000)],
                     cameraPreparation=[dict(outcome="READY", retainedCacheHit=True, elapsedUs=20000)])
        action = dict(action="A22_CONTINUITY_0_TO_4",result="READY",before=dict(feedCount=1),
                      after=dict(feedCount=4,latestFeedSelection=trace))
        row = screen.latency_groups(dict(actions=[action]))["groups"]["CHANGE_1_TO_4_HIT_AFTER_PROBE"]
        self.assertEqual(2000,row["appearanceTargetMs"])
        self.assertEqual(1,row["startupMissedBoundaries"])
        self.assertEqual(1100,row["startupProbeMs"]["median"])
        self.assertEqual(20,row["handoffPreparationMs"]["median"])
        trace["cameraPreparation"][0].update(group=12,beginFromIntentUs=1100000)
        trace.update(tapMonotonicNs=555,actionStages=dict(action=10,startMonotonicNs=555,
                     spans=[dict(stage="CODEC",result="COMPLETE",beginNs=1500000000,endNs=2000000000)]))
        trace["cameraQueue"]=dict(group=12,armedFromTapNs=1200000000,claimFromTapNs=1500000000,
                                  openedFromTapNs=1600000000,submittedFromTapNs=1900000000)
        def queued():
            return screen.latency_groups(dict(actions=[action]))["groups"]["CHANGE_1_TO_4_HIT_AFTER_PROBE"]
        self.assertEqual(300,queued()["queueArmToClaimMs"]["median"])
        trace["cameraQueue"]["group"]=11
        self.assertEqual(1,queued()["invalidQueueReceipts"])

    def test_failed_change_still_belongs_to_requested_feed_count(self):
        report = dict(actions=[dict(action="A22_CONTINUITY_2_TO_8",result="FAILED",
                                  before={"feedCount":4},after={"feedCount":4})])
        row = screen.latency_groups(report)["groups"]["CHANGE_4_TO_8_UNKNOWN"]
        self.assertEqual(1,row["missingMotion"])
        self.assertEqual(0,row["appearance"]["n"])
        self.assertEqual(2500,row["appearanceTargetMs"])
