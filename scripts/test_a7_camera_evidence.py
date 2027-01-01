import json
import unittest
from a7_camera_evidence import report, camera_runs


class CameraEvidenceTest(unittest.TestCase):
    def test_natural_cast_motion_keeps_only_consistent_sender_evidence(self):
        receipt = dict(request=3, epoch=1, revision=4, route="GRANDVISOR_CAST", drivers="4,44",
                       detectedNs=100, senderDispatchNs=200, senderReceiptNs=500,
                       evidence="RECEIVER_MOTION_UPPER_BOUND")
        def line(**changes):
            return "tag: A12_NATURAL_RECEIVER " + json.dumps(dict(receipt, **changes))
        result = report([
            "=== PITWALL_CAPTURE id=123-456 segment=1 ===",
            line(), line(private="https://private.invalid"), line(request=6, epoch=True),
            line(request=7, senderReceiptNs=199), line(request=8, drivers="4,4"),
            line(request=9), line(request=9, revision=7), line(request=9),
            "=== CONTEXT FROM PRIOR SEGMENTS", line(request=10), "=== END CONTEXT",
            "=== PITWALL_CAPTURE id=123-457 segment=1 ===", line(senderReceiptNs=600),
            line(route="GOOGLE_CAST"), line(route="PHONE"),
        ])
        self.assertEqual([400, 400, 500], sorted(r["upperBoundNs"] for r in result["naturalDirectorReceiver"]))
        self.assertEqual({"GRANDVISOR_CAST", "GOOGLE_CAST"}, {r["route"] for r in result["naturalDirectorReceiver"]})
        self.assertTrue(all(r["evidence"] == "RECEIVER_MOTION_UPPER_BOUND" for r in result["naturalDirectorReceiver"]))
        self.assertNotIn("private", str(result))
        self.assertEqual(4, result["otherRecords"]["malformedNaturalReceiverReceipts"])
        self.assertEqual(1, result["otherRecords"]["conflictingNaturalReceiverReceipts"])
        self.assertEqual({}, result["groups"])

    def test_natural_cast_origin_needs_every_lane_and_precedes_dispatch(self):
        core = dict(request=3, epoch=1, revision=4, route="GRANDVISOR_CAST", drivers="4,44",
                    detectedNs=100, senderDispatchNs=200, senderReceiptNs=500,
                    evidence="RECEIVER_MOTION_UPPER_BOUND")
        video = dict(requestId=2, completedMs=77, bytes=1024, relayResourceId="private")
        origin = dict(outputVersion=5, lane=1, requestId=9, bytes=200,
                      beginNs=105, endNs=180, protocol="DASH")
        matching = [origin, dict(origin, lane=2, requestId=10)]
        def parse(reads, **changes):
            row = dict(core, videoRead=video, originReads=reads)
            row.update(changes)
            result = report(["A12_NATURAL_RECEIVER " + json.dumps(row)])
            return result["naturalDirectorReceiver"][0]
        self.assertEqual(matching, parse(matching)["originReads"])
        self.assertNotIn("private", str(parse(matching)))
        for invalid in ([origin], [origin, origin], [origin, dict(matching[1], outputVersion=6)],
                        [origin, dict(matching[1], endNs=201)]):
            self.assertNotIn("originReads", parse(invalid))
        self.assertNotIn("originReads", parse(matching, route="GOOGLE_CAST"))

    def test_correlated_read_failures_and_receiver_evidence_are_distinct(self):
        data = report(["A11_READ_FAILURE source=DISPATCH failureId=2",
                       "A7_OVERLAP lane=2 failureId=2", "A7_OVERLAP lane=2 failureId=3",
                       "A11_LANE action=SUBMITTED", "A11_LANE action=MOVING",
                       "A11_RECEIVER_SAMPLE drops=-1 underruns=-1 sameDecoder=null",
                       "A11_RECEIVER_SAMPLE drops=1 underruns=0 sameDecoder=true"])
        counts = data["deliveryLogCounts"]
        self.assertEqual(3, counts["failureReports"])
        self.assertEqual(2, counts["distinctFailureCauses"])
        self.assertEqual(1, counts["laneMoving"])
        self.assertEqual(2, counts["receiverDrawIntervals"])
        self.assertEqual(1, counts["receiverDrawWarnings"])

    def test_partial_pairs_do_not_become_whole_edit_or_receiver_evidence(self):
        rows = [dict(controller="DIRECTOR", laneConfirmationMs=v)
                for v in ([460, 635], [220, None], [0, False], [5] * 10)]
        def run(sender):
            return camera_runs({("OBSERVE", "PHONE", False, False, sender, 7): rows})[0]
        self.assertEqual(run(False)["multiCameraObservations"],
                         {"DIRECTOR": dict(edits=2, requested=4, missing=1, lastSideMs=[635, None])})
        self.assertEqual(run(True)["multiCameraObservations"], {})
        self.assertEqual(run(False)["qualifiedWithPreparation"]["moving"], 0)

    def test_one_press_suite_preserves_final_status_and_omits_untrusted_fields(self):
        def suite(state):
            phases=("COLD","RANGE","METADATA","PREPARED","INDEXED","ORDINARY","GRID","MANUAL","DIRECTOR")
            entries=[dict(step=p,status="NO_SAMPLE",detail="private") for p in phases]
            return "A7_SUITE "+json.dumps(dict(id=3,state=state,route="TV",live=False,secure=False,remote=False,
                sampleWarnings=1,interruptions=0,steps=entries))
        data=report([suite("RUNNING"),suite("FINISHED"),suite("RUNNING"),"A7_SUITE {}",
            "A7_DISPATCH stage=CHOICE driver=4 dispatchMs=9","A7_DISPATCH stage=APPLY result=IN_FLIGHT",
            "CAMERA_EARLY_INPUT parallelInit=true","CAMERA_CACHE_RESIDENT handoff=true"])
        row,=data["automaticSuites"]
        self.assertEqual("FINISHED",row["state"])
        self.assertEqual(9,row["ended"])
        self.assertEqual("NO_SAMPLE",row["steps"]["DIRECTOR"])
        self.assertNotIn("private",str(data))
        self.assertEqual(1,data["otherRecords"]["malformedSuite"])
        for name in ("dispatch","requestAtChoice","reusedActiveRequest","initOverlap","handoffLease"):
            self.assertEqual(1,data["deliveryLogCounts"][name])

    def test_prebuild_reports_staging_and_binding_without_inferring_motion(self):
        logs = ["A7_PREBUILD result=STAGED sequence=9 feeds=3 rows=96 precomputeUs=4520",
                "A7_PREBUILD result=ADOPTED sequence=9 feeds=3 bindUs=19 private=redactme",
                "A7_PREBUILD result=MISS sequence=10 feeds=3 bindUs=21",
                "A7_PREBUILD result=STAGED sequence=9 feeds=3 rows=97 precomputeUs=4550"]
        data = report(logs)
        self.assertEqual({"STAGED": 1, "ADOPTED": 1, "MISS": 1}, data["prebuiltCuts"]["counts"])
        self.assertEqual(96, data["prebuiltCuts"]["recent"][0]["rows"])
        self.assertEqual(19, data["prebuiltCuts"]["recent"][1]["bindUs"])
        self.assertEqual(1, data["otherRecords"]["malformedPrebuild"])
        self.assertNotIn("redactme",str(data))
        self.assertIsNone(data["experiments"])

    def test_metadata_activation_is_qualified_by_actual_prerequisite_receipts(self):
        pick = dict(controller="PICKER", category="FRESH_NETWORK", history="UNSEEN_IN_EPOCH",
                    missing="PLAYLIST", motionMs=600, withPreparationMs=850, steady=True, verified=True,
                    qualification="VERIFIED", prerequisites="CACHE_BEFORE_CHOICE")
        output, = camera_runs({("METADATA", "PHONE", False, False, False, 9): [
            pick, dict(pick, prerequisites="JOINED", qualification="METADATA_ONLY_UNVERIFIED")]})
        self.assertEqual(1, output["qualifiedBySource"]["PICKER/FRESH_NETWORK"]["under700"])
        self.assertEqual({"CACHE_BEFORE_CHOICE": 1, "JOINED": 1}, output["prerequisiteEvidence"])
        self.assertEqual(1, output["qualifications"]["METADATA_ONLY_UNVERIFIED"])

    def test_experiment_rotation_and_sender_isolation(self):
        def row(route, n):
            pick = dict(controller="DIRECTOR",category="FRESH_NETWORK",motionMs=680,
                        withPreparationMs=1100,steady=True,verified=True)
            return "A7_EXPERIMENT " + json.dumps(dict(mode="OBSERVE",route=route,run=5,
                   secure=False,live=True,remote=False,picks=[pick]*n))
        data = report(["=== CONTEXT FROM PRIOR SEGMENTS",row("TV",3),"=== END CONTEXT",
                       row("GOOGLE",1),row("TV",1),row("TV",3),"A7_EXPERIMENT broken"])
        self.assertEqual(2,len(data["experiments"]))
        for exp in data["experiments"]:
            local = exp["route"] == "TV"
            self.assertEqual(3 if local else 0,exp["qualifiedBySource"]["DIRECTOR/FRESH_NETWORK"]["under700"])
            self.assertEqual(0,exp["qualifiedWithPreparation"]["under1000"])
            self.assertEqual(3 if local else 0,exp["qualifiedWithPreparation"]["moving"])
        self.assertEqual(1,data["otherRecords"]["malformedExperiment"])

    def test_cold_manual_and_director_need_their_own_network_proof(self):
        pick = dict(controller="DIRECTOR", category="FRESH_NETWORK", motionMs=610, prepMs=0,
                    history="UNSEEN_IN_EPOCH", missing="MASTER", withPreparationMs=610, coldCamera=True, steady=True, verified=True)
        rows = [pick, dict(pick, coldCamera=False), dict(pick, prepMs=12),
                dict(pick, controller="PICKER", motionMs=3493, withPreparationMs=3493)]
        def log(route):
            return "A7_EXPERIMENT " + json.dumps(dict(mode="OBSERVE", route=route, run=3,
                    secure=False, live=False, remote=False, picks=rows))
        for trial in report([log("PHONE"), log("GOOGLE")])["experiments"]:
            groups = trial["coldByController"]
            if trial["senderOnly"]:
                self.assertEqual({}, groups)
                continue
            self.assertEqual(1, groups["DIRECTOR"]["attempts"])
            self.assertEqual(int(trial["route"] == "PHONE"), groups["DIRECTOR"]["under700Continuous"])
            self.assertEqual(0, groups["PICKER"]["under700Continuous"])

    def test_cold_requires_matched_post_selection_receipts_and_excludes_preparation(self):
        def pick(proven, prep=0):
            return dict(controller="PICKER",category="FRESH_NETWORK",motionMs=550,
                        history="UNSEEN_IN_EPOCH",missing="MASTER",withPreparationMs=550+prep,verified=True,steady=True,coldCamera=proven,prepMs=prep)
        import json
        line = "A7_EXPERIMENT " + json.dumps(dict(mode="COLD",route="PHONE",run=3,
            secure=False,live=False,remote=False,picks=[pick(True),pick(False),pick(True,10)]))
        data=report([line, "A7_CATCH_UP stage=QUEUE_RETAINED edit=MANUAL",
                     "A7_CATCH_UP stage=QUEUE_FORMAT_STAGED edit=DIRECTOR",
                     "A7_CATCH_UP stage=QUEUE_REPLACED edit=DIRECTOR"])
        run=data["experiments"][0]
        self.assertEqual(3,run["attempts"])
        self.assertEqual(1,run["qualifiedWithPreparation"]["under700"])
        self.assertEqual(1,data["decoderStagesByEdit"]["DIRECTOR"]["QUEUE_FORMAT_STAGED"])
        self.assertEqual(1,data["decoderStagesByEdit"]["DIRECTOR"]["QUEUE_REPLACED"])
        self.assertEqual(1,data["decoderStagesByEdit"]["MANUAL"]["QUEUE_RETAINED"])

    def test_reserve_events_are_not_replacement_or_delivery(self):
        data = report(["A7_CATCH_UP stage=RESERVE_CONTROL edit=MANUAL code=-2",
                       "A7_CATCH_UP stage=RESERVE_CONTROL edit=MANUAL code=-3",
                       "A7_CATCH_UP stage=RESERVE_CONTROL edit=MANUAL code=-7",
                       "A7_CATCH_UP stage=RESERVE_FORMAT_STAGED edit=DIRECTOR"])
        stages = data["decoderStagesByEdit"]
        self.assertEqual(3, stages["MANUAL"]["RESERVE_CONTROL"])
        for key in ("outputFormatChanged", "outputBuffersChanged", "unknownControl"):
            self.assertEqual(1, stages["MANUAL"][key])
        self.assertEqual(1, stages["DIRECTOR"]["RESERVE_FORMAT_STAGED"])
        self.assertNotIn("QUEUE_REPLACED", stages["DIRECTOR"])

    def test_indexed_and_ordinary_clocks_remain_separate_across_rotations(self):
        def sample(duration, mode="INDEXED", route="screen=TV senderOnly=false",
                   qualified="true", category="FRESH_NETWORK"):
            return (f"A7_CATCH_RESULT id=3 category={category} ms=600 fromChoiceMs={duration} "
                    f"steady=true under700={qualified} freshUnder1000={qualified} {route} mode={mode}")
        summary = "A7_CATCH_SUMMARY attempts=8 committed=1 fresh=7 under700=0 under1000=1"
        data = report([sample(700), sample(1000), sample(651,qualified="false"),
                       sample(340,category="MOVING"), sample("null"), sample(671,"PRODUCTION"),
                       sample(490,route="screen=PHONE senderOnly=true"),
                       "=== CONTEXT FROM PRIOR SEGMENTS", sample(304), "=== END CONTEXT",
                       summary, summary+" mode=INDEXED", summary+" mode=PRODUCTION",
                       sample(3493,"COLD",qualified="false")+" coldCamera=true",
                       sample("null","COLD")+" coldCamera=true",
                       summary+" mode=COLD"])
        rows = data["freshChoiceToMotionMs"]
        self.assertEqual(rows["INDEXED/TV"]["attempts"],4)
        self.assertEqual(rows["INDEXED/TV"]["unconfirmed"],1)
        self.assertEqual(rows["INDEXED/TV"]["under700Continuous"],0)
        self.assertEqual(rows["INDEXED/TV"]["under1000Continuous"],1)
        self.assertEqual(rows["INDEXED/SENDER"]["attempts"],1)
        self.assertEqual(rows["INDEXED/SENDER"]["under700Continuous"],0)
        self.assertEqual(rows["COLD/TV"]["attempts"],2)
        self.assertEqual(rows["COLD/TV"]["unconfirmed"],1)
        self.assertEqual(rows["COLD/TV"]["under700Continuous"],0)
        self.assertEqual(data["trialsByMode"]["COLD"]["attempts"],8)
        self.assertEqual(rows["PRODUCTION/TV"]["under700Continuous"],1)
        self.assertEqual(data["trialsByMode"]["LEGACY"]["attempts"],8)
        self.assertEqual(data["trialsByMode"]["PRODUCTION"]["attempts"],8)
        self.assertEqual(data["trialsByMode"]["INDEXED"]["attempts"],8)

    def test_raw_cold_requires_explicit_proof_and_keeps_unconfirmed_attempts(self):
        def sample(duration, evidence="", category="FRESH_NETWORK", route="screen=PHONE senderOnly=false"):
            return (f"A7_CATCH_RESULT id=42 mode=COLD category={category} fromChoiceMs={duration} "
                    f"steady=true under700=true freshUnder1000=true {route} {evidence}")
        result = report([sample(530, "coldCamera=true"), sample("null", "coldCamera=true"),
                         sample(80, "coldCamera=false"), sample("null", "coldCamera=false"),
                         sample(41), sample("null"), sample(25, "coldCamera=unknown"),
                         sample(120, "coldCamera=true", category="UNVERIFIED"),
                         sample(20, "coldCamera=true", route=""),
                         sample(100, "coldCamera=true", route="screen=TV senderOnly=true")])
        rows = result["freshChoiceToMotionMs"]
        cold = rows["COLD/PHONE"]
        self.assertEqual((2, 1, 530, 1, 1), (cold["attempts"], cold["unconfirmed"], cold["medianMs"],
                                            cold["under700"], cold["under700Continuous"]))
        self.assertEqual(0, rows["COLD/SENDER"]["under700Continuous"])
        self.assertEqual({
            "NOT_COLD/PHONE": {"attempts": 2, "unconfirmed": 1},
            "UNVERIFIED/PHONE": {"attempts": 4, "unconfirmed": 1},
            "UNVERIFIED/UNKNOWN": {"attempts": 1, "unconfirmed": 0},
        }, result["coldTrialExclusions"])

    def test_ended_events_account_for_already_open_tiles_and_exclude_discontinuities(self):
        rows = [f"DIRECTOR_EVENT_COVERAGE view=PIT_STOPS firstTogetherMs={first} reason={reason} "
                "route=PHONE protected=false live=false" for first,reason in
                [(0,"ENDED"),(810,"ENDED"),("null","ENDED"),("null","DISCONTINUITY")]]
        result = report(rows)
        self.assertEqual(result["directorEndedEvents"]["PHONE/false/false"]["PIT_STOPS"],
                         dict(ended=3,shownTogether=2,firstTogetherMedianMs=405))
        self.assertEqual(result["directorInterruptedEvents"], {"PHONE/false/false":1})

    def test_receiver_audio_configuration_is_distinct_from_counter_evidence(self):
        result = report([
            "A11_RECEIVER_SAMPLE route=GOOGLE audioEvidence=CONFIGURATION_ONLY scope=DRAW_INTERVAL",
            *[f"A11_PAIRED_CAMERA_REPLACEMENT audioHealthy={state} scope=DRAW_INTERVAL"
              for state in ("true", "false", "null")],
        ])["deliveryLogCounts"]
        for key in ("receiverAudioConfigurationOnly", "pairedCameraAudioStable",
                    "pairedCameraAudioCounterChange", "pairedCameraAudioUnmeasured"):
            self.assertEqual(1, result[key])

    def test_baked_decoder_evidence_keeps_producer_and_receiver_independent(self):
        counts = report([
            "A11_BAKED_INTERVAL route=PAIRED producerDecodersAtReceipt=null receiverDecoders=1",
            "A11_BAKED_INTERVAL route=GOOGLE producerDecodersAtReceipt=1 receiverDecoders=null",
        ])["deliveryLogCounts"]
        for side in ("Producer", "Receiver"):
            self.assertEqual(1, counts[f"baked{side}DecoderCountObserved"])
            self.assertEqual(1, counts[f"baked{side}DecoderCountUnknown"])

    def test_director_coverage_preserves_injected_natural_and_legacy_origin(self):
        base = ("DIRECTOR_EVENT_COVERAGE view=PIT_STOPS firstTogetherMs=120 reason=ENDED "
                "route=GRANDVISOR protected=false live=false")
        result = report([base, base + " injected=true", base + " injected=false"])
        self.assertEqual(result["directorEventsByOrigin"]["GRANDVISOR/false/false"], {
            origin: {"ended": 1, "shownTogether": 1} for origin in ("UNKNOWN", "INJECTED", "NATURAL")
        })

    def test_automatic_camera_delay_separates_closes_reveals_and_batches_across_rotation(self):
        def edit(n, installed, ms):
            return "SELECTION_RESULT " + json.dumps({
                "input": {"source": "DIRECTOR_VIEW_BATTLE_PAIR"},
                "outcome": "MOVING_REQUESTED_ATLAS",
                "switchTiming": {"atIntent": {"incomingCount": n, "incomingAlreadyInstalled": installed}},
                "a7": {"confirmedMs": ms, "continuityObserved": True}})
        result = report([edit(0,0,35),edit(1,1,41),edit(1,0,1871),
                         "=== CONTEXT FROM PRIOR SEGMENTS ===", edit(1,0,1871),
                         "=== END CONTEXT ===",edit(2,0,1956),edit(2,1,2312),edit(2,2,45)])
        groups = result["groups"]
        self.assertEqual(groups["directorNoIncoming"]["moving"], 1)
        self.assertEqual(groups["directorInstalled"]["moving"], 2)
        self.assertEqual(groups["directorAbsent"]["attempts"], 1)
        self.assertEqual(groups["directorAbsent"]["under700"], 0)
        self.assertEqual(groups["directorAbsentBatch"]["medianMs"], 1956)
        self.assertEqual(groups["directorMixedBatch"]["medianMs"], 2312)
        self.assertNotIn("verifiedNetwork", groups)

    def test_capacity_masks_never_count_as_actual_omissions_or_continuity(self):
        result = report([
            "A7_CATCH_UP stage=PREPARED group=379 edit=MANUAL trailN=63 depYes=63 skippedDepYes=62 skipped=62",
            "A7_CATCH_UP stage=COMMITTED group=379 edit=MANUAL skipped=28",
            "A7_CATCH_UP stage=EARLY_SWAP group=379 edit=DIRECTOR",
            "A7_CATCH_UP stage=NORMAL_SWAP group=380",
            "A7_CATCH_UP stage=PREPARED edit=COMPARISON trailN=bad",
        ])
        groups = result["decoderStagesByEdit"]
        self.assertEqual(groups["MANUAL"]["hiddenSkippedAtCommit"], 28)
        self.assertEqual(groups["MANUAL"]["depYes"], 63)
        self.assertEqual(groups["DIRECTOR"], {"EARLY_SWAP": 1})
        self.assertEqual(groups["LEGACY"], {"NORMAL_SWAP": 1})
        self.assertEqual(groups["COMPARISON"], {"PREPARED": 1})
        self.assertIsNone(result["previousKeyframe"])
        self.assertEqual(result["groups"], {})

    def test_pending_is_a_requested_driver_even_if_motion_follows(self):
        event = ("DIRECTOR_READINESS view=OVERTAKES epoch=2 eventUtc=100 drivers=4,81 "
                 "route=TV protected=false live=false remote=false driver=4 ")
        groups = report([event+"state=PENDING",event+"state=MOVING height=270"])["movingAtDetection"]["groups"]
        self.assertEqual(groups["all"]["requested"],1)
        self.assertEqual(groups["TV/false/false/false"]["PENDING"],1)
        self.assertEqual(groups["all"]["movingPercent"],0)

    def test_first_readiness_preserves_unavailable_and_separates_routes(self):
        shared = "DIRECTOR_READINESS view=OVERTAKES epoch=2 eventUtc=100 drivers=4,81 "
        phone = shared + "route=PHONE protected=false live=false remote=false "
        tv = shared + "route=GRANDVISOR protected=true live=true remote=true "
        rows = [phone+"driver=4 state=COMPRESSED",phone+"driver=4 state=MOVING height=270",
                phone+"driver=81 state=MOVING height=270",tv+"driver=4 state=VISIBLE",
                tv+"driver=81 state=NO_OFFER",tv+"driver=1 state=MOVING height=270"]
        groups = report(rows)["movingAtDetection"]["groups"]
        self.assertEqual(groups["all"]["requested"],3)
        self.assertEqual(groups["all"]["movingPercent"],33.33)
        self.assertEqual(groups["all"]["moving270"],1)
        self.assertEqual(groups["PHONE/false/false/false"]["movingPercent"],50)
        self.assertEqual(groups["GRANDVISOR/true/true/true"]["movingPercent"],0)
        self.assertIsNone(report([tv+"driver=4 state=VISIBLE"])["movingAtDetection"]["groups"]["all"]["movingPercent"])
        self.assertIsNone(report([])["movingAtDetection"])

    def test_ambiguous_and_unconfirmed_stay_in_denominator(self):
        def row(known, category, ms, steady):
            return "SELECTION_RESULT " + json.dumps({
                "outcome": "MOVING_REQUESTED_ATLAS" if ms is not None else "CANCELLED",
                "switchTiming": {"atIntent":{"incomingCount":1,"incomingAlreadyInstalled":known},
                                 "boundaries":[{"stage":"INTENT","minimumWaitMs":700}]},
                "a7":{"category":category,"confirmedMs":ms,"continuityObserved":steady}})
        out = report([row(1,"MOVING",55,True), row(0,"UNVERIFIED",70,True),
                      row(0,"FRESH_NETWORK",700,True),row(0,"FRESH_NETWORK",250,False),
                      row(0,"UNVERIFIED",None,True)])
        self.assertEqual(out["groups"]["absent"]["attempts"],4)
        self.assertEqual(out["groups"]["absent"]["unconfirmed"],1)
        self.assertEqual(out["groups"]["verifiedNetwork"]["under700Continuous"],0)
        self.assertEqual(out["groups"]["verifiedNetwork"]["under1000Continuous"],1)
        self.assertEqual(out["groups"]["verifiedNetwork"]["firstUnreadAtOrAfter700"],2)
        self.assertIsNone(out["observedSessionFlags"])

    def test_prepared_metadata_and_normal_cuts_do_not_count_as_recovery(self):
        def pick(stage, category="FRESH_NETWORK"):
            return "SELECTION_RESULT " + json.dumps({
                "outcome": "MOVING_REQUESTED_ATLAS",
                "switchTiming": {"atIntent":{"incomingCount":1, "incomingAlreadyInstalled":0},
                                 "verifiedReadinessAtActivation":{"incomingSupply":[stage]}},
                "a7":{"category":category,"confirmedMs":840,"continuityObserved":True}})
        out = report([pick("MASTER"), pick("VIDEO"), pick("VIDEO","PREPARED"),
                      "A7_PRIOR group=366 stage=INDEXED slackMs=790",
                      "A7_CATCH_SUMMARY attempts=2 committed=1 earlier=0 fresh=2 under700=0 "
                      "under1000=2 recoveredUnder1000=0"])
        self.assertEqual(out["groups"]["networkMissingMaster"]["attempts"], 1)
        self.assertEqual(out["groups"]["networkMissingVideo"]["attempts"], 1)
        self.assertEqual(out["previousKeyframe"]["under1000"], 2)
        self.assertEqual(out["previousKeyframe"]["recoveredUnder1000"], 0)
        self.assertEqual(out["priorStages"], {"INDEXED": 1})

    def test_codec_submission_is_not_display_proof(self):
        evidence = report(["A7_SESSION reason=SAMPLE submittedOnly=1 clockMissing=0"])
        self.assertIn("submittedOnly", evidence["observedSessionFlags"])

    def test_session_counters_are_cumulative_and_keep_unknowns(self):
        out = report(["A7_SESSION reason=SAMPLE betweenDrops=1"]*2 +
                     ["A7_TRIALS planned=4 attempted=3 confirmed=2 fresh=1 under700Continuous=0 under1000Continuous=1"])
        self.assertEqual(out["observedSessionFlags"],["betweenDrops","missingFields"])
        self.assertEqual(out["phoneCheck"]["attempted"],3)

    def test_simultaneous_pairs_require_a_joint_receipt_for_each_full_set(self):
        rows = [
            "DIRECTOR_VIEW_DETECTED view=BATTLE_PAIR drivers=4,81 epoch=3 eventUtc=100",
            "DIRECTOR_VIEW_DETECTED view=BATTLE_PAIR drivers=4,16 epoch=3 eventUtc=100",
            "DIRECTOR_CAMERA_SUBMITTED view=BATTLE_PAIR driver=4 epoch=3 eventUtc=100",
            "DIRECTOR_CAMERA_SUBMITTED view=BATTLE_PAIR driver=16 epoch=3 eventUtc=100",
            "DIRECTOR_VIEW_SUBMITTED view=BATTLE_PAIR drivers=81,4 epoch=3 eventUtc=100",
            "DIRECTOR_VIEW_SUBMITTED view=BATTLE_PAIR drivers=4,16 epoch=4 eventUtc=100",
            "DIRECTOR_VIEW_DETECTED view=OVERTAKES drivers=16 epoch=4 eventUtc=100",
            "DIRECTOR_VIEW_SUBMITTED view=OVERTAKES drivers=16 epoch=4 eventUtc=100",
        ]
        views = report(rows + rows)["directorCoverage"]["views"]
        self.assertEqual(views["BATTLE_PAIR"], dict(detected=2, submittedTogether=1, individualOnly=1))
        self.assertEqual(views["OVERTAKES"], dict(detected=1, missingOpponent=1))

    def test_exit_hold_and_retries_do_not_count_as_new_visits(self):
        rows = [
            "DIRECTOR_PIT_REQUEST driver=14 epoch=1 enteredUtc=20",
            "DIRECTOR_PIT_REQUEST driver=14 epoch=1 enteredUtc=20",
            "DIRECTOR_PIT_SUBMITTED driver=14 epoch=1 enteredUtc=20",
            "DIRECTOR_PIT_SUBMITTED driver=14 epoch=1 enteredUtc=20",
            "DIRECTOR_PIT_REQUEST driver=14 epoch=1 enteredUtc=50",
            "DIRECTOR_PIT_FIELD epoch=1 count=6 drivers=14,4,81,16,10,12",
            "DIRECTOR_RELEASE view=PIT_STOPS driver=14 epoch=1 submittedMs=null",
            "DIRECTOR_RELEASE view=PIT_STOPS driver=14 epoch=1 submittedMs=1999",
            "DIRECTOR_RELEASE view=PIT_STOPS driver=16 epoch=1 submittedMs=2000",
        ]
        d = report(rows)["directorCoverage"]
        self.assertEqual((d["pitRequests"],d["requestedVisits"],d["visitsWithSubmission"]),(3,2,1))
        self.assertEqual((d["duplicatePitSubmissions"],d["peakReportedPitField"]),(1,6))
        self.assertEqual((d["releasedCameraSamples"],d["submittedUnderTwoSeconds"]),(2,1))
        self.assertIsNone(report(rows[:3])["directorCoverage"]["submittedUnderTwoSeconds"])

    def test_missing_result_keeps_raw_preflight_evidence_without_inventing_motion(self):
        rows = ["12605 12605 I PitwallPlanT: SELECTION_BEGIN id=120 origin=DIRECTOR_PIT_OPEN",
                "12605 12605 I PitwallPlanT: SELECTION_ERROR id=120 stage=PREFLIGHT cause=Unavailable",
                "22222 22222 I PitwallPlanT: SELECTION_ERROR id=120 stage=PREFLIGHT cause=Unavailable"]
        out = report(rows + rows)
        self.assertEqual(out["directorCoverage"]["rawPitPreflightErrors"],1)
        self.assertEqual(out["directorCoverage"]["rawPreflightErrors"],1)
        self.assertEqual(out["groups"],{})


