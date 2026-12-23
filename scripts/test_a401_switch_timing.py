import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from scripts.a401_switch_timing import analyze, next_cut_ms, summaries, runtime_evidence


class A401SwitchTimingTest(unittest.TestCase):
    def test_mixed_replays_are_scored_separately_but_conflicting_runs_fail(self):
        from scripts.a401_switch_timing import analyze_exports
        one = dict(kind="A4_01_SWITCHING", sourceSha="a" * 40, run=1, device="fixture",
                   playbackSpeed=1, contentId=10, switches=[], plannedSwitches=0)
        two = dict(one, run=2, contentId=20)
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "mixed.zip"
            def package(second):
                with zipfile.ZipFile(path, "w") as archive:
                    archive.writestr("first-a401-summary.json", json.dumps(one))
                    archive.writestr("second-a401-summary.json", json.dumps(second))

            package(two)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                analyze_exports([path])
            self.assertIn("Matched group 1 of 2 content 10 runs [1]", out.getvalue())
            self.assertIn("Matched group 2 of 2 content 20 runs [2]", out.getvalue())
            with self.assertRaisesRegex(ValueError, "different contentId"):
                analyze([one, two])
            package(dict(two, run=1))
            with self.assertRaisesRegex(ValueError, "Conflicting summaries"):
                analyze_exports([path])

    def test_prepared_picker_probe_requires_an_independent_exact_cut_and_motion(self):
        from scripts.a401_switch_timing import prepared_picker_observation
        cut = dict(state="VERIFIED_CUT", cutWaitMs=490)
        row = dict(traceId=21, operation="ADD", verdict="WITHIN_INTERNAL_LIMIT",
                   handlerToMovingLayoutSubmissionMs=499, observedVideoDecoders=1,
                   allRequestedFramesVerified=True, eglMotionEvidence="MATCHED_ATLAS_MOTION",
                   switchTiming=dict(verifiedReadinessAtActivation=cut))
        report = dict(switches=[], preparedPickerProbe=dict(measurement=row))
        score = prepared_picker_observation(report)
        self.assertEqual("WITHIN_SUBMISSION_LIMIT", score["outcome"])
        self.assertEqual("UNVERIFIED", score["physicalAcceptance"])
        row["handlerToMovingLayoutSubmissionMs"] = 501
        self.assertEqual("OVER_LIMIT", prepared_picker_observation(report)["outcome"])
        report["switches"] = [dict(traceId=21)]
        self.assertEqual("UNVERIFIED", prepared_picker_observation(report)["outcome"])
        report["switches"] = []
        cut["state"] = "ALL_INPUTS_RESIDENT"
        self.assertEqual("NO_PROVED_CUT_AT_APPLY", prepared_picker_observation(report)["outcome"])
        report["preparedPickerProbe"] = dict(status="WITHIN_SUBMISSION_LIMIT")
        self.assertEqual("UNVERIFIED", prepared_picker_observation(report)["outcome"])

    def test_revised_screen_counts_separate_from_legacy_and_physical_results(self):
        from scripts.a401_switch_timing import intent_class, legacy_intent_class, revised_submission_counts, revised_cohorts
        policy = "A4_01_READINESS_V1"
        scope = "EGL_SUBMISSION_NOT_PRESENTATION"
        timing = dict(policy=policy, scope=scope, readiness="CACHED", limitMs=2500,
                      submissionMs=1830, outcome="WITHIN_SUBMISSION_LIMIT")
        row = dict(traceId=1, operation="ADD", verdict="SLOW", handlerToMovingLayoutSubmissionMs=1830,
                   releaseTiming=timing, allRequestedFramesVerified=True, observedVideoDecoders=1,
                   eglMotionEvidence="MATCHED_ATLAS_MOTION",
                   switchTiming=dict(pickerAllReadyBeforeApply=True, pickerPromoted=True, pickerFragmentBeforeApply=True,
                       atIntent=dict(incomingCount=1, incomingAlreadyInstalled=0, requestedMissingFromAtlas=1),
                       verifiedReadinessAtActivation=dict(state="ALL_INPUTS_RESIDENT")))
        report = dict(plannedSwitches=2, switches=[row])
        self.assertIsNone(revised_submission_counts(report))
        report["releaseTiming"] = dict(policy=policy, scope=scope, planned=2, attempted=1, notRun=1,
                                      outcomes={"WITHIN_SUBMISSION_LIMIT": 1}, physicalAcceptance="UNVERIFIED")
        self.assertEqual(1, revised_submission_counts(report)["verified"])
        key, cohort = next(iter(revised_cohorts(report).items()))
        timing["limitMs"] = 4500
        with self.assertRaisesRegex(ValueError, "activation receipt"):
            revised_submission_counts(report)
        timing["limitMs"] = 2500
        evidence = row["switchTiming"].pop("verifiedReadinessAtActivation")
        with self.assertRaisesRegex(ValueError, "activation receipt"):
            revised_submission_counts(report)
        row["switchTiming"]["verifiedReadinessAtActivation"] = evidence
        self.assertEqual(("CACHED", 2500), key[-2:])
        self.assertEqual([1830], cohort["times"])
        self.assertEqual(1, cohort["within"])
        self.assertEqual("ALL_INPUTS_RESIDENT", intent_class(row))
        self.assertEqual("ALL_READY", legacy_intent_class(row))
        row["eglMotionEvidence"] = "UNVERIFIED"
        self.assertEqual(0, revised_submission_counts(report)["verified"])
        self.assertEqual(0, next(iter(revised_cohorts(report).values()))["within"])
        timing["readiness"] = "UNVERIFIED"
        self.assertEqual("UNKNOWN", intent_class(row))
        with self.assertRaises(ValueError):
            revised_submission_counts(report)

    def test_avc_credit_requires_one_matching_owner_and_consistent_clocks(self):
        from scripts.a401_switch_timing import verified_internal_hits, submission_route
        proof = dict(scope="AVC_MATCHED_EGL_SWAPS", generation=7, latestProgrammeUs=8000,
                     sources=["channel-1", "channel-2"], firstMs=95, confirmedMs=115, textureMs=120)
        owner = "generation=7 owned=1 running=1 interruptedOrFailed=0 releaseFailures=0"
        row = dict(traceId=1, operation="REMOVE", targetFeeds=2, requestedChannelIds=[1,2],
                   internalLimitMs=100, handlerToMovingLayoutSubmissionMs=100,
                   handlerToAvcTextureUpdateMs=125, verdict="WITHIN_INTERNAL_LIMIT",
                   allRequestedFramesVerified=True, avcMotion=proof, frameEvidenceScope=proof["scope"],
                   avcPhase="SINGLE_ACTIVE", avcCodecOwnership=owner, observedVideoDecoders=1)
        def hits(**changes):
            return verified_internal_hits(dict(plannedSwitches=1, switches=[dict(row, **changes)]))
        self.assertEqual(1, hits())
        self.assertEqual("AVC", submission_route(row))
        self.assertEqual("UNKNOWN", submission_route(dict(row, avcCodecOwnership=None)))
        with_history = (owner + " terminalGeneration=6 inputAcquired=51 inputQueued=51"
                        " outputAcquired=51 outputReturned=51 unmatchedOutput=0"
                        " terminalInterruptedOrFailed=false terminalReleased=true")
        self.assertEqual(1, hits(avcCodecOwnership=with_history))
        for invalid in (with_history.replace("Generation=6", "Generation=7"),
                        with_history.replace("Generation=6", "Generation=8"),
                        with_history.replace("terminalReleased=true", "terminalReleased=false"),
                        with_history.replace("owned=1", "owned=2"), with_history + " running=1"):
            self.assertEqual(0, hits(avcCodecOwnership=invalid))
        for count in range(1, 10):
            channels = list(range(1, count + 1))
            candidate = dict(proof, sources=[f"channel-{i}" for i in channels])
            patch = dict(targetFeeds=count, requestedChannelIds=channels, avcMotion=candidate)
            with self.subTest(count=count):
                self.assertEqual(int(2 <= count <= 8), hits(**patch))
        single = dict(row, targetFeeds=1, requestedChannelIds=[1], avcGeneration=7,
                      switchTiming=dict(projectionCommit=dict(generation=7, visible=1)),
                      avcMotion=dict(proof, sources=["channel-1"], retainedProjection=True))
        self.assertEqual(1, hits(**single))
        for change in (dict(operation="ADD"), dict(operation=None), dict(avcGeneration=6),
                       dict(switchTiming=dict(projectionCommit=dict(generation=8, visible=1))),
                       dict(switchTiming=dict(projectionCommit=dict(generation=7, visible=2))),
                       dict(targetFeeds=True), dict(avcMotion=dict(single["avcMotion"], retainedProjection=1))):
            with self.subTest(change=change):
                self.assertEqual(0, hits(**dict(single, **change)))
        self.assertEqual(1, hits(avcDescriptors=1, parkedAvcPlayers=0, localPlayers=1))
        self.assertEqual(1, hits(avcDescriptors=0, parkedAvcPlayers=1, localPlayers=2))
        self.assertEqual(0, hits(avcDescriptors=1, parkedAvcPlayers=1, localPlayers=2))
        self.assertEqual(0, hits(avcDescriptors=1, parkedAvcPlayers=0, localPlayers=2))
        for change in (dict(avcPhase="OVERLAP"), dict(observedVideoDecoders=2),
                       dict(avcMotion=dict(proof, generation=8)), dict(requestedChannelIds=[1,3]),
                       dict(avcMotion=dict(proof, confirmedMs=95)), dict(avcMotion=dict(proof, textureMs=114)),
                       dict(avcCodecOwnership=None), dict(eglMotionEvidence="MATCHED_ATLAS_MOTION"),
                       dict(handlerToAvcTextureUpdateMs=124),
                       dict(handlerToMovingLayoutSubmissionMs=101, handlerToAvcTextureUpdateMs=126)):
            with self.subTest(change=change):
                self.assertEqual(0, hits(**change))

        manual = dict(input=dict(source="TILE_HANDLER", handlerNs=5000000), tapMonotonicNs=10000000,
                      requestedSources=proof["sources"], outcome="MOVING_REQUESTED_AVC",
                      hasMovingRequestedEglEdge=False, avcMotion=proof)
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"report.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("one.log.txt", "\n".join("SELECTION_RESULT "+json.dumps(edit)
                    for edit in (manual, dict(manual, outcome="SUPERSEDED"))))
            counts, times = runtime_evidence(path)
        self.assertEqual([100], times["manual_AVC_TILE_HANDLER_handler"])
        self.assertEqual(1, counts["manual_AVC_TILE_HANDLER_unverified"])

        retained = dict(manual, operation="REMOVE", requestedSources=["channel-1"],
                        avcMotion=single["avcMotion"], avcGeneration=7)
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"retained.zip"
            with zipfile.ZipFile(path, "w") as archive:
                edits = [retained, dict(retained, operation="ADD", tapMonotonicNs=11000000),
                         dict(retained, avcGeneration=8, tapMonotonicNs=12000000)]
                archive.writestr("one.log.txt", "\n".join("SELECTION_RESULT "+json.dumps(edit) for edit in edits))
            counts, times = runtime_evidence(path)
        self.assertEqual([100], times["manual_AVC_TILE_HANDLER_handler"])
        self.assertEqual(2, counts["manual_AVC_TILE_HANDLER_unverified"])

    def test_avc_quality_evidence_separates_prepared_and_swapped_rows(self):
        prefix = "12-21 10:24:48.630 1 1 I GrandVisorSingleDecoder: "
        entries = [prefix+"AVC_WINDOW positionUs=0 requested=P1080,P540 selected=1080,540",
                   prefix+"AVC_WINDOW positionUs=2000000 requested=P1080,P1080 selected=1080,1080",
                   prefix+"AVC_SWAP positionUs=40000 heights=1080,540",
                   prefix+"AVC_SWAP positionUs=80000 heights=1080,0"]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"report.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("one.log.txt", "two.log.txt"):
                    archive.writestr(name, "\n".join(entries))
            counts, _ = runtime_evidence(path)
        self.assertEqual(1, counts["avcWindowHeights_1080,1080"])
        self.assertEqual(0, counts["avcSwapHeights_1080,1080"])
        self.assertEqual(1, counts["avcSwapHeights_1080,540"])
        self.assertEqual(1, counts["avcSwapInvalid"])

    def test_avc_overlap_does_not_count_as_steady_playback(self):
        prefix = "12-21 10:24:48.630 1 1 I GrandVisorSingleDecoder: AVC_OWNER state="
        entries = [prefix+"OVERLAP submitted=0 late=0", prefix+"HANDOFF submitted=4 late=2",
                   prefix+"ROLLBACK reason=IllegalStateException submitted=4 late=2",
                   prefix+"RETIRED submitted=6 late=3"]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"report.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("one.log.txt", "two.log.txt"):
                    archive.writestr(name, "\n".join(entries))
            counts, _ = runtime_evidence(path)
        self.assertEqual(0, counts["avcOwner_SINGLE_ACTIVE"])
        self.assertEqual(1, counts["avcFailure_IllegalStateException"])
        self.assertEqual(6, counts["avcRows_submitted"])
        self.assertEqual(3, counts["avcRows_late"])

    def test_inventory_separates_geometry_from_measured_windows(self):
        prefix = "12-21 10:24:48.630 1 1 I PitwallPlayback: event=avcTrackInventory result=GEOMETRY_ONLY"
        entries = [prefix, prefix+" sync=TIMESTAMPS_ONLY durationUs=500000 framesPerLane=25 groupYuvBytes=160000 avcHls=ALIGNED",
                   prefix+" sync=TIMESTAMPS_ONLY durationUs=500000 framesPerLane=0 groupYuvBytes=1",
                   "12-21 10:24:48.630 1 1 I GrandVisorSingleDecoder: CAMERA_METADATA_PLAN workers=3 capacity=6",
                   "12-21 10:24:48.631 1 1 I GrandVisorSingleDecoder: CAMERA_METADATA_RESIZE from=3 to=2"]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"report.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("a.log.txt", "b.log.txt"):
                    archive.writestr(name, "\n".join(entries))
            counts, times = runtime_evidence(path)
        self.assertEqual(3, counts["avcInventory_GEOMETRY_ONLY"])
        self.assertEqual(2, counts["avcHls_NOT_RECORDED"])
        self.assertEqual(1, counts["avcHls_ALIGNED"])
        self.assertEqual(160000, counts["avcPeakGroupYuvBytes"])
        for k in ("avcSync_INVALID", "avcSync_NOT_RECORDED", "avcPeriodUs_20000",
                  "metadataCapacity_6", "metadataResize_3_to_2"):
            self.assertEqual(1, counts[k], k)
        self.assertEqual([500], times["avcKeyframeInterval"])

    def test_settlement_uses_observation_bound_and_separates_interrupted_edits(self):
        from scripts.a401_switch_timing import revised_settlements
        row = dict(targetFeeds=1, retirementCheck="SETTLE", singleSourceObserved=True,
                   handlerToSingleVideoRetirementMs=1200, handlerToSingleObservationUpperBoundMs=2500)
        outcomes = revised_settlements([row, dict(row, handlerToSingleObservationUpperBoundMs=2501),
            dict(row, handlerToSingleObservationUpperBoundMs=None), dict(row, singleSourceObserved=False),
            dict(row, retirementCheck="INTERMEDIATE", retirementOutcome="SUPERSEDED_STILL_INSTALLED")])
        self.assertEqual(dict(within=1, over=1, unverified=2, superseded=1), outcomes)

    def test_edit_budget_uses_unions_separate_clocks_and_actual_deadline(self):
        from scripts.a401_switch_timing import measured_edit_budget
        timing = dict(dropped=0, arms=[dict(group=9, atMs=200)],
                      groups=[dict(group=9, readyMs=150)],
                      reads=[dict(role="INIT",beginMs=10,endMs=110),
                             dict(role="MASTER",beginMs=20,endMs=40),
                             dict(role="VIDEO",beginMs=60,endMs=190),
                             dict(role="VIDEO",source="CACHE")])
        row = dict(operation="ADD",allRequestedFramesVerified=True,switchTiming=timing,
                   internalLimitMs=300, handlerToArmMs=220,handlerToMovingLayoutSubmissionMs=500)
        result = measured_edit_budget(row)
        self.assertEqual(("AFTER_ARM",50,100,90,50,10,280), tuple(result[k] for k in (
            "phase","readyToArmMs","prerequisiteReadMs","videoReadMs","overlapMs",
            "traceToReadyOutsideReadsMs","armToMotionMs")))
        self.assertEqual("BEFORE_ARM", measured_edit_budget(dict(row,internalLimitMs=200))["phase"])
        prepared = dict(timing, pickerAllReadyBeforeApply=True, pickerPromoted=True, pickerFragmentBeforeApply=True)
        self.assertEqual("WITHIN", measured_edit_budget(dict(row, internalLimitMs=500, switchTiming=prepared))["phase"])
        self.assertEqual("AFTER_ARM", measured_edit_budget(dict(row, internalLimitMs=500))["phase"])
        revised = dict(row, releaseTiming=dict(policy="A4_01_READINESS_V1"))
        self.assertEqual("READINESS_UNVERIFIED", measured_edit_budget(revised)["phase"])
        receipt = dict(timing, verifiedReadinessAtActivation=dict(state="VERIFIED_CUT", cutWaitMs=500))
        revised["switchTiming"] = receipt
        self.assertEqual("WITHIN", measured_edit_budget(revised)["phase"])
        self.assertEqual("AFTER_ARM", measured_edit_budget(dict(revised,handlerToMovingLayoutSubmissionMs=501))["phase"])
        self.assertIsNone(measured_edit_budget(dict(row,allRequestedFramesVerified=False)))
        for update in (dict(dropped=1),dict(groups=[]),dict(groups=timing["groups"]*2),
                       dict(reads=[dict(role="VIDEO",endMs=2)])):
            self.assertIsNone(measured_edit_budget(dict(row,switchTiming=dict(timing,**update))))

    def test_measure_only_completed_same_group_and_same_edit(self):
        from scripts.a401_switch_timing import observed_preparation
        f = dict(group=446, atMs=2450, forecastMs=5700)
        g = dict(group=447, readyMs=3800, fetchWallMs=1127)
        def observe(*groups, dropped=0):
            return next(observed_preparation([dict(switchTiming=dict(
                forecasts=[f], groups=groups, dropped=dropped))]))
        self.assertEqual("NO_MATCHING_COMPLETION", observe(g)["status"])
        same = dict(g, group=446)
        self.assertEqual("AMBIGUOUS", observe(same, same)["status"])
        self.assertEqual("AMBIGUOUS", observe(same, dropped=1)["status"])
        self.assertEqual("NO_MATCHING_COMPLETION", observe(dict(same, readyMs=10))["status"])
        self.assertEqual(1350, observe(same)["decisionToReadyMs"])


    def test_corrected_credit_requires_unique_verified_motion_and_respects_deadlines(self):
        from scripts.a401_switch_timing import verified_internal_hits
        row = dict(traceId=1, operation="ADD", priorChannelIds=[1,2,3], targetFeeds=4,
                   internalLimitMs=2000, handlerToMovingLayoutSubmissionMs=1499,
                   verdict="WITHIN_INTERNAL_LIMIT", allRequestedFramesVerified=True,
                   eglMotionEvidence="MATCHED_ATLAS_MOTION")
        def hits(*items):
            return verified_internal_hits(dict(plannedSwitches=2, switches=items))
        self.assertEqual(1, hits(row))
        self.assertEqual(0, hits(row, row))
        for change in [dict(traceId=True), dict(allRequestedFramesVerified=None), dict(reason="ACTION_FAILED"),
                       dict(eglMotionEvidence="UNKNOWN"), dict(handlerToMovingLayoutSubmissionMs=1500),
                       dict(internalLimitMs=float("nan")), dict(handlerToMovingLayoutSubmissionMs=-1)]:
            self.assertEqual(0, hits(dict(row, **change)))
        reveal = dict(row, activationEvidence="INSTALLED", handlerToMovingLayoutSubmissionMs=100)
        self.assertEqual(1, hits(reveal))
        self.assertEqual(0, hits(dict(row, activationEvidence="INSTALL_NOT_VERIFIED")))
        self.assertEqual(0, hits(dict(row, switchTiming=dict(atIntent=dict(
            incomingCount=1, incomingAlreadyInstalled=1, requestedMissingFromAtlas=0)))))
        self.assertEqual(0, hits(dict(reveal, handlerToMovingLayoutSubmissionMs=101)))
        flags = dict(pickerPromoted=True, pickerAllReadyBeforeApply=True, pickerFragmentBeforeApply=True)
        prepared = dict(row, switchTiming=flags, internalLimitMs=500, handlerToMovingLayoutSubmissionMs=500)
        self.assertEqual(1, hits(prepared))
        for key in flags:
            self.assertEqual(0, hits(dict(prepared, switchTiming=dict(flags, **{key: 1}))))
        self.assertEqual(0, hits(dict(prepared, operation="REPLACE")))
        self.assertEqual(0, hits(dict(prepared, activationEvidence="INSTALLED")))
        self.assertEqual(0, hits(dict(prepared, internalLimitMs=1500, handlerToMovingLayoutSubmissionMs=501)))
        self.assertEqual(0, hits(dict(prepared, switchTiming=dict(
            avcPickerStoredBeforeApply=dict(height=720, startUs=0)))))
        with self.assertRaises(ValueError):
            hits(row, row, row)

    def test_activation_budget_requires_motion_and_ordered_timestamps(self):
        from scripts.a401_switch_timing import activation_budget
        row = dict(operation="ADD", verdict="WITHIN_INTERNAL_LIMIT", allRequestedFramesVerified=True,
                   eglMotionEvidence="MATCHED_ATLAS_MOTION",
                   handlerToMovingLayoutSubmissionMs=700, handlerToArmMs=500)
        self.assertEqual("OVER_AFTER_ARM", activation_budget(row))
        for arm, result in [(501,"OVER_BEFORE_ARM"), (701,"MISSING_ARM"), (False,"MISSING_ARM")]:
            self.assertEqual(result, activation_budget(dict(row, handlerToArmMs=arm)))
        self.assertEqual("FAILED", activation_budget(dict(row, failureReason="TIMEOUT")))
        self.assertEqual("UNKNOWN", activation_budget(dict(row, allRequestedFramesVerified=False)))
        self.assertEqual("UNKNOWN", activation_budget(dict(row, eglMotionEvidence=None)))
        self.assertEqual("WITHIN_500", activation_budget(dict(row, handlerToMovingLayoutSubmissionMs=500)))

    def test_picker_opportunity_is_independent_of_eventual_consumption(self):
        from scripts.a401_switch_timing import intent_cohorts, intent_class
        row = dict(operation="ADD", priorChannelIds=[1],targetFeeds=2, verdict="WITHIN_INTERNAL_LIMIT",
                   handlerToMovingLayoutSubmissionMs=500, allRequestedFramesVerified=True,
                   eglMotionEvidence="MATCHED_ATLAS_MOTION",
                   switchTiming=dict(pickerFragmentBeforeApply=True,
                                     atIntent=dict(incomingCount=1,incomingAlreadyInstalled=0)))
        group, = intent_cohorts([row, dict(row,handlerToMovingLayoutSubmissionMs=501),
                                dict(row, failureReason="TIMEOUT"), dict(row,allRequestedFramesVerified=None)]).values()
        self.assertEqual(group,dict(attempts=4,within=1,over=1,failures=1,unverified=1,times=[500,501]))
        self.assertEqual(intent_class(row), "RESIDENT_VIDEO")
        row["switchTiming"].update(pickerFragmentBeforeApply=False,pickerInitsBeforeApply=1)
        self.assertEqual(intent_class(dict(row,videoReadPath="CACHE")), "METADATA_ONLY")
        row["switchTiming"]["atIntent"].update(incomingAlreadyInstalled=1,requestedMissingFromAtlas=0)
        self.assertEqual(intent_class(row), "INSTALLED_AT_INTENT")

    def test_readiness_uses_all_attempted_additions_and_explicit_routes(self):
        from scripts.a401_switch_timing import addition_readiness, intent_class, intent_cohorts
        flags = dict(pickerPromoted=True, pickerAllReadyBeforeApply=True, pickerFragmentBeforeApply=True)
        ready = dict(operation="ADD", targetFeeds=2, switchTiming=flags, eglMotionEvidence="MATCHED_ATLAS_MOTION")
        self.assertEqual("ALL_READY", intent_class(ready))
        self.assertEqual("INSTALLED_AT_INTENT", intent_class(dict(ready, activationEvidence="INSTALLED")))
        missing = dict(operation="ADD", preparedAtActivation="ALL_READY", reason="ACTION_FAILED")
        self.assertEqual("UNKNOWN", intent_class(missing))
        candidate = dict(operation="ADD", switchTiming=dict(pickerPromoted=False,
            pickerAllReadyBeforeApply=False, pickerFragmentBeforeApply=False,
            avcPickerStoredBeforeApply=dict(height=540, startUs=0)))
        direct = dict(operation="REMOVE", targetFeeds=1, handlerToDirectCodecCallbackMs=75,
                      verdict="WITHIN_INTERNAL_LIMIT", allRequestedFramesVerified=True,
                      handlerToMovingLayoutSubmissionMs=75)
        rows = [ready, missing, candidate, direct, dict(ready, operation="REPLACE"),
                dict(ready, switchTiming=dict(flags, pickerFragmentBeforeApply=False))]
        self.assertEqual(dict(ALL=dict(ready=1, attempts=4, unknown=2),
                              UNKNOWN=dict(ready=0, attempts=2, unknown=2),
                              ATLAS=dict(ready=1, attempts=2, unknown=0)), addition_readiness(rows))
        groups = intent_cohorts(rows)
        self.assertEqual(1, groups[("UNKNOWN","REMOVE","?->1","DIRECT","REMOVAL")]["unverified"])
        self.assertIn(("UNKNOWN","ADD","?->2","ATLAS","ALL_READY"), groups)

    def test_avc_picker_candidate_does_not_imply_promotion_or_reuse(self):
        from scripts.a401_switch_timing import avc_picker_candidate, intent_class
        timing = self.report["switches"][0]["switchTiming"]
        receipt = dict(height=720, startUs=0)
        timing.update(avcPickerStoredBeforeApply=receipt, pickerFragmentBeforeApply=False)
        row = self.report["switches"][0]
        self.assertEqual("AVC_CANDIDATE_STORED", intent_class(row))
        self.assertEqual(dict(receipt, status="STORED", bytes=None), avc_picker_candidate(row))
        receipt.update(bytes=131072)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        self.assertIn("AVC picker candidate before Apply", out.getvalue())
        self.assertIn("'bytes': 131072", out.getvalue())
        self.assertIn("reuse and readiness unverified", out.getvalue())
        self.assertIn("Fully prepared additions at Apply ALL 0/1 attempted, readiness unknown 1", out.getvalue())
        timing.update(atIntent=dict(incomingCount=1, incomingAlreadyInstalled=0))
        existing = dict(receipt, previouslyResident=True, bytes=None)
        timing["avcPickerStoredBeforeApply"] = existing
        self.assertEqual(dict(existing, status="STORED"), avc_picker_candidate(row))
        for invalid in (None, False, {}, dict(receipt, height=721), dict(receipt, startUs=-1),
                        dict(receipt, startUs=False), dict(receipt, bytes=True), dict(receipt, bytes=0),
                        dict(receipt, previouslyResident=True), dict(existing, previouslyResident=False)):
            timing["avcPickerStoredBeforeApply"] = invalid
            self.assertEqual(dict(status="INVALID"), avc_picker_candidate(row))
            self.assertEqual("UNKNOWN", intent_class(row))
        del timing["avcPickerStoredBeforeApply"]
        self.assertIsNone(avc_picker_candidate(row))
        self.assertEqual("NO_PICKER_VIDEO", intent_class(dict(row, videoReadPath="CACHE")))

    def test_per_camera_candidates_are_historical_and_match_unique_requests(self):
        from scripts.a401_switch_timing import avc_picker_candidate, intent_class, addition_readiness
        fresh = dict(channelId=21, height=1080, startUs=0, bytes=16384, previouslyResident=False, observedAgoMs=75)
        cached = dict(channelId=22, height=540, startUs=500000, bytes=None, previouslyResident=True, observedAgoMs=0)
        timing = dict(avcPickerCandidatesBeforeApply=[fresh, cached], avcPickerStoredBeforeApply=cached)
        row = dict(operation="ADD", requestedChannelIds=[10, 21, 22], switchTiming=timing)
        expected = dict(status="STORED", candidates=[dict(c, status="STORED") for c in (fresh, cached)])
        self.assertEqual(expected, avc_picker_candidate(row))
        self.assertEqual("AVC_CANDIDATE_STORED", intent_class(row))
        self.assertEqual(dict(attempts=1, ready=0, unknown=1), addition_readiness([row])["ALL"])
        for ids in ([21, 21, 22], [21, 23], [True, 21, 22]):
            self.assertEqual(dict(status="INVALID"), avc_picker_candidate(dict(row, requestedChannelIds=ids)))
        for records in (None, [], [cached, cached], [fresh], [None, cached],
                        [dict(fresh, observedAgoMs=-1), cached], [dict(fresh, observedAgoMs=True), cached],
                        [dict(fresh, channelId=False), cached], [dict(fresh, bytes=None), cached],
                        [fresh, dict(cached, bytes=1024)]):
            bad = dict(row, switchTiming=dict(timing, avcPickerCandidatesBeforeApply=records))
            self.assertEqual(dict(status="INVALID"), avc_picker_candidate(bad))
            self.assertEqual("UNKNOWN", intent_class(bad))
        edit = dict(input=dict(source="TILE_HANDLER"), tapMonotonicNs=45,
                    requestedSources=["channel-21", "channel-22"], switchTiming=timing)
        unmatched = dict(edit, tapMonotonicNs=52, requestedSources=["channel-21"])
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"picker.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("manual.log.txt", "\n".join("SELECTION_RESULT " + json.dumps(e)
                                                          for e in (edit, unmatched)))
            counts, times = runtime_evidence(path)
        self.assertEqual(1, counts["manual_TILE_HANDLER_avcPickerBeforeApply_STORED"])
        self.assertEqual(1, counts["manual_TILE_HANDLER_avcPickerBeforeApply_INVALID"])
        self.assertEqual(2, counts["manual_TILE_HANDLER_avcCandidatesObserved"])
        self.assertEqual(1, counts["manual_TILE_HANDLER_avcCandidatePreviouslyResident"])
        self.assertEqual(1, counts["manual_TILE_HANDLER_avcCandidateSizeUnknown"])
        self.assertEqual(16384, counts["manual_TILE_HANDLER_avcCandidateBytesObserved"])
        self.assertEqual([75, 0], times["manual_TILE_HANDLER_avcCandidateAge"])
        self.assertNotIn("manual_TILE_HANDLER", times)

    def test_avc_parent_timeline_matches_one_parent_and_never_implies_motion(self):
        from scripts.a401_switch_timing import avc_parent_timeline, verified_internal_hits
        sample = dict(stage="SAMPLED", parentStartUs=2000000, parentEndUs=4000000, fromIntentNs=100)
        late = dict(sample, stage="REJECTED", reason="LATE", fromIntentNs=200)
        retry = dict(sample, parentStartUs=4000000, parentEndUs=6000000, fromIntentNs=300)
        arm = dict(retry, stage="ARMED", fromIntentNs=400)
        claim = dict(retry, stage="CLAIMED", fromIntentNs=455)
        events = [sample, late, retry, arm, claim]
        network = dict(role="VIDEO", completed=True, avcParentStartUs=4000000, avcExpansion=True)
        reads = [network, dict(network, source="CACHE"), dict(network, group=0), dict(network, avcExpansion=False),
                 dict(network, completed=False), dict(network, avcParentStartUs=0)]
        row = self.report["switches"][0]
        row["switchTiming"].update(avcParents=events, reads=reads, dropped=0)
        result = avc_parent_timeline(row)
        self.assertEqual("OBSERVED", result["status"])
        missed, success = result["parents"]
        self.assertEqual("LATE", missed["reason"])
        self.assertNotIn("cacheReads", missed)
        self.assertEqual(100, success["sampleToArmNs"])
        self.assertEqual(55, success["armToClaimNs"])
        self.assertEqual((4000000, 0, "PARENT_START"),
                         (success["cutUs"], success["cutOffsetUs"], success["cutKind"]))
        self.assertEqual(1, success["networkReads"])
        self.assertEqual(1, success["cacheReads"])
        self.assertEqual(0, verified_internal_hits(self.report))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        self.assertIn("AVC parent transitions", out.getvalue())
        self.assertIn("presentation unverified", out.getvalue())

        def timeline(records, dropped=0):
            return avc_parent_timeline(dict(switchTiming=dict(avcParents=records, dropped=dropped)))
        self.assertIsNone(avc_parent_timeline({}))
        self.assertIsNone(timeline([]))
        self.assertEqual(dict(status="INCOMPLETE"), timeline(events, dropped=1))
        self.assertEqual("INCOMPLETE", timeline(events[:-1])["status"])
        refused = dict(claim, stage="REJECTED", reason="CLAIM_REFUSED")
        self.assertEqual("CLAIM_REFUSED", timeline([retry, arm, refused])["parents"][0]["reason"])
        pending = dict(retry, stage="REJECTED", reason="METADATA_PENDING")
        adoption = [retry, pending, retry, arm, claim]
        result = avc_parent_timeline(dict(switchTiming=dict(avcParents=adoption, reads=reads, dropped=0)))
        self.assertEqual("OBSERVED", result["status"])
        self.assertNotIn("cacheReads", result["parents"][0])
        self.assertEqual(1, result["parents"][1]["cacheReads"])
        self.assertEqual(dict(status="INVALID"), timeline([retry, pending] + adoption))
        self.assertEqual(dict(status="INVALID"), timeline([retry, pending, dict(retry, parentEndUs=6000001)]))
        for bad in (None, events * 5, [retry, claim], [retry, refused], [retry, arm, claim, claim],
                    [sample, late, sample], [retry, arm, dict(claim, parentEndUs=7000000)],
                    [retry, dict(arm, fromIntentNs=299)], [dict(sample, parentStartUs=True)],
                    [dict(sample, fromIntentNs=-1)], [sample, dict(late, reason="OTHER")]):
            self.assertEqual(dict(status="INVALID"), timeline(bad))

        edit = dict(input=dict(source="TILE_HANDLER"), tapMonotonicNs=42, switchTiming=row["switchTiming"])
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"timeline.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("first.log.txt", "second.log.txt"):
                    archive.writestr(name, "SELECTION_RESULT " + json.dumps(edit))
            counts, times = runtime_evidence(path)
        prefix = "manual_TILE_HANDLER_avcParents_"
        self.assertEqual(1, counts[prefix+"outcome_LATE"])
        self.assertEqual(1, counts[prefix+"outcome_CLAIMED"])
        self.assertEqual(1, counts[prefix+"claimed_PARENT_START"])
        self.assertEqual([455/1e6], times[prefix+"claimedFromIntent"])
        self.assertNotIn("manual_TILE_HANDLER", times)

    def test_avc_internal_cut_requires_exact_arm_and_terminal_position(self):
        from scripts.a401_switch_timing import avc_parent_timeline
        sample = dict(stage="SAMPLED", parentStartUs=4000000, parentEndUs=6000000,
                      cutUs=4000000, fromIntentNs=100)
        arm = dict(sample, stage="ARMED", cutUs=4500000, fromIntentNs=200)
        claim = dict(arm, stage="CLAIMED", fromIntentNs=355)
        refuse = dict(claim, stage="REJECTED", reason="CLAIM_REFUSED")

        def parse(*events):
            return avc_parent_timeline(dict(switchTiming=dict(avcParents=list(events), dropped=0)))

        for terminal in (claim, refuse):
            result = parse(sample, arm, terminal)
            self.assertEqual("OBSERVED", result["status"])
            parent, = result["parents"]
            self.assertEqual((4000000, 6000000, 4500000, 500000, "INTERNAL"),
                             tuple(parent[k] for k in ("parentStartUs", "parentEndUs", "cutUs",
                                                       "cutOffsetUs", "cutKind")))
            self.assertEqual(355, parent["fromIntentNs"])
            self.assertEqual(terminal["stage"], parent["stage"])
            self.assertEqual(dict(status="INVALID"), parse(sample, arm, dict(terminal, cutUs=4600000)))
        legacy = dict(claim)
        del legacy["cutUs"]
        for bad in ([sample, arm, legacy], [sample, arm, dict(claim, fromIntentNs=199)],
                    [dict(sample, cutUs=4500000), arm, claim], [sample, arm, dict(refuse, reason="LATE")],
                    [sample, dict(refuse, reason="METADATA_PENDING")]):
            self.assertEqual(dict(status="INVALID"), parse(*bad))
        for cut in (3999999, 6000000, None, False, 4500000.0, "4500000"):
            self.assertEqual(dict(status="INVALID"), parse(sample, dict(arm, cutUs=cut), dict(claim, cutUs=cut)))

        row = self.report["switches"][0]
        row["switchTiming"].update(avcParents=[sample, arm, claim], dropped=0)
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        for text in ("'cutUs': 4500000", "'cutKind': 'INTERNAL'", "'fromIntentNs': 355"):
            self.assertIn(text, out.getvalue())

    def test_compressed_picker_gops_require_matching_candidates_and_give_no_ready_credit(self):
        from scripts.a401_switch_timing import avc_picker_gop, addition_readiness, verified_internal_hits
        candidate = dict(channelId=21, height=540, startUs=0, bytes=4096,
                         previouslyResident=False, observedAgoMs=10)
        timing = self.report["switches"][0]["switchTiming"]
        timing.update(avcPickerCandidatesBeforeApply=[candidate], avcPickerStoredBeforeApply=candidate)
        row = self.report["switches"][0]
        row.update(requestedChannelIds=[10, 21], priorChannelIds=[10], traceId=1, internalLimitMs=500,
                   handlerToMovingLayoutSubmissionMs=500, verdict="WITHIN_INTERNAL_LIMIT",
                   allRequestedFramesVerified=True, eglMotionEvidence="MATCHED_ATLAS_MOTION")
        self.assertIsNone(avc_picker_gop(row))
        proof = dict(scope="INCOMING_COMPRESSED_GOPS", cadenceUs=20000, incomingCount=1,
                     groups=3, maxFrames=25, peakBytes=2048)
        for cadence in (20000, 40000):
            timing["avcPickerGopBeforeApply"] = dict(proof, cadenceUs=cadence)
            self.assertEqual(dict(proof, cadenceUs=cadence, status="OBSERVED"), avc_picker_gop(row))
            self.assertEqual(dict(attempts=1, ready=0, unknown=1), addition_readiness([row])["ALL"])
            self.assertEqual(0, verified_internal_hits(self.report))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        self.assertIn("AVC compressed GOPs before Apply", out.getvalue())
        self.assertIn("'peakBytes': 2048", out.getvalue())
        self.assertIn("incoming only, reuse and readiness unverified", out.getvalue())
        for invalid in (None, {}, dict(proof, scope="ALL"), dict(proof, cadenceUs=30000),
                        dict(proof, cadenceUs=20000.0), dict(proof, incomingCount=True),
                        dict(proof, incomingCount=2), dict(proof, groups=0), dict(proof, groups=2**31),
                        dict(proof, maxFrames=False), dict(proof, maxFrames=-1),
                        dict(proof, peakBytes=0), dict(proof, peakBytes=2**63)):
            bad = dict(timing, avcPickerGopBeforeApply=invalid)
            self.assertEqual(dict(status="INVALID"), avc_picker_gop(dict(row, switchTiming=bad)))
        for bad in (dict(avcPickerStoredBeforeApply=candidate),
                    dict(avcPickerCandidatesBeforeApply=[dict(candidate, observedAgoMs=-1)])):
            bad["avcPickerGopBeforeApply"] = proof
            self.assertEqual(dict(status="INVALID"), avc_picker_gop(dict(row, switchTiming=bad)))

    def test_picker_bodies_require_complete_target_and_matching_incoming_storage(self):
        from scripts.a401_switch_timing import avc_picker_bodies, avc_picker_gop, addition_readiness
        row = self.report["switches"][0]
        row.update(targetFeeds=3, requestedChannelIds=[10, 21, 22], priorChannelIds=[10])
        candidate = dict(channelId=21, height=540, startUs=100, bytes=4096,
                         previouslyResident=False, observedAgoMs=10)
        timing = dict(dropped=0, reads=[], avcPickerCandidatesBeforeApply=[
            candidate, dict(candidate, channelId=22, bytes=None, previouslyResident=True)])
        row["switchTiming"] = timing
        self.assertIsNone(avc_picker_bodies(row))
        readiness = addition_readiness([row])
        incumbent = dict(channelId=10, bytes=1000)
        first, second = dict(channelId=21, bytes=4096), dict(channelId=22, bytes=1024)
        proof = dict(scope="TARGET_COMPRESSED_BODIES", parentStartUs=100, durationUs=2000000,
                     incumbent=[incumbent], incoming=[second, first])
        timing["avcPickerBodiesBeforeApply"] = proof
        totals = dict(incumbentCount=1, incomingCount=2, incumbentBytes=1000, incomingBytes=5120)
        self.assertEqual(dict(status="OBSERVED", scope=proof["scope"], parentStartUs=100,
                              durationUs=2000000, **totals), avc_picker_bodies(row))
        self.assertIsNone(avc_picker_gop(row))
        self.assertEqual(readiness, addition_readiness([row]))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        self.assertIn("AVC compressed bodies before Apply", out.getvalue())
        self.assertIn("'incomingBytes': 5120", out.getvalue())
        for invalid in (None, dict(proof, scope="INCOMING_COMPRESSED_GOPS"),
                        dict(proof, parentStartUs=101), dict(proof, durationUs=True),
                        dict(proof, durationUs=0), dict(proof, durationUs=2**63 - 100),
                        dict(proof, incumbent=[]), dict(proof, incumbent=[first]),
                        dict(proof, incumbent=[dict(incumbent, bytes=0)]),
                        dict(proof, incoming=[first, first]), dict(proof, incoming=[first]),
                        dict(proof, incoming=[first, dict(second, bytes=True)]),
                        dict(proof, incoming=[dict(first, bytes=12), second]),
                        dict(proof, incumbent=[second], incoming=[incumbent, first])):
            bad = dict(timing, avcPickerBodiesBeforeApply=invalid)
            self.assertEqual(dict(status="INVALID"), avc_picker_bodies(dict(row, switchTiming=bad)))
        for bad in ({}, dict(targetFeeds=4), dict(requestedChannelIds=[11, 21, 22]),
                    dict(requestedSources=["channel-21", "channel-22", "channel-23"])):
            self.assertEqual(dict(status="INVALID"), avc_picker_bodies(dict(bad, switchTiming=timing)))
        edit = dict(input=dict(source="TILE_HANDLER"), tapMonotonicNs=42, switchTiming=timing,
                    requestedSources=["channel-10", "channel-21", "channel-22"])
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"picker.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("first.log.txt", "second.log.txt"):
                    archive.writestr(name, "SELECTION_RESULT " + json.dumps(edit))
            counts, times = runtime_evidence(path)
        for field, value in dict(OBSERVED=1, **totals).items():
            self.assertEqual(value, counts["manual_TILE_HANDLER_avcPickerBodiesBeforeApply_" + field])
        self.assertNotIn("manual_TILE_HANDLER", times)

    def test_picker_gop_limits_follow_full_layout_and_include_wire_header(self):
        from scripts.a401_switch_timing import avc_picker_gop
        candidates = [dict(channelId=i, height=540, startUs=0, bytes=4096,
                           previouslyResident=False, observedAgoMs=10) for i in (1, 2)]
        proof = dict(scope="INCOMING_COMPRESSED_GOPS", cadenceUs=40000, incomingCount=2,
                     groups=1, maxFrames=2, peakBytes=10)

        def status(row, **changes):
            timing = dict(avcPickerCandidatesBeforeApply=candidates, avcPickerGopBeforeApply=dict(proof, **changes))
            return avc_picker_gop(dict(row, switchTiming=timing))["status"]

        for count, cap_mib in ((2, 8), (4, 8), (5, 10), (8, 16)):
            ids = list(range(1, count + 1))
            for row in (dict(targetFeeds=count, requestedChannelIds=ids),
                        dict(requestedSources=[f"channel-{i}" for i in ids])):
                with self.subTest(row=row):
                    self.assertEqual("OBSERVED", status(row))
                    self.assertEqual("OBSERVED", status(row, groups=256, maxFrames=100, peakBytes=cap_mib << 20))
                    for invalid in (dict(groups=257), dict(maxFrames=1), dict(maxFrames=101),
                                    dict(peakBytes=9), dict(peakBytes=(cap_mib << 20) + 1)):
                        self.assertEqual("INVALID", status(row, **invalid))
        for row in ({}, dict(targetFeeds=1), dict(targetFeeds=9), dict(targetFeeds=2.0),
                    dict(targetFeeds=8, requestedChannelIds=[1, 2]),
                    dict(requestedChannelIds=[1, 2], requestedSources=["channel-1", "channel-2", "channel-3"])):
            self.assertEqual("INVALID", status(row))

    def test_manual_picker_gops_count_observations_and_keep_peaks_separate_from_motion(self):
        candidate = dict(channelId=21, height=540, startUs=0, bytes=None,
                         previouslyResident=True, observedAgoMs=0)
        proof = dict(scope="INCOMING_COMPRESSED_GOPS", cadenceUs=20000, incomingCount=1,
                     groups=3, maxFrames=25, peakBytes=2048)
        entries = []
        for tap, receipt in enumerate((proof, dict(proof, cadenceUs=40000, maxFrames=12, peakBytes=3072),
                                       dict(proof, incomingCount=2), None), 1):
            timing = dict(avcPickerCandidatesBeforeApply=[candidate])
            if receipt:
                timing["avcPickerGopBeforeApply"] = receipt
            edit = dict(input=dict(source="TILE_HANDLER"), tapMonotonicNs=tap,
                        requestedSources=["channel-10", "channel-21"], switchTiming=timing)
            entries.append("SELECTION_RESULT " + json.dumps(edit))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"picker.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("first.log.txt", "second.log.txt"):
                    archive.writestr(name, "\n".join(entries))
            counts, times = runtime_evidence(path)
        prefix = "manual_TILE_HANDLER_avcPickerGopBeforeApply_"
        for field, expected in dict(OBSERVED=2, INVALID=1, cadenceUs_20000=1, cadenceUs_40000=1,
                                    incomingCount=2, groups=6, maxFrames=25, peakBytes=3072).items():
            self.assertEqual(expected, counts[prefix + field], field)
        self.assertEqual(4, counts["manual_TILE_HANDLER_avcPickerBeforeApply_STORED"])
        self.assertNotIn("manual_TILE_HANDLER", times)

    def test_manual_picker_receipt_survives_missing_motion_and_overlapping_logs(self):
        from scripts.a401_switch_timing import analyze_exports
        edit = dict(input=dict(source="TILE_HANDLER"), tapMonotonicNs=42, outcome="TIMEOUT",
                    switchTiming=dict(avcPickerStoredBeforeApply=dict(height=540, startUs=500000)))
        sized = dict(edit, tapMonotonicNs=47,
                     switchTiming=dict(avcPickerStoredBeforeApply=dict(height=540, startUs=500000, bytes=4096)))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"picker.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("first.log.txt", "second.log.txt"):
                    archive.writestr(name, "\n".join("SELECTION_RESULT " + json.dumps(e) for e in (edit, sized)))
            counts, times = runtime_evidence(path)
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                analyze_exports([path])
            self.assertIn("Manual observations only", out.getvalue())
            with self.assertRaises(ValueError):
                analyze_exports([path], cadence_ms=500)
            with self.assertRaises(ValueError):
                analyze_exports([])
        self.assertEqual(2, counts["manual_TILE_HANDLER_avcPickerBeforeApply_STORED"])
        self.assertEqual(1, counts["manual_TILE_HANDLER_avcCandidateSizeUnknown"])
        self.assertEqual(4096, counts["manual_TILE_HANDLER_avcCandidateBytesObserved"])
        self.assertEqual(2, counts["manual_TILE_HANDLER_unverified"])
        self.assertNotIn("manual_TILE_HANDLER", times)

    def test_sparse_observations_cannot_qualify_a_percentile(self):
        from scripts.a401_switch_timing import stats
        result = stats([None, False, -1, float("nan"), float("inf"), 11])
        self.assertIn("n=1 median=11.0",result)
        self.assertIn("exploratory",result)
        self.assertIn("independence unverified",stats([100]*20))

    def test_health_requires_matching_pid_and_selection(self):
        from collections import Counter
        from scripts.a401_switch_timing import selection_health
        counts = Counter()
        selection_health(Counter([
            "12-20 00:00:01.000 11 11 I PitwallPlanT: SELECTION_BEGIN id=8 ",
            "12-20 00:00:02.000 10 10 I PitwallPlayback: CAMERA_AUDIO_UNDERRUN owner=1",
            "12-20 00:00:03.000 11 11 I PitwallPlayback: CAMERA_AUDIO_UNDERRUN owner=2",
            '12-20 00:00:04.000 11 11 I PitwallPlanT: SELECTION_RESULT_SUMMARY {"id":8}',
            "12-20 00:00:05.000 11 11 I PitwallPlayback: CAMERA_AUDIO_UNDERRUN owner=2",
            "12-20 00:00:06.000 11 11 I PitwallPlanT: SELECTION_BEGIN id=9 ",
        ]), counts)
        self.assertEqual(counts, {"selectionPaired": 1, "selectionUnpaired": 1,
                                  "selectionOverlap_audioUnderrun": 1})

    def test_build30_header_wait_is_nested_and_never_added_to_preparation(self):
        from scripts.a401_switch_timing import edit_breakdown
        row = dict(traceId=19, handlerToMovingLayoutSubmissionMs=17253.882, handlerToArmMs=14839.457,
                   switchTiming=dict(boundaries=[dict(stage="INTENT", minimumWaitMs=1915)],
                                     abandonedParents=[dict(group=259)],
                                     reads=[dict(requestToResponseHeadersMs=v) for v in (None, 3394, 3517)]))
        result = edit_breakdown(row)
        self.assertEqual(2414.425, result["afterArmMs"])
        self.assertEqual(3517, result["longestObservedHeaderWaitMs"])
        self.assertEqual([259], result["abandonedGroups"])
        self.assertEqual(1915, result["firstUnreadCandidateMs"])
        self.assertIsNone(edit_breakdown({})["longestObservedHeaderWaitMs"])
        row["handlerToMovingLayoutSubmissionMs"] = 12
        self.assertIsNone(edit_breakdown(row)["afterArmMs"])

    def test_build29_followup_separates_decisions_from_observed_transfers_and_native_overlap(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root) / "evidence.zip"
            messages = [
                "CAMERA_STAGED_REDUCTION state=CLAIMED result=REDUCED",
                "CAMERA_CLAIM_RELEASE releasedBytes=19028 pinnedBytes=25 elapsedUs=1250 scope=OLD_VIDEO_CACHE",
                "CAMERA_PICKER_RETAIN ageMs=669 remainingMs=1081",
                "CAMERA_EXPANSION_CONTINUES removed=1 stage=ARMED",
                "CAMERA_PICKER_TRANSFER result=JOINED elapsedMs=277 bytes=1164839",
                "CAMERA_PICKER_TRANSFER result=CACHE elapsedMs=0 bytes=3942796",
                "CAMERA_PICKER_TRANSFER result=FALLBACK elapsedMs=393 bytes=0",
                "CAMERA_DISTANT_PREFETCH_DEFER candidate=254 forecastBytes=1350000 stage=BEFORE_OPEN",
                "CAMERA_DISTANT_LOAD_HOLD enabled=true reason=DISTANT_SOURCE_PRESSURE",
                "CAMERA_BOUNDARY stage=INTENT minimumWaitMs=421.5 reason=QUEUED",
                "CAMERA_BOUNDARY stage=HANDOFF minimumWaitMs=null reason=NONE",
                "SCENE_ASYNC_FENCE_WAIT waits=60 totalNs=108000000 maxNs=8000000 latchLockBusy=3",
            ]
            raw = "".join(f"12-20 14:07:01.071 21091 21091 I PitwallPlayback: {m}\n" for m in messages)
            raw += ("SCENE_QUEUE_WINDOW scope=PROCESS_LOG_OVERLAP polls=29 submitted=249 callbackGaps=0 displayGaps=0\n"
                    "A401_PICKER_HOST host=VIEWER_WINDOW reason=VIEWER_TOUCH\n")
            with zipfile.ZipFile(path, "w") as archive:
                for copy in ("original", "overlap"):
                    archive.writestr(copy + ".log.txt", raw)
            counts, times = runtime_evidence(path)
            self.assertEqual(1, counts["stagedReduction_CLAIMED_REDUCED"])
            self.assertEqual(19028, counts["claimVideoReleasedBytes"])
            self.assertEqual([1.25], times["claimVideoRelease"])
            self.assertEqual(1, counts["pickerRetained"])
            self.assertEqual(1, counts["expansionClose_ARMED"])
            self.assertEqual(1, counts["pickerHost_VIEWER_WINDOW_VIEWER_TOUCH"])
            self.assertEqual(1164839, counts["pickerTransferBytes_JOINED"])
            self.assertEqual(3942796, counts["pickerTransferBytes_CACHE"])
            self.assertEqual([393], times["pickerTransfer_FALLBACK"])
            self.assertEqual(1, counts["distantDefer_BEFORE_OPEN"])
            self.assertEqual(1, counts["loadHold_DISTANT_SOURCE_PRESSURE"])
            self.assertEqual([421.5], times["firstUnreadWait_INTENT"])
            self.assertNotIn("firstUnreadWait_HANDOFF", times)
            self.assertEqual(29, counts["queueWindow_polls"])
            self.assertEqual(1, counts["pollWindowsWithoutGaps"])
            self.assertEqual(3, counts["asyncFence_latchLockBusy"])
            self.assertEqual([8.0], times["asyncFenceWindowPeak"])

    def test_same_parent_lead_model_is_not_a_synthetic_pass(self):
        from scripts.a401_switch_timing import paired_indexed_waits
        arm = dict(group=274, internal=True, positionMs=1677, cutUs=3840000,
                   queuedCutsUs=[1920000,3840000])
        row = dict(switchTiming=dict(atIntent=dict(playbackSpeed=1), arms=[arm],
                   groups=[dict(group=274,pieceStartsUs=[0,1920000,3840000])]))
        self.assertEqual((2163,243), paired_indexed_waits(row))
        arm["queuedCutsUs"] = [3840000]
        self.assertEqual((2163,2163), paired_indexed_waits(row))
        arm["group"] = 275
        self.assertIsNone(paired_indexed_waits(row))
        self.assertNotIn("verdict",row)

    def test_28_shared_reads_are_not_extra_network_or_idle_time(self):
        from scripts.a401_switch_timing import client_phases
        queue=dict(group=436,armedFromTapNs=1655000000,claimFromTapNs=1663000000,
                   openedFromTapNs=1671000000,submittedFromTapNs=2400000000)
        reads=[dict(source="JOINED",endMs=1018,waitMs=902),dict(beginMs=856,endMs=1200)]
        row=dict(cameraQueue=queue,switchTiming=dict(dropped=0,arms=[dict(group=436)],reads=reads))
        phases=client_phases(row)
        self.assertEqual(902,phases["joinedUnionMs"])
        self.assertEqual(344,phases["networkUnionMs"])
        self.assertEqual(1084,phases["readUnionMs"])
        self.assertEqual(571,phases["otherPreArmMs"])
        reads[0].pop("waitMs")
        self.assertIsNone(client_phases(row))

    def test_release_classification_is_never_double_charged(self):
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/"summary.zip"
            with zipfile.ZipFile(path,"w") as z:
                z.writestr("test.log.txt","SCENE_NATIVE_QUEUE scope=PROCESS_LOG_ORDER terminalOverlap=93 nativeFree=92 nativeAcquired=1 activePollOverlap=403\n"
                    "12-20 14:07:01.071 21091 21091 I PitwallPlayback: CAMERA_EXPANSION_CONTINUES removed=1 visible=4\n"
                    "12-20 14:07:01.071 21091 21091 I GrandVisorSingleDecoder: CAMERA_SEEK_SUCCESSOR stage=READY\n")
            counts,_=runtime_evidence(path)
            self.assertEqual(93,counts["nativeWindow_terminalOverlap"])
            self.assertEqual(403,counts["nativeWindow_activePollOverlap"])
            self.assertEqual(0,counts.get("dequeueBuffer",0))
            self.assertEqual(1,counts["retainedPendingExpansion"])
            self.assertEqual(1,counts["successor_READY"])

    def test_prepared_picker_logs_bind_to_apply_without_granting_cut_credit(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)/"device.zip"
            report = dict(run=3, captureId="21-123", contentId=71,
                          preparedPickerProbe=dict(measurement=dict(traceId=41, handlerNs=5_000_000_000)))
            def line(ms, text, pid=21):
                return f"12-23 10:12:01.{ms:03d} {pid} 22 I PitwallPlanT: {text}\n"
            start = line(1, "PICKER_WARM epoch=108 result=SCHEDULED positionMs=1735665")
            apply = line(520, "SELECTION_BEGIN id=41 origin=PICKER_APPLY warmEpoch=108 content=71 positionMs=1738198 tapNs=5002000000")
            before = start + line(500, "PICKER_ARCHIVE_PREPARATION_DECLINED epoch=108 reason=INPUTS_NOT_RESIDENT")
            promote = line(519, "PICKER_WARM epoch=108 result=PROMOTED exactResidentParent=true")
            consume = line(540, "PICKER_WARM epoch=108 result=FOREGROUND_LOOKUP fragmentConsumption=1")
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("run-a401-summary.json", json.dumps(report))
                archive.writestr("b.log.txt", promote + apply + consume)
                archive.writestr("a.log.txt", before + promote + line(521, "PICKER_WARM epoch=108 result=FOREGROUND_LOOKUP fragmentConsumption=9", pid=29))
            prepared = []
            runtime_evidence(path, prepared_rows=prepared)
            self.assertEqual([dict(run=3, trace=41, scope="RAW_PICKER_EVENTS_ONLY", status="OBSERVED", epoch=108,
                                   promotion="PROMOTED", replayAdvanceMs=2533, exactResidentParent=True,
                                   stagedGroups=[], stagingDeclines=["INPUTS_NOT_RESIDENT"], foregroundFragmentReads=1)], prepared)

            with zipfile.ZipFile(path, "a") as archive:
                duplicate = line(522, "SELECTION_BEGIN id=41 origin=PICKER_APPLY warmEpoch=109 content=71 tapNs=5003000000")
                archive.writestr("c.log.txt", duplicate)
            prepared.clear()
            runtime_evidence(path, prepared_rows=prepared)
            self.assertEqual("NO_UNIQUE_APPLY", prepared[0]["status"])

    def test_boundary_progress_rejects_rearms_resets_and_missing_watermarks(self):
        from scripts.a401_switch_timing import boundary_progress
        intent = dict(stage="INTENT", positionUs=1000000, firstUnreadUs=1800000,
                      rendererReadUs=1400000, minimumWaitMs=800)
        arm = dict(group=4,cutUs=3720000,rendererReadUs=1810000)
        def sample(arms, **fields):
            timing = dict(dropped=0,boundaries=[intent],arms=arms)
            return boundary_progress(dict(cameraQueue=dict(group=4),switchTiming=dict(timing,**fields)))
        self.assertEqual(dict(firstWaitMs=800,shiftMediaMs=1920,crossedAtArm=True),sample([arm]))
        self.assertEqual(-100,sample([dict(arm,cutUs=1700000,rendererReadUs=1500000)])["shiftMediaMs"])
        self.assertIsNone(sample([arm,arm]))
        self.assertIsNone(sample([arm],dropped=1))
        for change in [dict(group=5),dict(rendererReadUs=None),dict(rendererReadUs=1300000)]:
            self.assertIsNone(sample([dict(arm,**change)]))

    def test_rearm_reports_the_selected_cut_and_miss_without_guessing_from_position(self):
        from scripts.a401_switch_timing import renderer_rearm
        handoff = dict(stage="HANDOFF", selectedUs=2_000_000, rendererReadUs=1_880_000, atMs=246.28)
        retry = dict(stage="REARM", selectedUs=3_920_000, rendererReadUs=1_980_000,
                     atMs=253, reason="RENDERER_FENCE")
        intent = dict(stage="INTENT", positionUs=1_336_000, firstUnreadUs=2_000_000,
                      rendererReadUs=1_820_000, minimumWaitMs=664)
        miss = dict(reason="RENDERER_ADVANCED", cutUs=2_000_000, rendererReadUs=1_940_000, atMs=248.4)
        arm = dict(group=7, cutUs=3_920_000, rendererReadUs=1_980_000, atMs=255)
        def sample(**update):
            timing = dict(boundaries=[intent, handoff, retry], missedCuts=[miss], arms=[arm], dropped=0)
            return renderer_rearm(dict(switchTiming=dict(timing, **update), cameraQueue=dict(group=7)))
        self.assertEqual(dict(handoffToMissMs=2.12, headroomAtHandoffMs=120,
                              headroomAtMissMs=60, movedInMediaMs=1920), sample())
        self.assertIsNone(sample(missedCuts=[dict(miss, atMs=255)]))
        self.assertIsNone(sample(missedCuts=[dict(miss, cutUs=1_900_000)]))
        self.assertIsNone(sample(dropped=1))
        self.assertIsNone(sample(boundaries=[intent, handoff, retry, retry]))

    def test_signed_phases_preserve_early_events_and_handler_origin(self):
        from scripts.a401_switch_timing import client_phases, stats
        row = dict(cameraQueue=dict(group=1,armedFromTapNs=100000000,claimFromTapNs=120000000,
                   openedFromTapNs=135000000,submittedFromTapNs=300000000),
                   switchTiming=dict(dropped=0,arms=[dict(group=1,expectedWaitMs=225)]),
                   handlerToArmMs=140,handlerToMovingLayoutSubmissionMs=360,
                   allRequestedFramesVerified=True,eglMotionEvidence="MATCHED_ATLAS_MOTION")
        phases=client_phases(row)
        self.assertEqual(-25, phases["callbackMinusScheduleMs"])
        self.assertEqual(-5, phases["motionMinusScheduleMs"])
        self.assertEqual(20, phases["motionMinusCallbackMs"])
        self.assertNotIn("motionMinusScheduleMs",client_phases(dict(row,allRequestedFramesVerified=False)))
        self.assertIn("n=2 median=-15.0",stats([-5,-25,None,False,float("nan")],signed=True))
        self.assertEqual("unknown",stats([-5,-25]))
        self.assertIn(" lanes",stats([4,6],unit="lanes"))

    def test_pre_arm_overlaps_and_incomplete_clocks(self):
        from scripts.a401_switch_timing import client_phases
        q = dict(group=1,armedFromTapNs=100000000,claimFromTapNs=120000000,
                 openedFromTapNs=135000000,submittedFromTapNs=300000000)
        reads = [dict(beginMs=15,endMs=50),dict(beginMs=35,endMs=80),dict(beginMs=95,endMs=105),
                 dict(beginMs=110,endMs=200),dict(source="JOINED",beginMs=36,endMs=40)]
        timing = dict(dropped=0,arms=[dict(group=1)],reads=reads)
        row = dict(cameraQueue=q,switchTiming=timing)
        self.assertEqual(dict(readUnionMs=70,networkUnionMs=70,joinedUnionMs=4,otherPreArmMs=30,armToClaimMs=20,
                              claimToOpenMs=15,openToCallbackMs=165),client_phases(row))
        timing["arms"][0]["expectedWaitMs"] = 225
        self.assertEqual(-25, client_phases(row)["callbackMinusScheduleMs"])
        timing["arms"][0]["expectedWaitMs"] = 120
        self.assertEqual(80, client_phases(row)["callbackMinusScheduleMs"])
        timing["arms"][0]["expectedWaitMs"] = float("nan")
        self.assertNotIn("callbackMinusScheduleMs", client_phases(row))
        timing["dropped"] = 1
        self.assertIsNone(client_phases(row))
        timing["dropped"] = 0
        q["claimFromTapNs"] = -1
        self.assertIsNone(client_phases(row))

    def test_group438_missing_earlier_piece_respects_lead_and_parent(self):
        from scripts.a401_switch_timing import earlier_pieces
        arm=dict(group=438,cutUs=2526720000,positionMs=2522896,queuedCutsUs=[2526720000])
        group=dict(group=438,pieceStartsUs=[2522880000,2524800000,2526720000])
        row=dict(switchTiming=dict(arms=[arm],groups=[group]))
        self.assertEqual([1920],earlier_pieces(row))
        arm["queuedCutsUs"].insert(0,2524800000)
        self.assertEqual([],earlier_pieces(row))
        arm["queuedCutsUs"]=[]
        arm["positionMs"]=2524450
        self.assertEqual([],earlier_pieces(row))
        arm.update(positionMs=2522896,group=439)
        self.assertEqual([],earlier_pieces(row))

    def test_standby_opportunity_excludes_wrong_height_and_late_edits(self):
        from scripts.a401_switch_timing import standby_opportunity
        def edit(sec,before,after,height):
            return dict(handlerNs=sec*10**9, priorChannelIds=before, requestedChannelIds=after,
                        renditionHeights={"channel-2":height}, preparedAtActivation="NOT_INSTALLED")
        start=[edit(1,[1],[1,2],540),edit(2,[1,2],[1],None)]
        self.assertEqual((1,2),standby_opportunity(start+[edit(9,[1],[1,2],540)]))
        self.assertEqual((0,2),standby_opportunity(start+[edit(11,[1],[1,2],540)]))
        self.assertEqual((0,2),standby_opportunity(start+[edit(8,[1],[1,2],1080)]))

    def test_map_remote_and_touch_actions_keep_their_real_start_clocks(self):
        lines = []
        for source in ("ANDROID_POINTER_DISPATCH","NON_POINTER_BUTTON_ACTIVATION","MAP_REPLACE","MAP_REMOVE","MAP_ADD","TILE_MENU"):
            receipt = dict(source=source,handlerNs=8000000,feedbackFrameCommitNs=11000000)
            if source=="ANDROID_POINTER_DISPATCH":
                receipt.update(touchDownDispatchNs=1000000,touchUpDispatchNs=5000000)
            lines.append("SELECTION_RESULT "+json.dumps(dict(input=receipt,tapMonotonicNs=10000000,
                uiWindow=dict(frames=8,worstNs=25_000_000,drawNs=8_000_000,layoutNs=-1),
                hasMovingRequestedEglEdge=True,firstMovingRequestedAtlasEglMs=50)))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)/"capture.zip"
            with zipfile.ZipFile(path,"w") as z:
                z.writestr("player.log.txt","\n".join(lines))
            _,times=runtime_evidence(path)
        self.assertEqual([59],times["manual_ANDROID_POINTER_DISPATCH_down"])
        self.assertEqual([55],times["manual_ANDROID_POINTER_DISPATCH_activation"])
        for source in ("NON_POINTER_BUTTON_ACTIVATION","MAP_REPLACE","MAP_REMOVE","MAP_ADD","TILE_MENU"):
            self.assertEqual([25],times["manual_"+source+"_window_worst"])
            self.assertEqual([8],times["manual_"+source+"_window_draw"])
            self.assertNotIn("manual_"+source+"_window_layout",times)
            self.assertEqual([52],times["manual_"+source+"_handler"])
            self.assertEqual([3],times["manual_"+source+"_feedback"])
            self.assertNotIn("manual_"+source+"_down",times)

    def test_manual_only_exact_motion_separate_from_scripted(self):
        def row(source, proof):
            return "SELECTION_RESULT "+json.dumps(dict(input={"source":source},tapMonotonicNs=55,
                hasMovingRequestedEglEdge=proof,firstMovingRequestedAtlasEglMs=102.1))
        lines=[row("ANDROID_POINTER_DISPATCH",True),row("TILE_HANDLER",False),row("APP_SCRIPTED_HANDLER",True)]
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"device.zip"
            with zipfile.ZipFile(path,"w") as archive:
                for name in ("1.log.txt","2.log.txt"):
                    archive.writestr(name,"\n".join(lines))
            counts,times=runtime_evidence(path)
        self.assertEqual(times,{"manual_ANDROID_POINTER_DISPATCH":[102.1]})
        self.assertEqual(counts["manual_TILE_HANDLER_unverified"],1)

    def test_snapshot_peaks_and_draw_breakdown(self):
        prefix = "12-19 13:59:23.337 24505 24932 I "
        lines = ["GrandVisorSingleDecoder: ARCHIVE_VOD_FETCH_DETAIL promotedBytes=90 deferredGroups=2",
                 "GrandVisorSingleDecoder: ARCHIVE_VOD_FETCH_DETAIL promotedBytes=100 deferredGroups=3",
                 "GrandVisorSingleDecoder: SCENE_CODEC_INPUT_ATTACH attachUs=1050 staleTotal=2",
                 "GrandVisorSingleDecoder: CAMERA_WINDOW lane=2 origin=PICKER",
                 "PitwallFrames: CAMERA_FEEDBACK trace=4 applyToDrawUs=700 drawToCommitUs=2900",
                 "LegacyMessageQueue: Handler (android.media.MediaCodec$EventHandler) sending message to a Handler on a dead thread",
                 "LegacyMessageQueue: java.lang.IllegalStateException: Handler (android.media.MediaCodec$EventHandler) sending message to a Handler on a dead thread",
                 "PitwallFrames: VIEWER_FIRST_COMMIT applyToDrawUs=-1 drawToCommitUs=9100"]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("a.log.txt", "\n".join(prefix+x for x in lines))
            counts, durations = runtime_evidence(path)
        self.assertEqual(counts["max_promotedBytes"],100)
        self.assertEqual(counts["max_deferredGroups"],3)
        self.assertEqual(counts["maxStaleIngress"],2)
        self.assertEqual(durations["surface_attach"],[1.05])
        self.assertNotIn("viewer_applyToDraw",durations)
        self.assertEqual(durations["viewer_drawToCommit"],[9.1])
        self.assertEqual(durations["feedback_drawToCommit"],[2.9])
        self.assertEqual(counts["selectedLane_PICKER"],1)
        self.assertEqual(counts["deadMediaCodecHandler"],1)

    def test_ownership_isolates_reference_unused_and_platform_work(self):
        from scripts.a401_switch_timing import ownership_coverage
        native = dict(records=2, invoked=1, accepted=1, consumed=0, reference=1)
        platform = dict(records=1, invoked=0, accepted=0, consumed=0, reference=0)
        report = dict(authorityManifest=dict(operations=[dict(ids=["selection.publish", "platform.media"])]),
                      operationOwnership=dict(operations={"selection.publish": {"ordinary": native},
                          "platform.media": {"direct": platform}}, recorded=3))
        result = ownership_coverage(report)
        self.assertEqual(["platform.media"], result["platformObserved"])
        self.assertEqual(["selection.publish"], result["observedWithoutNativeConsumption"])
        self.assertEqual({"selection.publish/ordinary": 1}, result["acceptedWithoutConsumption"])
        self.assertEqual({"selection.publish/ordinary": 1}, result["referenceRecords"])
        platform.update(invoked=1, accepted=1, consumed=1)
        native.update(reference=2)
        result = ownership_coverage(report)
        self.assertIn("platform.media/direct", result["invalid"])
        self.assertIn("selection.publish/ordinary", result["invalid"])
        self.assertFalse(result["nativeConsumed"])

    def test_missing_operations_are_not_silent_native_passes(self):
        from scripts.a401_switch_timing import ownership_coverage
        row = dict(records=5, invoked=2, accepted=2, consumed=2, reference=0)
        report = dict(authorityManifest=dict(operations=[dict(ids=["session.seek", "archive.avc.stitch"])]),
                      operationOwnership=dict(operations={"session.seek": {"eligible": row}}, recorded=5))
        result = ownership_coverage(report)
        self.assertEqual(["archive.avc.stitch"], result["missing"])
        self.assertEqual(["session.seek"], result["nativeConsumed"])
        self.assertEqual({"session.seek/eligible": 3}, result["skipped"])
        self.assertFalse(result["invalid"])
        row["consumed"] = 4
        self.assertIn("session.seek/eligible", ownership_coverage(report)["invalid"])
        self.assertFalse(ownership_coverage(report)["nativeConsumed"])

    def test_avc_clock_cost_and_staged_swaps_are_scoped_and_deduplicated(self):
        edit = dict(tapMonotonicNs=123,
                    cameraQueue=dict(scope="MEDIA3_QUEUE_TO_CODEC_CALLBACK_NOT_DISPLAY", swapToResumeNs=400000,
                                     verifiedFromTapNs=1000000, publishedFromTapNs=3000000),
                    stagedEgl=dict(scope="STAGED_TEXTURE_SWAPS_NOT_QUALIFICATION", retainedMoving=True,
                                   uniqueFrames=5, ptsAdvanceUs=80000, maxBridgedSwapGapMs=41),
                    switchTiming=dict(verifiedReadinessAtActivation=dict(incomingSupply=["MASTER", "MASTER", "VIDEO"])))
        other = dict(tapMonotonicNs=124, stagedEgl=dict(edit["stagedEgl"], retainedMoving=False))
        lines = [
            "12-22 07:23:33.586 19166 21 I MediaCodec: [c2.qti.avc.decoder] setting surface generation to 19626002",
            "12-22 07:23:33.587 19166 22 W Codec2-OutputBufferQueue: receiving stale buffer: generation 19626002 , diff 3 : slot 21",
            "12-22 07:23:33.589 19166 23 I GrandVisorSingleDecoder: AVC_PROGRAMME_CLOCK result=PRIMARY_CLOCK startDeltaUs=-1234 durationDeltaUs=200",
            "12-22 07:23:33.590 19166 23 I GrandVisorSingleDecoder: AVC_TRANSPORT_REJECT camera=1025 segment=75 proof=PES_END",
            "12-22 07:23:33.590 19166 23 I GrandVisorSingleDecoder: CAMERA_EARLY_INPUT lane=4 group=15 bytes=400 stored=true",
            "12-22 07:23:33.591 19166 23 I GrandVisorSingleDecoder: CAMERA_EARLY_INPUT result=INSPECTED origin=FLIGHT bytes=400",
            "12-22 07:23:33.592 19166 23 I GrandVisorSingleDecoder: CAMERA_EARLY_INPUT result=INSPECTED origin=CACHE bytes=200",
            "12-22 07:23:33.590 19166 23 I GrandVisorSingleDecoder: AVC_PHASE_INPUT fullBytes=123450 admittedBytes=98880",
            "12-22 07:23:33.591 19166 23 I GrandVisorSingleDecoder: CAMERA_REFILL inputPacedRenders=8 guardedBurstRenders=2",
            "12-22 07:23:33.593 19166 23 I GrandVisorSingleDecoder: AVC_PHASE_COST totalBytes=123456",
            "12-22 07:23:33.599 19166 23 I PitwallPlayback: TERMINAL_OWNER_RELEASE feed=1 elapsedUs=5000",
            "SELECTION_RESULT " + json.dumps(edit), "SELECTION_RESULT " + json.dumps(other),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("a", "b"):
                    archive.writestr(name + ".log.txt", "\n".join(lines))
            counts, timings = runtime_evidence(path)
        self.assertEqual(counts["staleWithin20msOfSurfaceChange_AVC"], 1)
        self.assertEqual(counts["avcProgrammeClock_PRIMARY_CLOCK"], 1)
        self.assertEqual(counts["avcAbsMax_startDeltaUs"], 1234)
        self.assertEqual(counts["avcTransport_PES_END_camera1025_segment75"], 1)
        self.assertEqual(counts["earlyInputStored"], 1)
        self.assertEqual(counts["earlyInputBytes"], 400)
        self.assertEqual(counts["earlyInputInspected"], 2)
        self.assertEqual(counts["earlyInputInspectedBytes"], 600)
        self.assertEqual(counts["earlyInputInspectedBytes_FLIGHT"], 400)
        self.assertEqual(counts["earlyInputInspectedBytes_CACHE"], 200)
        self.assertEqual(counts["avcProjectedPeak_totalBytes"], 123456)
        self.assertEqual(counts["avcPhaseInput_BOUNDED"], 1)
        self.assertEqual(counts["max_guardedBurstRenders"], 2)
        self.assertEqual(counts["supply_MASTER"], 2)
        self.assertEqual(timings["retainedSwapGap"], [41])
        self.assertEqual(timings["swapToResume"], [.4])
        self.assertEqual(timings["verifyToPublish"], [2])
        self.assertEqual(timings["terminalOwnerRelease"], [5])

    def test_surface_generation_must_match_pid_and_release_interval(self):
        prefix = "12-20 10:20:08."
        lines = [
            "001 11353 11 I PitwallPlayback: SCENE_TERMINAL_BEGIN surfaceId=9 playerId=3",
            "006 11353 12 I MediaCodec: [c2.qti.hevc.decoder] setting surface generation to 74",
            "011 11353 13 W Codec2-OutputBufferQueue: receiving stale buffer: generation 74 , diff 1 : slot 11",
            "012 11354 13 W Codec2-OutputBufferQueue: receiving stale buffer: generation 74 , diff 1 : slot 12",
            "064 11353 11 I PitwallPlayback: SCENE_TERMINAL_RELEASE surfaceId=9 playerId=3",
            "065 11353 13 W Codec2-OutputBufferQueue: receiving stale buffer: generation 74 , diff 1 : slot 13",
            "070 11353 13 I GrandVisorSingleDecoder: CAMERA_CACHE_DISPOSITION cacheId=7 reason=EXPIRED",
            "080 11353 13 I GrandVisorSingleDecoder: CAMERA_CACHE_LOOKUP cacheId=7 reason=EXPIRED",
            "081 11353 13 I GrandVisorSingleDecoder: CAMERA_REFILL inputPacedRenders=12",
            "082 11353 13 I GrandVisorSingleDecoder: CAMERA_CUT_MISSED reason=RENDERER",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("a", "b"):
                    archive.writestr(name + ".log.txt", "\n".join(prefix+line for line in lines))
            counts, _ = runtime_evidence(path)
        self.assertEqual(counts["codecStaleBuffers"], 3)
        for key in ("staleGenerationDuringRelease", "staleOutsideRecordedRelease", "staleUnknownGeneration",
                    "disposition_EXPIRED", "lookup_EXPIRED", "missedCut_RENDERER"):
            self.assertEqual(counts[key], 1)
        self.assertEqual(counts["max_inputPacedRenders"], 12)

    def test_ui_cache_and_admission_evidence(self):
        raw = "12-19 13:59:23.337 24505 24932 I "
        lines = ["PitwallFrames: role=player frames=10 slow=2 frozen700ms=1 maxFrameMs=750",
                 "PitwallFrames: MAIN_THREAD_STALL role=player pendingMs=229 stack=android.view.View.measure@12",
                 "GrandVisorSingleDecoder: ARCHIVE_VOD_FETCH_DETAIL sourceCacheHits=3 sourceReuseBudget=33554432 distantReclaimedBytes=99",
                 "PitwallPlayback: A2_MEDIA_REQUEST priority=PREPARATION failure=TIMEOUT admissionMs=31 firstBodyMs=-1"]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("a.log.txt", "\n".join(raw+line for line in lines))
            counts, samples = runtime_evidence(path)
            self.assertEqual((counts["ui_maxMs"],counts["ui_frozen700ms"]),(750,1))
            self.assertEqual((counts["groupsAt32MiB"],counts["sourceHits"]),(1,3))
            self.assertEqual(counts["PREPARATION_TIMEOUT"],1)
            self.assertEqual(samples, {"PREPARATION_admissionMs":[31],"mainHeartbeatDelayMs":[229]})
            self.assertEqual(counts["uiSampledStalls"],1)
            self.assertEqual(counts["max_distantReclaimedBytes"],99)

    def test_compressed_queue_counts_across_overlapping_exports(self):
        raw = "12-19 13:59:23.337 24505 24932 E BufferQueueProducer: dequeueBuffer: waitForFreeSlot"
        summary = "BUFFER_QUEUE_TIMEOUT repeats=3 kind=NONBLOCKING_REFUSAL physicalPresentation=NOT_MEASURED last=" + raw
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("a", "b"):
                    archive.writestr(name + ".log.txt", "\n".join([raw, summary]))
            counts, _ = runtime_evidence(path)
            self.assertEqual(counts["dequeueBuffer"], 4)
            self.assertEqual(counts["nonblockingDequeues"], 3)

    def test_ownership_is_timed_in_same_process_only_and_stalls_are_separate(self):
        lines = [
            "12-19 23:59:59.950 11 90 W BufferQueueProducer: detachBuffer: slot 3",
            "12-20 00:00:00.200 11 11 I PitwallPlayback: SCENE_TERMINAL_RELEASE mode=DIRECT",
            "12-20 00:00:00.202 12 90 W BufferQueueProducer: cancelBuffer: slot 4",
            "12-20 00:00:00.451 11 90 W BufferQueueProducer: detachBuffer: slot 5",
            "12-20 00:00:00.452 11 90 W BufferQueueProducer: dequeueBuffer: waitForFreeSlot mDequeueTimeout: 0",
            "12-20 00:00:00.452 11 11 I Choreographer: Skipped 32 frames!",
            "12-20 00:00:00.462 11 91 I app.grandvisor: GC freed 24MB paused 200us,3.2ms total 172ms",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                for name in ("a", "b"):
                    archive.writestr(name + ".log.txt", "\n".join(lines))
            counts, times = runtime_evidence(path)
            self.assertEqual(counts["ownershipNearTerminal250ms"], 1)
            self.assertEqual(counts["ownershipOutsideTerminal250ms"], 1)
            self.assertEqual(counts["ownershipNoTerminalReceipt"], 1)
            self.assertEqual(counts["nonblockingDequeues"], 1)
            self.assertEqual(counts["choreographerSkipped"], 32)
            self.assertEqual(times["gcPause"], [.2, 3.2])

    def test_codec_owners_are_generation_scoped_and_separate_from_native_queue_warnings(self):
        events = [
            "01.000 10 21 I CCodec  : allocate(c2.android.aac.decoder)",
            "01.001 10 22 I CCodec  : allocate(c2.qti.hevc.decoder)",
            "01.002 10 21 I PitwallPlayback: CODEC_OWNER_STARTED generation=1 role=audio",
            "01.003 10 22 I PitwallPlayback: CODEC_OWNER_STARTED generation=2 role=video",
            "01.100 10 21 W LegacyMessageQueue: Handler (android.media.MediaCodec$EventHandler) sending message to a Handler on a dead thread",
            "01.101 10 22 W BufferQueueProducer: detachBuffer: slot 6",
            "01.102 10 21 I PitwallPlayback: CODEC_OWNER_RETIRED generation=1 role=audio released=true leaseViolations=0 reclaimedByCodec=1",
            "01.103 10 22 I GrandVisorSingleDecoder: SINGLE_DECODER_SCENE crossEpochBacksteps=1 timestampEpochTransitions=2",
            "01.104 10 22 I GrandVisorSingleDecoder: SCENE_CODEC_RELEASE releaseCorrectionsTotal=3",
        ]
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("recording.log.txt", "\n".join("12-20 12:40:" + event for event in events))
            counts, _ = runtime_evidence(path)
            self.assertEqual(counts["deadHandlerSender_AAC"], 1)
            self.assertEqual(counts["clientCodecReleased_audio"], 1)
            self.assertEqual(counts["clientCodecWithoutReleaseReceipt"], 1)
            self.assertEqual(counts["leaseViolations"], 0)
            self.assertEqual(counts["reclaimedByCodec"], 1)
            self.assertEqual(counts["crossEpochBacksteps"], 1)
            self.assertEqual(counts["max_releaseCorrectionsTotal"], 3)

    def test_build23_rejections_are_not_motion_and_prune_cancellation_is_not_a_cache_hit(self):
        output = io.StringIO()
        runs = []
        for run, delta in ((1, 77), (2, 75)):
            actions = [dict(action="A4_REMOVE_10", intentAtElapsedMs=100, result="READY"),
                       dict(action="A4_READD_11", intentAtElapsedMs=100+delta,
                            result="SELECTION_NOT_ADMITTED", actionTotalMs=2)]
            runs.append(dict(self.report, run=run, actions=actions))
        with contextlib.redirect_stdout(output):
            analyze(runs)
        for run, delta in ((1, 77), (2, 75)):
            self.assertIn(f"Admission rejected {run} A4_READD_11 after A4_REMOVE_10 intent gap (ms) {delta} rejection (ms) 2",
                          output.getvalue())
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "test.zip"
            prefix = "12-19 22:49:01.247  9039  9039 I "
            lines = ["PitwallPlayback: CAMERA_UNDO_YIELD generation=1 hidden=1",
                     "PitwallPlanT: PICKER_PARENT_CONSUMED role=MASTER",
                     "PitwallPlanT: PICKER_ADMISSION result=REJECTED reason=APPLY_SEEK"]
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("recording.log.txt", "\n".join(prefix + line for line in lines))
            counts, _ = runtime_evidence(path)
            self.assertEqual(1, counts["retirementYielded"])
            self.assertEqual(1, counts["pickerParent_MASTER"])
            self.assertEqual(1, counts["pickerRejected_APPLY_SEEK"])
            self.assertEqual(0, counts["picker_fragmentConsumption"])

    def test_build22_promotions_and_cancelled_work_are_not_video_hits(self):
        prefix = "12-19 21:48:14.109 28265 28265 I PitwallPlanT: PICKER_WARM "
        lines = [prefix + f"epoch={e} result=PROMOTED" for e in (3,6,9,30,74,77,80)]
        lines.extend(prefix + f"epoch={e} result=FOREGROUND_PRIORITY_CANCEL" for e in (3,6,9,74,80))
        lines.append(prefix+"epoch=77 result=FOREGROUND_LOOKUP joined=1 fragmentConsumption=0")
        lines.append("12-19 21:48:15.109 28265 28265 I GrandVisorSingleDecoder: CAMERA_CACHE_TIER bytes=50331648")
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"test.zip"
            with zipfile.ZipFile(path,"w") as archive:
                archive.writestr("recording.log.txt","\n".join(lines))
            counts,_=runtime_evidence(path)
            self.assertEqual(7,counts["picker_PROMOTED"])
            self.assertEqual(5,counts["picker_FOREGROUND_PRIORITY_CANCEL"])
            self.assertEqual(1,counts["pickerNoVideoUse"])
            self.assertEqual(1,counts["cacheTierBytes_50331648"])

    def test_device_evidence_keeps_real_duplicates_and_excludes_copied_diagnostics(self):
        log = "12-19 12:40:25.357  5817  6260 E BufferQueueProducer: [MediaCodec.release] cancelBuffer: slot 3 is not owned"
        transfer = ("12-19 12:40:25.358  5817  6260 I GrandVisorSingleDecoder: CAMERA_TRANSFER "
                    "candidate=true activeAtOpen=3 camerasAtOpen=2 elapsedUs=1200 result=COMPLETE")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "test.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("first.log.txt", "\n".join([log, log, "summary last=" + log, transfer]))
                archive.writestr("second.log.txt", "\n".join([log, transfer, transfer.replace("COMPLETE","IOException")]))
            counts, times = runtime_evidence(path)
            self.assertEqual(counts, {"cancelBuffer": 2, "cameraIncomplete": 1, "ownershipNoTerminalReceipt": 2})
            self.assertEqual(times, {"cameraWithOtherReadsAtOpen": [1.2]})

    def setUp(self):
        self.report = dict(kind="A4_01_SWITCHING", sourceSha="example", run=1, device="test",
                           playbackSpeed=1, plannedSwitches=2, switches=[dict(
                               operation="ADD", targetFeeds=2, internalLimitMs=1500,
                               verdict="SLOW", handlerToMovingLayoutSubmissionMs=3000,
                               selectionPositionMs=1000, cameraQueue=dict(group=1),
                               switchTiming=dict(dropped=1, reads=[
                                   dict(role="VIDEO", completed=True, upstreamToFirstByteMs=150),
                                   dict(role="VIDEO", completed=True, source="CACHE"),
                                   dict(role="VIDEO", completed=False, upstreamToFirstByteMs=300)]))])

    def test_seek_graph_input_and_first_read_are_independent_receipts(self):
        prefix = "12-20 12:45:10.322 21270 21270 I GrandVisorSingleDecoder: "
        lines = ["CAMERA_SEEK_REUSE epoch=1",
                 "CAMERA_SEEK_SOURCE epoch=1 rewind=true cacheHits=2 joined=0 networkReads=1 cacheBytes=1024",
                 "CAMERA_SEEK_DELIVERY epoch=1 rewind=true reusedComposition=false composedAtCommit=true",
                 "CAMERA_SEEK_DELIVERY epoch=2 rewind=false reusedComposition=true composedAtCommit=true",
                 "ARCHIVE_VOD_FETCH_DETAIL storedBytes=100 usefulBytes=75 reusedBytes=125",
                 "ARCHIVE_VOD_FETCH_DETAIL storedBytes=500 usefulBytes=100 reusedBytes=200",
                 "CAMERA_RETENTION_COST hidden=2 elapsedMs=300 cpuMs=45 heapDeltaBytes=-11 nativeDeltaBytes=0 uidRxBytes=-1",
                 "CAMERA_AUDIO_UNDERRUN eventMs=24 callbackMs=120"]
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/"replay.zip"
            with zipfile.ZipFile(path,"w") as archive:
                archive.writestr("1.log.txt","\n".join(prefix+l for l in lines))
            counts,times=runtime_evidence(path)
        self.assertEqual(1, counts["seekReused"])
        self.assertEqual(2, counts["rewind_cacheHits"])
        self.assertEqual(1024, counts["rewind_cacheBytes"])
        self.assertEqual(1, counts["rewindLocalReads"])
        self.assertEqual(0, counts["rewindPriorCompositionRead"])
        self.assertEqual(1, counts["otherSeekPriorCompositionRead"])
        self.assertEqual(750, counts["max_snapshotUsefulPermille"])
        self.assertEqual(-11,counts["retained_2_heapDeltaBytes"])
        self.assertEqual(1,counts["retained_2_missing_uidRxBytes"])
        self.assertEqual([96],times["underrunCallbackDelay"])

    def test_pacing_comparison_does_not_change_standard_cohorts(self):
        edit=self.report["switches"][0]
        edit.update(prerequisiteReadPath="UPSTREAM",videoReadPath="CACHE",action="A4_ADD_0",
                    audioUnderrunDelta=1,audioUnderrunCallbacks=[dict(callbackPhase="PREPARATION")],
                    uiWindow=dict(frames=30, overDeadline=2))
        edit["switchTiming"].update(pickerPlaylistsBeforeApply=2,pickerInitsBeforeApply=1)
        self.report.update(pacingEdits=[dict(action="PACING_ON",pacedRenders=1)],
                           pacingComparison=dict(status="INCOMPLETE"))
        out=io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        for text in ("1/2 recorded", "PACING_ON deferred 1", "UI late=2/30", "PREPARATION",
                     "Prerequisite path UPSTREAM video {'CACHE': 1}", "with playlist 1 with init 1 with video 0"):
            self.assertIn(text,out.getvalue())

    def test_build25_transfer_waste_keeps_fully_downloaded_attempts_separate(self):
        timing = self.report["switches"][0]["switchTiming"]
        timing.update(forecasts=[dict(readyLanes=3,preferNextParent=True)],
                      abandonedParents=[dict(reason="BOUNDARY_MOVED",completedNetworkBytes=600)],
                      missedCuts=[dict(reason="RENDERER_ADVANCED")])
        timing["reads"].append(dict(role="VIDEO",completed=False,discardedBodyBytes=23))
        out=io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        self.assertIn("completed network bytes 600",out.getvalue())
        self.assertIn("failed reads 23 unmeasured reads 1",out.getvalue())
        self.assertIn("RENDERER_ADVANCED",out.getvalue())
        self.assertIn("prefer next parent 1",out.getvalue())

    def test_cohorts_keep_failed_edits_and_split_directions(self):
        base = self.report["switches"][0]
        base.update(priorChannelIds=[1], activationEvidence="COLD_VIDEO_READ")
        self.report["switches"].extend([dict(base, failureReason="timeout", verdict="UNVERIFIED",
                                            handlerToMovingLayoutSubmissionMs=None), dict(base, targetFeeds=8)])
        self.report.update(plannedSwitches=3, switchAudit=dict(status="MISSED", missed=["1.motion"]))
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        self.assertIn("ADD 1->2 COLD_VIDEO_READ UNKNOWN UNKNOWN within=0/2 failed=1 n=1", out.getvalue())
        self.assertIn("ADD 1->8 COLD_VIDEO_READ", out.getvalue())
        self.assertIn("Checks 1 MISSED", out.getvalue())

    def test_exact_cut_at_lead_is_too_late(self):
        self.assertEqual(351,next_cut_ms(1569,1920,350))
        self.assertEqual(2270,next_cut_ms(1570,1920,350))
        with self.assertRaises(ValueError):
            next_cut_ms(0,0,0)

    def test_zip_deduplication_and_separation_of_observations_from_model(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "test.zip"
            with zipfile.ZipFile(path,"w") as archive:
                archive.writestr("run/test-a401-summary.json",json.dumps(self.report))
                archive.writestr("other.log","ignored")
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                analyze([*summaries(path),self.report],1920)
        report = out.getvalue()
        self.assertIn("1/2 recorded, 0/2 within app limits",report)
        self.assertIn("2 feeds 1 of 1 could fit",report)
        self.assertIn("dropped events 1",report)
        self.assertIn("VIDEO reads 3 failed 1 cache or joined 1",report)
        self.assertIn("upstreamToFirstByteMs n=1 median=150.0",report)
        self.assertIn("requestToResponseHeadersMs unknown",report)

    def test_rapid_edits_do_not_inflate_pass_count_or_turn_unknown_retirement_into_failure(self):
        self.report.update(rapidCameraStatus="INCOMPLETE", rapidCameraEdits=[dict(feeds=6)])
        self.report["switches"][0].update(activationEvidence="MIXED",videoReadPath="MIXED",
            cameraQueue=dict(submittedPtsUs=4000000))
        self.report["switches"].append(dict(operation="REMOVE", targetFeeds=1,retirementCheck="INTERMEDIATE"))
        out=io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([self.report])
        for text in ("2/2 recorded, 0/2 within app limits","0 timed observations, unresolved 1",
                     "Rapid camera edits 1 INCOMPLETE","Activation evidence MIXED","lead at selection n=1 median=3000.0"):
            self.assertIn(text,out.getvalue())

    def test_same_commit_different_apks_are_not_pooled(self):
        with self.assertRaisesRegex(ValueError,"Different APK"):
            analyze([dict(self.report,apkSha256="a"),dict(self.report,run=2,apkSha256="b")])
        out=io.StringIO()
        with contextlib.redirect_stdout(out):
            analyze([dict(self.report,appVersion="1.0.2504",apkSha256="a")])
        self.assertIn("Source example version 1.0.2504 APK SHA-256 a",out.getvalue())

    def test_incompatible_evidence_is_not_combined(self):
        for field,value in (("playbackSpeed",2),("device","other"),("sourceSha","different"),
                            ("mapMode","TRACK"), ("tower",False), ("matchedConfiguration","other"),
                            ("testSchemaVersion",1), ("bootCount",3), ("videoProtection","clear"),
                            ("route","local"), ("qualityOverrides","[]"),
                            ("clearSurfaceRequested",True)):
            with self.assertRaises(ValueError):
                analyze([self.report,dict(self.report,run=2,**{field:value})])
        with self.assertRaises(ValueError):
            analyze([self.report,dict(self.report,plannedSwitches=3)])


class PairedPickerLatencyTest(unittest.TestCase):
    def test_stopped_and_failed_edits_cannot_supply_moving_latency(self):
        manual = dict(input=dict(source="ANDROID_POINTER_DISPATCH", handlerNs=1000),
                      hasMovingRequestedEglEdge=True, firstMovingRequestedAtlasEglMs=100)
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder)/"report.zip"
            with zipfile.ZipFile(path, "w") as archive:
                archive.writestr("one.log.txt", "\n".join("SELECTION_RESULT "+json.dumps(
                    dict(manual, tapMonotonicNs=2000+i, outcome=outcome))
                    for i, outcome in enumerate(("PLAYBACK_STOPPED", "ARCHIVE_FAILED_SETUP"))))
            counts, times = runtime_evidence(path)
        self.assertEqual(1, counts["manual_ANDROID_POINTER_DISPATCH_PLAYBACK_STOPPED"])
        self.assertEqual(1, counts["manual_ANDROID_POINTER_DISPATCH_ARCHIVE_FAILED"])
        self.assertNotIn("manual_ANDROID_POINTER_DISPATCH_handler", times)

    def test_matched_median_excludes_other_inputs_and_handles_single_pass_iterator(self):
        from scripts.a401_switch_timing import PickerCohort, picker_comparison
        cohort = PickerCohort(9, 1, 1, 1, "MISSING_INPUTS", ("main","a"), ("a",), ("MASTER",),
                              (True, False, False), (720, 360), 2_000_000)
        def timing(n):
            return dict(handlerToArm=n, armToSubmission=10, handlerToSubmission=n+10)
        rows = [(cohort, "ANDROID_POINTER_DISPATCH", timing(20)),
                (cohort, "APP_SCRIPTED_HANDLER", timing(10)),
                (cohort, "APP_SCRIPTED_HANDLER", timing(12)),
                (cohort._replace(content=8), "APP_SCRIPTED_HANDLER", timing(100)),
                (cohort._replace(queued_start_us=4_000_000), "APP_SCRIPTED_HANDLER", timing(110)),
                (cohort._replace(heights=(1080, 540)), "APP_SCRIPTED_HANDLER", timing(120)),
                (cohort._replace(heights=()), "APP_SCRIPTED_HANDLER", timing(150)),
                (cohort._replace(heights=()), "ANDROID_POINTER_DISPATCH", timing(25))]
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            picker_comparison(iter(rows))
        self.assertEqual(1, output.getvalue().count("Matched scripted edits"))
        self.assertIn("Matched scripted edits 2", output.getvalue())
        self.assertIn("manualMinusMedianMs {'handlerToArm': 9.0", output.getvalue())

    def test_only_matched_conditions_and_verified_motion_can_be_compared(self):
        from scripts.a401_switch_timing import picker_latency
        row = dict(contentId=9, requestedSources=["main", "a", "b"], addedSources=["a", "b"],
                   outcome="MOVING_REQUESTED_ATLAS", hasMovingRequestedEglEdge=True,
                   tapMonotonicNs=5000000, firstMovingRequestedAtlasEglMs=2500,
                   input=dict(source="ANDROID_POINTER_DISPATCH", handlerNs=2000000,
                              touchUpDispatchToHandlerMs=1),
                   switchTiming=dict(arms=[dict(atMs=1600)],
                                     atIntent=dict(visibleCount=1, installedCount=1, playbackSpeed=1),
                                     verifiedReadinessAtActivation=dict(state="MISSING_INPUTS",
                                                                       incomingSupply=["VIDEO", "MASTER"])))
        cohort, _, times = picker_latency(row)
        self.assertEqual(times, dict(upToHandler=1, handlerToArm=1603,
                                     armToSubmission=900, handlerToSubmission=2503))
        remote = dict(row, input=dict(row["input"], source="ANDROID_KEY_DISPATCH", remoteKeyUpDispatchToHandlerMs=0.5))
        self.assertEqual((cohort, "ANDROID_KEY_DISPATCH", dict(times, upToHandler=0.5)), picker_latency(remote))
        row["input"]["source"] = "APP_SCRIPTED_HANDLER"
        self.assertEqual(cohort, picker_latency(row)[0])
        self.assertNotEqual(cohort, picker_latency(dict(row, contentId=10))[0])
        self.assertIsNone(picker_latency(dict(row, hasMovingRequestedEglEdge=False)))
        row["switchTiming"]["verifiedReadinessAtActivation"]["incomingSupply"] = ["RESIDENT", "RESIDENT"]
        self.assertNotEqual(cohort, picker_latency(row)[0])
        row["switchTiming"]["arms"] = [dict(atMs=3000)]
        self.assertIsNone(picker_latency(row))