class DeliveryEvidenceTest(unittest.TestCase):
    def test_no_credit_for_refetch_sender_legacy_or_exact_boundary(self):
        pick = dict(controller="PICKER", category="FRESH_NETWORK", motionMs=699, prepMs=0,
                    firstByteMs=442, readMs=42, missing="MASTER", history="UNSEEN_IN_EPOCH",
                    withPreparationMs=699, coldCamera=True, steady=True, verified=True)
        picks = [pick, dict(pick, motionMs=700), dict(pick, history="REFETCH"), dict(pick, history="UNKNOWN")]
        picks.extend([dict(pick, prepMs=False), dict(pick, missing="VIDEO"),
                      {k:v for k,v in pick.items() if k != "history"}])
        def checkpoint(route):
            return "A7_EXPERIMENT " + json.dumps(dict(mode="OBSERVE", route=route, run=7, secure=False,
                live=False, remote=route=="GOOGLE", picks=picks, receiverLayouts=2, lastReceiverMs=402))
        data = report([checkpoint("PHONE"), checkpoint("GOOGLE"), checkpoint("GOOGLE"),
                       "A7_ASSEMBLY sequence=8 incumbentRows=96 firstBatch=2", "A7_ASSEMBLY incumbentRows=0",
                       "A7_TRANSPORT arm=Range result=RANGE_VERIFIED prefixMs=53", "CAMERA_CACHE_RESIDENT rolling=true"])
        self.assertEqual([2], [v["layouts"] for v in data["receiverLayoutOnly"]])
        self.assertEqual(1, data["deliveryLogCounts"]["existingRowsRewrittenEarly"])
        self.assertEqual(2, data["deliveryLogCounts"]["firstAssembly"])
        self.assertEqual(1, data["deliveryLogCounts"]["rangeVerified"])
        self.assertEqual(1, data["deliveryLogCounts"]["rollingStore"])
        for run in data["experiments"]:
            if run["senderOnly"]:
                self.assertFalse(run["firstUseByController"])
                continue
            group = run["firstUseByController"]["PICKER/UNSEEN_IN_EPOCH/COLD"]
            self.assertEqual(2, group["choiceToMotion"]["attempts"])
            self.assertEqual(1, group["choiceToMotion"]["under700Continuous"])
            self.assertEqual(442, group["choiceToFirstByte"]["p95Ms"])
            self.assertEqual(2, run["coldByController"]["PICKER"]["attempts"])

class A11RegressionTest(unittest.TestCase):
    def test_early_camera_metadata_is_measured_separately_from_body_reuse(self):
        counts = report([
            "A7_DISPATCH stage=CHOICE driver=4 parent=-1 dispatchMs=9",
            "A7_DISPATCH stage=DETECTION driver=55 parent=1000 dispatchMs=10",
            "A7_DISPATCH stage=APPLY result=PREREQUISITES_IN_FLIGHT",
        ])["deliveryLogCounts"]
        self.assertEqual(2, counts["dispatch"])
        self.assertEqual(1, counts["prerequisitesDispatch"])
        self.assertEqual(1, counts["reusedActivePrerequisites"])
        self.assertNotIn("reusedActiveRequest", counts)

    def test_baseline_summaries_keep_scripted_and_ordinary_distinct(self):
        from a7_camera_evidence import cohort
        for times, expected in (
            ([2405, 2031, 1750, 1449], 1890.5),
            ([3593, 1706, 3729, 4826], 3661),
            ([1441, 1342], 1391.5),
            ([1339, 1069], 1204),
            ([1735, 1192], 1463.5),
            ([1109, 1828], 1468.5),
        ):
            group = cohort([(t, True, None) for t in times] + [(None, False, None)])
            self.assertEqual(expected, group["medianMs"])
            self.assertEqual(len(times), group["atLeast1000"])
            self.assertEqual(1, group["unconfirmed"])
            self.assertEqual(0, group["under700"])

    def test_admission_and_submission_are_not_confirmations(self):
        rows = ["A7_CUT group=9 progressive=true late=false",
                "A11_SUBMISSION trace=1 cutUs=12 epoch=55 outcome=SUPERSEDED",
                "A11_SUBMISSION trace=2 cutUs=50 epoch=null outcome=MOVING_REQUESTED_ATLAS",
                "A11_WORKER driver=4 state=GRANTED elapsedMs=17",
                "CAST_SCENE_EARLY_RETRY route=GOOGLE revision=15",
                "CAST_SCENE_EARLY_RETRY route=GOOGLE revision=-1",
                "=== CONTEXT FROM PRIOR SEGMENTS",
                "A11_SUBMISSION trace=2 cutUs=50 epoch=null outcome=MOVING_REQUESTED_ATLAS"]
        counts = report(rows)["deliveryLogCounts"]
        self.assertEqual(1, counts["progressiveArmed"])
        self.assertEqual(1, counts["progressiveSubmitted"])
        self.assertNotIn("progressiveMovingAtlas", counts)
        self.assertEqual(1, counts["ordinaryMovingAtlas"])
        self.assertEqual(1, counts["workerGranted"])
        self.assertEqual(1, counts["googleSceneEarlyRetries"])
        self.assertNotIn("receiverDrawIntervals", counts)
