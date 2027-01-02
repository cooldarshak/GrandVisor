import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from a12_qualification import LOSS_COUNTERS, assess, load, summarize, timeline


class RemovalIdentityTests(unittest.TestCase):
    def test_exact_contraction_requires_matching_frame_pair(self):
        from a12_qualification import removed_windows_match
        row = dict(intent=3, expectedRemovedIds=[4], feedCount=2)
        receipt = dict(intent=3, before=[2, 3, 4], visible=[2, 3], removed=[4],
                       firstNs=100, secondNs=160, atlasGeneration=9)
        report = dict(firstMovingAtlasGeneration=9, firstMovingNs=100, confirmedMovingNs=160)
        self.assertTrue(removed_windows_match(row, dict(report, removal=receipt)))
        for change in [dict(intent=5), dict(removed=[3]), dict(visible=[2, 2]), dict(before=[2, 4]),
                       dict(secondNs=161), dict(atlasGeneration=8), dict(visible=[2, 3, 4])]:
            self.assertFalse(removed_windows_match(row, dict(report, removal=dict(receipt, **change))))


def attempt(duration, index=1, category="FRESH_NETWORK"):
    start = 9_000_000_000_000_000
    return dict(index=index, feedCount=1, experiment="E4", arm="MATCHED", intent=index, intentNs=start, prepNs=0,
                requestedHeight=540, actualHeight=540, elapsedNs=duration, state="OBSERVED", initiated=True,
                report=dict(intent=index, dropped=0, clock="MONOTONIC", frameEvidenceScope="EGL_COMPOSITOR_TIMESTAMP",
                            firstMovingCodecEpoch=1, firstMovingAtlasGeneration=2,
                            feeds=[dict(source="main", codecEpoch=1, atlasGeneration=2,
                                        firstNs=start+100, secondNs=start+duration)],
                            outcome="MOVING_REQUESTED_ATLAS", firstMovingCodecPtsUs=20, confirmedMovingCodecPtsUs=40,
                            tapMonotonicNs=start+10, firstMovingNs=start+100, confirmedMovingNs=start+duration,
                            a7=dict(intent=index, senderOnly=False, continuityObserved=True, category=category)))


class Qualification(unittest.TestCase):
    def test_progressive_delivery_uses_exact_submitted_retry_and_measured_order(self):
        row = attempt(300_000_000)
        row.update(experiment="E2", progressiveDelivery="CONSUMED_AFTER_EOF")
        report = row["report"]
        proof = dict(intent=1, group=2, epoch=3, reader="submitted", parentVerified=True,
                     status="CONSUMED_AFTER_EOF", firstUnitReadyMs=10, firstUnitConsumedMs=30,
                     lastSourceByteMs=20)
        earlier = dict(proof, reader="earlier", status="CONSUMED_BEFORE_EOF", firstUnitConsumedMs=15)
        report.update(cameraQueue=dict(group=2), submittedProgressiveEpoch=3,
                      submittedProgressiveReader="submitted", progressiveReaders=[earlier, proof])

        def delivery(**route):
            return assess(row, **route)["progressiveDelivery"]

        self.assertEqual("CONSUMED_AFTER_EOF", delivery())
        self.assertEqual("PROTECTED_PREFIX_UNAVAILABLE", delivery(secure=True))
        self.assertEqual("LIVE_PREFIX_UNAVAILABLE", delivery(live=True))
        self.assertEqual("RECEIVER_CONSUMPTION_UNAVAILABLE", delivery(remote=True))
        row["progressiveDelivery"] = "CONSUMED_BEFORE_EOF"
        proof["status"] = row["progressiveDelivery"]
        self.assertEqual("INVALID_PROGRESSIVE_EVIDENCE", delivery())
        report.pop("submittedProgressiveReader")
        self.assertEqual("SUBMITTED_READER_UNAVAILABLE", delivery())

    def test_physical_checkpoint_source_and_owner_scope_are_independent(self):
        with TemporaryDirectory() as folder:
            def checkpoint(name, source_sha, mode, restored, state="OBSERVED", **changes):
                path = Path(folder) / name
                run = dict(schema=1, id="run", session="session", surface="MOBILE", route="GRANDVISOR",
                           build=215, device="device", sourceSha=source_sha, ownerMode=mode,
                           remote=True, secure=False, live=False, part=0, restored=restored,
                           logs=["events-0.jsonl"], attemptCount=1, truncated=False)
                run.update(changes)
                with ZipFile(path, "w") as z:
                    z.writestr("manifest.json", json.dumps(run))
                    z.writestr("events-0.jsonl", json.dumps(dict(attempt(200_000_000), run="run", state=state)))
                    for filename in ("summary.txt", "matrix.json"):
                        z.writestr(filename, "{}")
                return path

            a, b = "a" * 40, "b" * 40
            first = checkpoint("a.zip", a, "RECEIVER", True)
            second = checkpoint("b.zip", b, "RECEIVER", False, state="FAIL")
            relay = checkpoint("relay.zip", a, "RELAY", False, remote=False)
            bad_mode = checkpoint("mode.zip", a, "LOCAL", True)
            bad_sha = checkpoint("sha.zip", "malformed", "RECEIVER", False)
            result = summarize([first, second, relay, bad_mode, bad_sha])
            self.assertEqual(0, result["duplicates"])
            self.assertEqual(["mode.zip", "sha.zip"], result["incompleteOrInvalid"])
            evidence = {(s["sourceSha"], s["mode"]): s for s in result["strata"]}
            self.assertEqual({(a, "RECEIVER"), (b, "RECEIVER"), (a, "RELAY")}, set(evidence))
            self.assertTrue(evidence[a, "RECEIVER"]["restorationVerified"])
            self.assertFalse(evidence[b, "RECEIVER"]["restorationVerified"])
            self.assertFalse(evidence[a, "RELAY"]["restorationVerified"])
            self.assertFalse(evidence[a, "RELAY"]["receiverOwned"])
            self.assertEqual(0, evidence[a, "RELAY"]["confirmed"])
            matrices = {m["sourceSha"]: m["matrix"] for m in result["matricesByBuild"]}
            self.assertEqual(144, len(matrices[a]))
            self.assertEqual(0, sum(cell["status"] == "Fail" for cell in matrices[a]))
            self.assertEqual(1, sum(cell["status"] == "Fail" for cell in matrices[b]))

    def test_partial_atlas_is_not_confirmed_but_still_misses_deadline(self):
        for count in (1, 3):
            row = attempt(850_000_000)
            row["feedCount"] = count
            if count == 1:
                row["report"]["feeds"][0]["codecEpoch"] = 99
            verdict = assess(row)
            self.assertIn("INCOMPLETE_FEEDS", verdict["gaps"])
            self.assertIsNone(verdict["elapsedNs"])
            self.assertIn("DEADLINE", verdict["failures"])

    def test_strict_limits(self):
        for category, deadline in (("FRESH_NETWORK", 700_000_000), ("MOVING", 100_000_000), ("PREPARED", 300_000_000)):
            self.assertEqual([], assess(attempt(deadline-1, category=category))["failures"])
            self.assertIn("DEADLINE", assess(attempt(deadline, category=category))["failures"])
        row = attempt(200_000_000, category="PREPARED")
        row["prepNs"] = 500_000_000
        self.assertIn("INCLUSIVE_DEADLINE", assess(row)["failures"])

    def test_bad_proof(self):
        for bad in (dict(clock="RECEIVER"), dict(confirmedMovingNs=None), dict(confirmedMovingCodecPtsUs=20),
                    dict(frameEvidenceScope="TEXTURE_VIEW_SWAP_SUBMISSION"), dict(intent=2)):
            row = attempt(500_000_000)
            row["report"].update(bad)
            self.assertIsNone(assess(row)["elapsedNs"])
        self.assertIsNone(assess(attempt(500_000_000), remote=True)["elapsedNs"])

    def test_cached_cold_and_late_recovery(self):
        row = attempt(600_000_000, category="PREPARED")
        row.update(arm="COLD", missed=True)
        result = assess(row)
        self.assertIn("COLD_CONTAMINATION", result["gaps"])
        self.assertTrue(result["failures"])
        row.update(state="INTERRUPTED", missed=False, report={})
        self.assertIsNone(assess(row)["elapsedNs"])

    def test_nullable_android_counters_do_not_discard_run(self):
        row = attempt(400_000_000)
        row["report"]["a7"].update(audioUnderruns=None, decoderCountAtEnd=None)
        self.assertIn("CONTINUITY", assess(row)["gaps"])
        row["report"]["a7"].update(audioErrors=1)
        self.assertIn("CONTINUITY", assess(row)["failures"])
        row.update(evidence="INTENT_MISMATCH")
        self.assertIsNone(assess(row)["elapsedNs"])

    def test_receiver_interruption_needs_matched_receipt(self):
        row = attempt(300_000_000)
        row["report"]["receiver"] = dict(intent=row["intent"], layoutRevision=2, senderDispatchNs=row["intentNs"]+100,
                                         senderReceiptNs=row["intentNs"]+400_000_000,
                                           receiverMotionNs=200_000_000)
        for item in (dict(videoDecoders=2), dict(sameDecoder=False), dict(drops=3), dict(underruns=1)):
            row["report"]["receiver"].update(item)
            self.assertIn("CONTINUITY", assess(row, remote=True)["failures"])
            row["report"]["receiver"].pop(next(iter(item)))
        row["report"]["receiver"].update(underruns=1)
        row.update(intent=42)
        self.assertNotIn("CONTINUITY", assess(row, remote=True)["failures"])

    def test_cold_chain_requires_the_exact_submitted_network_read(self):
        row = dict(attempt(320_000_000), arm="COLD")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        report["atIntent"] = dict(incomingCount=1, incomingLane=1, incomingMask=2)
        report["a7"].update(coldCamera=True, bodyHistory="UNSEEN_IN_EPOCH", missingAtApply="MASTER")
        report["reads"] = [
            dict(role=role, group=4, lane=1, completed=True, bytes=12, requestId=i,
                 beginNs=tap + 10, endNs=tap + 20)
            for i, role in enumerate(("MASTER", "VIDEO_PLAYLIST", "INIT", "VIDEO"), 1)
        ]
        report["cameraQueue"] = dict(group=4, armedFromTapNs=30, submittedFromTapNs=50,
            verifiedFromTapNs=55, publishedFromTapNs=60,
            submittedRead=dict(intent=row["intent"], group=4, lane=1, requestId=4, bytes=12))
        self.assertNotIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        for change in (dict(group=5), dict(lane=0), dict(requestId=3), dict(bytes=13), dict(intent=55)):
            saved = report["cameraQueue"]["submittedRead"]
            report["cameraQueue"]["submittedRead"] = dict(saved, **change)
            self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
            report["cameraQueue"]["submittedRead"] = saved
        for route in (dict(secure=True), dict(live=True), dict(remote=True)):
            self.assertIn("COLD_OWNER_CHAIN", assess(row, **route)["gaps"])
        video = report["reads"][-1]
        report["reads"].append(dict(video))
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        report["reads"].pop()
        video["endNs"] = tap + 31
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        video["endNs"] = tap + 20
        report["cameraQueue"].pop("publishedFromTapNs")
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])

    def test_cold_prefix_requires_matching_consumed_reader_and_network_request(self):
        row = dict(attempt(320_000_000), arm="COLD", progressiveDelivery="CONSUMED_BEFORE_EOF")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        report["atIntent"] = dict(incomingCount=1, incomingLane=1, incomingMask=2)
        report["a7"].update(coldCamera=True, bodyHistory="UNSEEN_IN_EPOCH", missingAtApply="MASTER")
        report["reads"] = [
            dict(role=role, group=4, lane=1, completed=True, bytes=48, requestId=i,
                 beginNs=tap+10, firstBodyDeliveredNs=tap+20, endNs=tap+100)
            for i, role in enumerate(("MASTER", "VIDEO_PLAYLIST", "INIT", "VIDEO"), 1)
        ]
        report["cameraQueue"] = dict(group=4, armedFromTapNs=30, submittedFromTapNs=50,
            verifiedFromTapNs=55, publishedFromTapNs=60,
            submittedRead=dict(intent=row["intent"], group=4, lane=1, requestId=4, bytes=12, prefix=True))
        report.update(submittedProgressiveReader="reader", submittedProgressiveEpoch=7,
            progressiveReaders=[dict(reader="reader", intent=row["intent"], group=4, epoch=7,
                parentVerified=True, status="CONSUMED_BEFORE_EOF", firstUnitReadyMs=10,
                firstUnitConsumedMs=11, lastSourceByteMs=20)])
        self.assertNotIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        report["submittedProgressiveEpoch"] = 8
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        report["submittedProgressiveEpoch"] = 7
        report["reads"][-1]["firstBodyDeliveredNs"] = tap+31
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        report["reads"][-1]["firstBodyDeliveredNs"] = tap+20
        report["reads"][-1]["bytes"] = 11
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])

    def test_protected_rolling_submission_never_becomes_physical_or_cold_evidence(self):
        row = dict(attempt(320_000_000), arm="COLD")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        report["frameEvidenceScope"] = "UNVERIFIED"
        report["protectedRolling"] = dict(intent=row["intent"], revision=9, epoch=2,
            firstNs=tap+10, secondNs=tap+20, firstPtsUs=30, secondPtsUs=40, decoderCount=1,
            audio="ADVANCING", scope="PROTECTED_ROLLING_SUBMISSION")
        result = assess(row, secure=True, live=True)
        self.assertEqual("OBSERVED_SUBMISSION", result["protectedRolling"]["status"])
        self.assertEqual("ADVANCING", result["protectedRolling"]["audio"])
        self.assertIsNone(result["elapsedNs"])
        self.assertIn("COLD_OWNER_CHAIN", result["gaps"])
        for field, value in (("intent", 99), ("revision", 0), ("secondPtsUs", 29), ("decoderCount", True), ("firstNs", tap-1)):
            original = report["protectedRolling"][field]
            report["protectedRolling"][field] = value
            self.assertEqual("UNVERIFIED", assess(row, secure=True)["protectedRolling"]["status"])
            report["protectedRolling"][field] = original
        self.assertEqual("UNVERIFIED", assess(row, secure=True, remote=True)["protectedRolling"]["status"])

    def test_protected_source_receipt_only_describes_the_matching_output_version(self):
        row = dict(attempt(320_000_000), arm="COLD")
        tap = row["report"]["tapMonotonicNs"]
        receipt = dict(intent=row["intent"], revision=9, epoch=2,
            firstNs=tap+30, secondNs=tap+40, firstPtsUs=30, secondPtsUs=40, decoderCount=1,
            audio="ADVANCING", scope="PROTECTED_ROLLING_SUBMISSION", outputVersion=7)
        source = dict(outputVersion=7, lane=1, requestId=14, bytes=1024, beginNs=tap+1, endNs=tap+20)
        receipt["sourceRead"] = source
        row["report"]["protectedRolling"] = receipt
        result = assess(row, secure=True)
        self.assertEqual(source, result["protectedRolling"]["sourceRead"])
        self.assertIn("COLD_OWNER_CHAIN", result["gaps"])
        for key, invalid in (("outputVersion", 6), ("beginNs", tap-1), ("endNs", tap+31), ("requestId", True)):
            original = source[key]
            source[key] = invalid
            self.assertNotIn("sourceRead", assess(row, secure=True)["protectedRolling"])
            source[key] = original

    def test_protected_prerequisites_are_bound_to_the_published_lane(self):
        row = dict(attempt(320_000_000), arm="COLD")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        source = dict(outputVersion=7, lane=1, requestId=14, bytes=1024, beginNs=tap+7, endNs=tap+20,
            manifest=dict(requestId=12, bytes=600, beginNs=tap, endNs=tap+6),
            initialization=dict(requestId=13, bytes=800, beginNs=tap+6, endNs=tap+24))
        report["protectedRolling"] = dict(intent=row["intent"], revision=9, epoch=2,
            firstNs=tap+30, secondNs=tap+40, firstPtsUs=30, secondPtsUs=40, decoderCount=1,
            audio="ADVANCING", scope="PROTECTED_ROLLING_SUBMISSION", outputVersion=7, sourceRead=source)
        result = assess(row, secure=True)
        self.assertEqual("NETWORK_PREREQUISITES_OBSERVED", result["protectedRolling"]["acquisition"])
        self.assertIn("COLD_OWNER_CHAIN", result["gaps"])
        for change in (dict(requestId=14), dict(beginNs=tap+1), dict(endNs=tap+31)):
            original = source["initialization"]
            source["initialization"] = dict(original, **change)
            self.assertEqual("PREREQUISITES_UNVERIFIED", assess(row, secure=True)["protectedRolling"]["acquisition"])
            source["initialization"] = original

    def test_protected_body_history_is_descriptive_and_rejects_unknown_labels(self):
        row = dict(attempt(320_000_000), arm="COLD")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        source = dict(outputVersion=7, lane=1, requestId=14, bytes=1024, beginNs=tap+1, endNs=tap+20)
        report["protectedRolling"] = dict(intent=row["intent"], revision=9, epoch=2,
            firstNs=tap+30, secondNs=tap+40, firstPtsUs=30, secondPtsUs=40, decoderCount=1,
            audio="ADVANCING", scope="PROTECTED_ROLLING_SUBMISSION", outputVersion=7, sourceRead=source)
        for label, expected in (("FIRST_OBSERVED_REQUEST", "FIRST_OBSERVED_REQUEST"),
                                ("PRIOR_OBSERVED_REQUEST", "PRIOR_OBSERVED_REQUEST"),
                                ("UNSEEN_IN_EPOCH", "UNVERIFIED")):
            source["bodyHistory"] = label
            result = assess(row, secure=True)
            self.assertEqual(expected, result["protectedRolling"]["bodyHistory"])
            self.assertIn("COLD_OWNER_CHAIN", result["gaps"])

    def test_protected_hls_body_receipt_keeps_protocol_and_cold_gap(self):
        row = dict(attempt(320_000_000), arm="COLD")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        source = dict(outputVersion=7, lane=1, requestId=14, bytes=1024, beginNs=tap+1, endNs=tap+20,
            protocol="HLS")
        report["protectedRolling"] = dict(intent=row["intent"], revision=9, epoch=2,
            firstNs=tap+30, secondNs=tap+40, firstPtsUs=30, secondPtsUs=40, decoderCount=1,
            audio="ADVANCING", scope="PROTECTED_ROLLING_SUBMISSION", outputVersion=7, sourceRead=source)
        result = assess(row, secure=True)
        self.assertEqual("HLS", result["protectedRolling"]["sourceRead"]["protocol"])
        self.assertIn("COLD_OWNER_CHAIN", result["gaps"])
        source["protocol"] = "UNKNOWN"
        self.assertNotIn("sourceRead", assess(row, secure=True)["protectedRolling"])

    def test_hls_prerequisites_require_the_selected_variant_or_explicit_direct_media(self):
        row = dict(attempt(320_000_000), arm="COLD")
        report = row["report"]
        tap = report["tapMonotonicNs"]
        def read(request, start, stop):
            return dict(requestId=request, bytes=100, beginNs=tap+start, endNs=tap+stop)
        source = dict(read(14, 15, 20), outputVersion=7, lane=1, protocol="HLS", directMedia=False,
            manifest=read(11, 1, 5), playlist=read(12, 6, 10), initialization=read(13, 11, 24))
        report["protectedRolling"] = dict(intent=row["intent"], revision=9, epoch=2,
            firstNs=tap+30, secondNs=tap+40, firstPtsUs=30, secondPtsUs=40, decoderCount=1,
            audio="ADVANCING", scope="PROTECTED_ROLLING_SUBMISSION", outputVersion=7, sourceRead=source)
        def acquisition():
            return assess(row, secure=True)["protectedRolling"]["acquisition"]
        self.assertEqual("NETWORK_PREREQUISITES_OBSERVED", acquisition())
        source["playlist"]["requestId"] = 11
        self.assertEqual("PREREQUISITES_UNVERIFIED", acquisition())
        source.pop("playlist")
        self.assertEqual("PREREQUISITES_UNVERIFIED", acquisition())
        source["directMedia"] = True
        self.assertEqual("NETWORK_PREREQUISITES_OBSERVED", acquisition())
        self.assertIn("COLD_OWNER_CHAIN", assess(row, secure=True)["gaps"])

    def test_receiver_sink_evidence_stays_separate_from_configuration(self):
        row = attempt(300_000_000)
        tap = row["intentNs"]
        receipt = dict(intent=row["intent"], layoutRevision=2, senderDispatchNs=tap+100,
                       senderReceiptNs=tap+400_000_000, receiverFirstNs=30_000_000,
                       receiverMotionNs=200_000_000, firstPtsUs=20, nextPtsUs=40,
                       sameDecoder=True, videoDecoders=1, drops=0, underruns=0,
                       audioEnabled=True, audioEvidence="RECEIVER_SINK", audioSinkProgress="ADVANCING")
        row["report"]["receiver"] = receipt
        result = assess(row, remote=True)
        self.assertEqual("ADVANCING", result["receiverContinuity"]["audioSinkProgress"])
        self.assertEqual("OBSERVED", result["receiverContinuity"]["decoder"])
        self.assertIsNone(result["elapsedNs"])
        receipt["audioEvidence"] = "CONFIGURATION_ONLY"
        self.assertEqual("CONFIGURATION_ONLY", assess(row, remote=True)["receiverContinuity"]["audioSinkProgress"])
        receipt["audioEvidence"] = "RECEIVER_SINK"
        receipt["intent"] += 1
        self.assertEqual("UNVERIFIED", assess(row, remote=True)["receiverContinuity"]["audioSinkProgress"])

    def test_paired_replacement_keeps_receiver_acquisition_separate_from_cold_timing(self):
        row = dict(attempt(300_000_000), arm="COLD")
        tap = row["report"]["tapMonotonicNs"]
        read = dict(requestId=7, completedMs=22, bytes=2048)
        receipt = dict(intent=row["intent"], revision=3, senderReceiptNs=tap+100,
                       audioHealthy=True, videoRead=read)
        row["report"]["pairedReplacement"] = receipt
        result = assess(row, remote=True, route="GRANDVISOR")
        self.assertEqual(read, result["pairedReplacement"]["videoRead"])
        for route in ("GOOGLE", None):
            self.assertIsNone(assess(row, remote=True, route=route)["pairedReplacement"])
        self.assertIsNone(assess(row, route="GRANDVISOR")["pairedReplacement"])
        origin = dict(outputVersion=9, lane=1, requestId=31, bytes=1024,
                      beginNs=tap+10, endNs=tap+55, protocol="DASH")
        receipt["originRead"] = origin
        self.assertEqual(origin, assess(row, remote=True, route="GRANDVISOR")["pairedReplacement"]["originRead"])
        origin["endNs"] = tap+101
        self.assertNotIn("originRead", assess(row, remote=True, route="GRANDVISOR")["pairedReplacement"])
        origin["endNs"] = tap+55
        self.assertIsNone(result["elapsedNs"])
        self.assertIn("COLD_OWNER_CHAIN", result["gaps"])
        for key, invalid in (("requestId", True), ("bytes", 0), ("completedMs", -1)):
            old = read[key]
            read[key] = invalid
            self.assertNotIn("videoRead", assess(row, remote=True, route="GRANDVISOR")["pairedReplacement"])
            read[key] = old
        receipt["intent"] += 1
        self.assertIsNone(assess(row, remote=True, route="GRANDVISOR")["pairedReplacement"])

    def test_network_history_and_cold_chain_are_different(self):
        row = attempt(320_000_000)
        self.assertEqual("NETWORK_HISTORY_UNPROVEN", assess(row)["history"])
        row["report"]["a7"].update(coldCamera=True, bodyHistory="UNSEEN_IN_EPOCH")
        self.assertEqual("UNSEEN_IN_EPOCH", assess(row)["history"])
        self.assertIn("COLD_OWNER_CHAIN", assess(row)["gaps"])
        row["prepNs"] = 10
        self.assertEqual("PREPARATION_BEFORE_INTENT", assess(row)["history"])
        row["report"]["a7"]["bodyHistory"] = "REFETCH"
        self.assertEqual("REFETCH", assess(row)["history"])
        self.assertEqual("UNKNOWN", assess(row, remote=True)["history"])

    def test_origin_tracks_the_actual_camera_instead_of_trusting_a7_or_the_arm(self):
        row = attempt(625_000_000)
        row.update(arm="COLD", origin="COLD")
        report = row["report"]
        report["a7"].update(coldCamera=True, bodyHistory="UNSEEN_IN_EPOCH", missingAtApply="MASTER")
        report["atIntent"] = dict(incomingCount=1, visibleCount=2)
        reads = [dict(role=role, lane=2, completed=True, bytes=100, requestId=i+1)
                 for i, role in enumerate(("MASTER", "VIDEO_PLAYLIST", "INIT", "VIDEO"))]
        report["reads"] = reads
        reads.append(dict(lane=0, role="VIDEO", source="CACHE"))
        self.assertEqual("COLD", assess(row)["history"])
        report["atIntent"].update(visibleCount=3, incomingLane=2, incomingMask=4)
        self.assertEqual("COLD", assess(row)["history"])
        report["atIntent"]["laneOrderMismatch"] = True
        self.assertEqual("UNKNOWN", assess(row)["history"])
        report["atIntent"].pop("laneOrderMismatch")
        reads.append(dict(lane=2, role="VIDEO", source="JOINED"))
        self.assertEqual("JOINED", assess(row)["history"])
        self.assertIn("COLD_CONTAMINATION", assess(row)["gaps"])
        reads[-1]["source"] = "CACHE"
        self.assertEqual("BODY_REUSED", assess(row)["history"])
        reads.pop()
        reads.pop(0)
        self.assertEqual("FRESH_BODY_ONLY", assess(row)["history"])
        report["a7"]["missingAtApply"] = "VIDEO"
        self.assertEqual("METADATA_AT_APPLY", assess(row)["history"])

    def test_receiver_does_not_inherit_the_senders_moving_deadline(self):
        row = attempt(90_000_000, category="MOVING")
        row["report"]["receiver"] = dict(intent=row["intent"], layoutRevision=2, senderDispatchNs=row["intentNs"]+100,
                                         senderReceiptNs=row["intentNs"]+600_000_000,
                                         receiverMotionNs=450_000_000)
        self.assertNotIn("RECEIVER_DEADLINE", assess(row, remote=True)["failures"])

    def test_video_breakdown_does_not_mix_requests_or_programme(self):
        row = attempt(600_000_000)
        row.update(operation="ADD", feedCount=3)
        start = row["intentNs"]
        row["report"]["atIntent"] = dict(visibleCount=3, incomingCount=1, incomingLane=1, incomingMask=2)
        video = dict(role="VIDEO", lane=1, completed=True, requestId=30, bytes=512,
                     beginNs=start+10_000_000, endNs=start+650_000_000, requestOpenNs=start+45_000_000,
                     upstreamInvocationNs=start+60_000_000, firstBodyDeliveredNs=start+300_000_000)
        row["report"]["reads"] = [dict(video, lane=0, firstBodyDeliveredNs=start+61_000_000),
                                   dict(video, completed=False, firstBodyDeliveredNs=start+61_000_000),
                                   dict(video, beginNs=start-1), video,
                                   dict(video, requestId=31, firstBodyDeliveredNs=start+400_000_000),
                                   dict(video, requestId=32, source="JOINED", firstBodyDeliveredNs=start+61_000_000),
                                   dict(video, requestId=33, requestOpenNs=start+61_000_000),
                                   dict(video, requestId=34, firstBodyDeliveredNs=True)]
        for op in ("ADD", "DIRECTOR_REPLAY", "DIRECTOR_NATURAL"):
            row.update(operation=op)
            self.assertEqual(dict(readIndex=3, requestId=30, scope="EARLIEST_COMPLETED_INCOMING_READ",
                                  intentToReadNs=10_000_000, readToOpenNs=35_000_000,
                                  openToInvocationNs=15_000_000, invocationToBodyNs=240_000_000,
                                  bodyToEndpointNs=300_000_000, readCompletedAfterEndpoint=True),
                             assess(row)["videoStages"])
        row["report"]["atIntent"]["incomingMask"] = 4
        self.assertEqual({}, assess(row)["videoStages"])
        row["report"]["atIntent"]["incomingMask"] = 2
        row["report"]["reads"] = [dict(role="VIDEO", lane=1, completed=True, requestId=30, bytes=512,
                                       beginNs=start+10, endNs=start+500_000_000,
                                       beforeUpstreamMs=50, upstreamToFirstByteMs=240)]
        self.assertEqual({}, assess(row)["videoStages"])
        self.assertEqual("NO_MATCHED_MONOTONIC_READ", assess(row)["videoStageEvidence"])
        row.update(operation="BATCH")
        self.assertEqual({}, assess(row)["videoStages"])

    def test_deadline_breakdown_requires_complete_same_attempt_timing(self):
        row = attempt(700_000_000)
        start = row["intentNs"]
        row.update(operation="ADD", feedCount=2)
        report = row["report"]
        report["atIntent"] = dict(incomingCount=1, incomingLane=1, incomingMask=2)
        report["feeds"].append(dict(report["feeds"][0], source="incoming"))
        report["reads"] = [dict(role="VIDEO", lane=1, completed=True, requestId=7, bytes=512,
                                beginNs=start+10, requestOpenNs=start+20, upstreamInvocationNs=start+30,
                                firstBodyDeliveredNs=start+300_000_000, endNs=start+710_000_000)]
        for route in ("PHONE", "TV"):
            for secure in (False, True):
                for live in (False, True):
                    with self.subTest(route=route, secure=secure, live=live):
                        row["route"] = route
                        result = assess(row, secure=secure, live=live)["deadlineBreakdown"]
                        self.assertEqual(dict(status="MEASURED", scope="EARLIEST_COMPLETED_INCOMING_READ",
                                              longestNs=400_000_000, longestStages=["bodyToEndpointNs"],
                                              deadlineOverrunNs=0), result)
        report["reads"][0].pop("firstBodyDeliveredNs")
        self.assertEqual(dict(status="INCOMPLETE_STAGE_TIMING"), assess(row)["deadlineBreakdown"])
        self.assertIsNone(assess(attempt(699_999_999))["deadlineBreakdown"])

    def test_exports_split_history_and_keep_same_intent_on_other_builds(self):
        with TemporaryDirectory() as folder:
            paths = []
            for build in (195, 196):
                path = Path(folder) / f"{build}.zip"
                paths.append(path)
                run = dict(schema=1, id=f"run-{build}", session="s", surface="MOBILE", route="PHONE",
                           remote=False, secure=False, live=False, logs=["events-0.jsonl"], build=build,
                           attemptCount=3, truncated=False)
                rows = []
                for i, history in enumerate(("REFETCH", "UNSEEN_IN_EPOCH", "UNSEEN_IN_EPOCH"), 1):
                    row = dict(attempt(510_000_000, i), run=run["id"], injected=i == 3)
                    row["report"]["a7"].update(bodyHistory=history, coldCamera=True, audioErrors=None)
                    rows.append(row)
                with ZipFile(path, "w") as z:
                    z.writestr("manifest.json", json.dumps(run))
                    z.writestr("events-0.jsonl", "\n".join(map(json.dumps, rows)))
                    for name in ("summary.txt", "matrix.json"):
                        z.writestr(name, "{}")
            summary = summarize(paths)
            self.assertEqual([], summary["incompleteOrInvalid"])
            self.assertEqual(0, summary["duplicates"])
            self.assertEqual(6, len(summary["strata"]))
            self.assertTrue(all(group["confirmed"] == 1 for group in summary["strata"]))

    def test_build_195_textureview_cannot_prove_early_display(self):
        for elapsed in (699_999_999, 700_000_000, 3_505_817_968):
            row = attempt(elapsed)
            row["report"]["frameEvidenceScope"] = "TEXTURE_VIEW_SWAP_SUBMISSION"
            row.pop("elapsedNs")
            r = assess(row)
            self.assertEqual(elapsed, r["submissionNs"])
            self.assertIsNone(r["elapsedNs"])
            self.assertIn("SUBMISSION_ONLY", r["gaps"])
            self.assertEqual(elapsed >= 700_000_000, "DEADLINE" in r["failures"])
            row["continuity"] = "Fail"
            self.assertIn("CONTINUITY", assess(row)["failures"])
            self.assertIsNone(assess(row, remote=True)["submissionNs"])

    def test_parallel_spans(self):
        spans = timeline(10, 90, [dict(beginNs=15, endNs=40), dict(beginNs=25, endNs=50)])
        self.assertEqual([[], [0], [0, 1], [1], []], [s["activeReads"] for s in spans])
        self.assertEqual(80, sum(s["toNs"]-s["fromNs"] for s in spans))

    def test_one_failure_among_100_partial_and_repeated_exports(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "fixture.zip"
            run = dict(schema=1, id="run", session="s", surface="MOBILE", route="PHONE", remote=False,
                       secure=False, live=False, logs=["events-0.jsonl", "events-1.jsonl"],
                       attemptCount=101, truncated=False)
            with ZipFile(path, "w") as z:
                z.writestr("manifest.json", json.dumps(run))
                z.writestr("events-0.jsonl", "\n".join(json.dumps(dict(attempt(
                    700_000_000 if i == 5 else 699_999_999, i), run="run")) for i in range(1, 101)))
            output = summarize([path, path])
            self.assertEqual(144, len(output["matrix"]))
            self.assertEqual(1, sum(r["status"] == "Fail" for r in output["matrix"]))
            self.assertEqual(100, output["duplicates"])
            self.assertTrue(output["incompleteOrInvalid"])
            group, = output["strata"]
            self.assertEqual(100, group["confirmed"])
            self.assertEqual(0, group["intactDisplaySamples"])
            self.assertEqual(100, group["gaps"]["INCOMPLETE_OR_CONFLICTING_EXPORT"])
            self.assertEqual(1, group["sessions"])
            self.assertEqual(5, group["firstFailure"])
            self.assertEqual(99, group["intentNs"]["below700"])


    def test_multisession_archive_over_eight_megabytes(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / "suite.zip"
            prefixes = []
            with ZipFile(path, "w", compression=8) as archive:
                for i in range(4):
                    session = f"s{i % 3}"
                    part = i // 3
                    prefix = f"runs/{session}-{part}/"
                    prefixes.append(prefix)
                    run = dict(schema=1, id=session, session=session, part=part, surface="MOBILE", route="PHONE",
                               remote=False, secure=False, live=False, logs=["events-0.jsonl"], attemptCount=25,
                               truncated=False, candidate="BASELINE", build=193)
                    archive.writestr(prefix+"manifest.json", json.dumps(run))
                    samples = [dict(attempt(600_000_000, n+1+25*i), run=session,
                                    padding=" " * 90_000) for n in range(25)]
                    archive.writestr(prefix+"events-0.jsonl", "\n".join(map(json.dumps, samples)))
                archive.writestr("manifest.json", json.dumps(dict(schema=2, runs=prefixes)))
                for name in ("matrix.json", "summary.txt", "strata.json"):
                    archive.writestr(name, "{}")
            output = summarize([path])
            self.assertEqual([], output["incompleteOrInvalid"])
            group, = output["strata"]
            self.assertEqual(100, group["initiated"])
            self.assertEqual(0, group["intactDisplaySamples"])
            self.assertEqual(3, group["sessions"])
            self.assertEqual(0, group["remainingAttempts"])
            self.assertEqual(0, group["remainingSessions"])
            self.assertTrue(all(r["status"] == "Open" for r in output["matrix"]))

    def test_stale_receiver_mismatch_is_neither_a_bound_nor_a_failure(self):
        row = attempt(100_000_000)
        row.update(evidence="INTENT_MISMATCH", state="OPEN")
        row["report"]["receiver"] = dict(intent=row["intent"], layoutRevision=2, senderDispatchNs=row["intentNs"]+100,
                                         senderReceiptNs=row["intentNs"]+900_000_000,
                                          receiverMotionNs=800_000_000, videoDecoders=2)
        result = assess(row, remote=True)
        self.assertIsNone(result["upperBoundNs"])
        self.assertFalse(result["failures"])

    def test_restoration_is_scoped_to_owner_and_latest_part(self):
        with TemporaryDirectory() as folder:
            def checkpoint(name, part, restored, route="PHONE"):
                path = Path(folder) / name
                run = dict(schema=1, id="run", session="s", surface="MOBILE", route=route,
                           remote=route=="GOOGLE", secure=False, live=False, part=part, restored=restored,
                           logs=["events-0.jsonl"], attemptCount=1, truncated=False)
                with ZipFile(path, "w") as z:
                    z.writestr("manifest.json", json.dumps(run))
                    z.writestr("events-0.jsonl", json.dumps(dict(attempt(200_000_000, part+1), run="run")))
                    for filename in ("matrix.json", "summary.txt"):
                        z.writestr(filename, "{}")
                return path
            first = checkpoint("first.zip",0,False)
            final = checkpoint("final.zip",1,True)
            conflict = checkpoint("conflict.zip",1,False)
            cast = checkpoint("cast.zip",0,False,"GOOGLE")
            for paths in ([first,final,cast],[cast,final,first]):
                result = summarize(paths)
                self.assertFalse(result["incompleteOrInvalid"])
                self.assertEqual({"PHONE":True,"GOOGLE":False},
                                 {g["route"]:g["restorationVerified"] for g in result["strata"]})
            for paths in ([final,conflict],[conflict,final]):
                self.assertFalse(summarize(paths)["strata"][0]["restorationVerified"])

    def test_true_is_not_a_decoder_epoch_or_count(self):
        row = attempt(699_999_999)
        a7 = row["report"]["a7"]
        a7.update(decoderCountAtStart=1, decoderCountAtEnd=1, audioUnderruns=0,
                  audioErrors=0, audioTrackEvents=0, videoDecoderEvents=0)
        self.assertNotIn("CONTINUITY", assess(row)["gaps"])
        for key in ("decoderCountAtStart", "decoderCountAtEnd", "audioUnderruns",
                    "audioErrors", "audioTrackEvents", "videoDecoderEvents"):
            expected = a7[key]
            for value in (None, bool(expected), float(expected), -1):
                a7[key] = value
                self.assertIn("CONTINUITY", assess(row)["gaps"])
            a7[key] = expected
        row["report"]["feeds"][0]["codecEpoch"] = True
        self.assertIsNone(assess(row)["elapsedNs"])
        row["report"]["dropped"] = False
        self.assertIn("TRUNCATED", assess(row)["gaps"])

    def test_stale_nested_receiver_does_not_fail_new_edit(self):
        row = attempt(100_000_000)
        start = row["intentNs"]
        receipt = dict(intent=1, layoutRevision=2, senderDispatchNs=start+10, senderReceiptNs=start+900_000_000,
                       receiverFirstNs=700_000_000, receiverMotionNs=800_000_000,
                       firstPtsUs=1, nextPtsUs=40_001, videoDecoders=2)
        for mutation in (dict(intent=2), dict(intent=True), dict(layoutRevision=0), dict(layoutRevision=True),
                         dict(senderDispatchNs=start-1), dict(senderDispatchNs=start+1_000_000_000),
                         dict(senderDispatchNs=None), dict(senderReceiptNs=None)):
            row["report"]["receiver"] = dict(receipt, **mutation)
            result = assess(row, remote=True)
            self.assertIsNone(result["upperBoundNs"])
            self.assertEqual([], result["failures"])
            self.assertIn("RECEIVER_IDENTITY_OR_CLOCK", result["gaps"])
        row["report"]["receiver"] = receipt
        self.assertIn("RECEIVER_DEADLINE", assess(row, remote=True)["failures"])
        self.assertIn("CONTINUITY", assess(row, remote=True)["failures"])
        self.assertIsNone(assess(row)["upperBoundNs"])

    def test_archive_validation_precedes_first_row(self):
        with TemporaryDirectory() as folder:
            for invalid in (dict(remote=True), dict(attemptCount=True), dict(schema=True),
                            dict(truncated=True), dict(qualification=1)):
                path = Path(folder) / "invalid.zip"
                prefixes = ["runs/run-0/", "runs/run-1/"]
                with ZipFile(path, "w") as archive:
                    for part, prefix in enumerate(prefixes):
                        run = dict(schema=1, id="run", part=part, surface="MOBILE", route="PHONE", remote=False,
                                   secure=False, live=False, logs=["events-0.jsonl"], attemptCount=1, truncated=False)
                        if part:
                            run.update(invalid)
                        archive.writestr(prefix+"manifest.json", json.dumps(run))
                        archive.writestr(prefix+"events-0.jsonl", json.dumps(dict(attempt(1000, part+1), run="run")))
                    archive.writestr("manifest.json", json.dumps(dict(schema=2, runs=prefixes)))
                    for name in ("matrix.json", "summary.txt", "strata.json"):
                        archive.writestr(name, "{}")
                with self.assertRaises(ValueError):
                    next(load(path))
                self.assertEqual([path.name], summarize([path])["incompleteOrInvalid"])

    def test_interrupted_legacy_checkpoint_requires_exact_prefix(self):
        with TemporaryDirectory() as folder:
            def export(name, durations, finished=False, **metadata):
                path = Path(folder) / name
                run = dict(schema=1, id="run", session="s", surface="MOBILE", route="PHONE",
                           remote=False, secure=False, live=False, restored=finished,
                           state="FINISHED" if finished else "INTERRUPTED", logs=["events-0.jsonl"],
                           attemptCount=len(durations), truncated=False, **metadata)
                with ZipFile(path, "w") as archive:
                    archive.writestr("manifest.json", json.dumps(run))
                    archive.writestr("events-0.jsonl", "\n".join(
                        json.dumps(dict(attempt(d, i), run="run")) for i, d in enumerate(durations, 1)))
                    for filename in ("matrix.json", "summary.txt"):
                        archive.writestr(filename, "{}")
                return path
            prefix = export("prefix.zip", [700000000])
            final = export("final.zip", [700000000, 500000000], True)
            def loss(count):
                counters = dict.fromkeys(LOSS_COUNTERS, count)
                counters.update(scope="PROCESS_CUMULATIVE", process="test-process")
                return [counters]
            advancing_prefix = export("advancing-prefix.zip", [700000000], traceLoss=loss(1))
            advancing_final = export("advancing-final.zip", [700000000, 500000000], True, traceLoss=loss(2))
            self.assertFalse(summarize([advancing_prefix, advancing_final])["incompleteOrInvalid"])
            regressing = export("regressing-final.zip", [700000000, 500000000], True, traceLoss=loss(0))
            self.assertTrue(summarize([advancing_prefix, regressing])["incompleteOrInvalid"])
            good = summarize([prefix, final])
            self.assertEqual(good, summarize([final, prefix]))
            self.assertFalse(good["incompleteOrInvalid"])
            self.assertTrue(good["strata"][0]["restorationVerified"])
            self.assertEqual(1, good["strata"][0]["failed"])
            for other in (export("changed.zip", [700000001]), export("meta.zip", [700000000], seed=9),
                          export("equal.zip", [700000000, 500000000]), export("part.zip", [700000000], part=0)):
                self.assertTrue(summarize([other, final])["incompleteOrInvalid"])

    def test_conflicts_fail_closed_and_order_is_irrelevant(self):
        with TemporaryDirectory() as folder:
            def checkpoint(name, part, duration, **changes):
                path = Path(folder) / name
                run = dict(schema=1, id="run", session="s", surface="MOBILE", route="PHONE",
                           remote=False, secure=False, live=False, part=part, restored=True,
                           logs=["events-0.jsonl"], attemptCount=1, truncated=False)
                with ZipFile(path, "w") as archive:
                    archive.writestr("manifest.json", json.dumps(run))
                    archive.writestr("events-0.jsonl", json.dumps(dict(attempt(duration), run="run", **changes)))
                    for filename in ("matrix.json", "summary.txt"):
                        archive.writestr(filename, "{}")
                return path
            success = checkpoint("success.zip", 0, 699_999_999)
            failed = checkpoint("failed.zip", 1, 700_000_000)
            missing = summarize([failed])
            self.assertFalse(missing["strata"][0]["restorationVerified"])
            self.assertEqual(["failed.zip"], missing["incompleteOrInvalid"])
            result = summarize([success, failed])
            self.assertEqual(result, summarize([failed, success]))
            group, = result["strata"]
            self.assertEqual((1, 0, 1), (group["initiated"], group["confirmed"], group["failed"]))
            self.assertIn("CONFLICTING_ATTEMPT", group["gaps"])
            self.assertFalse(group["restorationVerified"])

            broken = checkpoint("audio.zip", 2, 550_000_000, continuity="Fail")
            both = summarize([success, failed, broken])
            self.assertEqual(both, summarize([broken, failed, success]))
            group, = both["strata"]
            self.assertEqual(1, group["failed"])
            self.assertEqual(1, group["failureReasons"]["CONTINUITY"])
            self.assertEqual(1, group["failureReasons"]["DEADLINE"])
            self.assertFalse(group["attempts"][0]["timeline"])
            self.assertIsNone(group["attempts"][0]["overrunNs"])

    def test_profile_fields_are_scoped_and_numeric(self):
        row = dict(attempt(500_000_000), attemptCpuMs=13, attemptWallNs=520_000_000)
        row["report"]["uiWindow"] = dict(p95Ms=15, lostReports=False, frames=25, p99Ms=-1, extra=100)
        result = assess(row)
        self.assertEqual({"p95Ms":15, "frames":25}, result["uiWindow"])
        self.assertEqual(13, result["observations"]["attemptCpuMs"])

    def test_natural_requires_explicit_noninjection(self):
        row = dict(attempt(1000), operation="DIRECTOR_NATURAL")
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(row)["gaps"])
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(dict(row, injected=True))["gaps"])
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(dict(row, injected=False))["gaps"])
        row.update(injected=False, driver="44", naturalSignal=dict(intent=row["intent"], detectedNs=row["intentNs"], drivers="44"))
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(row)["gaps"])
        row["report"]["naturalSignal"] = dict(row["naturalSignal"])
        self.assertNotIn("NATURAL_EVENT_UNVERIFIED", assess(row)["gaps"])
        row["report"]["naturalSignal"]["drivers"] = "16"
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(row)["gaps"])
        row["report"]["naturalSignal"]["drivers"] = "44"
        row["report"]["intent"] += 1
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(row)["gaps"])
        row["report"]["intent"] -= 1
        row["naturalSignal"]["intent"] += 1
        self.assertIn("NATURAL_EVENT_UNVERIFIED", assess(row)["gaps"])

    def test_removal_does_not_claim_fresh_network(self):
        row = dict(attempt(1000), arm="COLD", operation="REMOVE")
        result = assess(row)
        self.assertIn("REMOVAL_VISIBILITY", result["gaps"])
        self.assertNotIn("COLD_OWNER_CHAIN", result["gaps"])

    def test_late_receiver_ack_is_not_a_presentation_measurement(self):
        row = attempt(150_000_000)
        row["report"]["receiver"] = dict(intent=row["intent"], layoutRevision=2, senderDispatchNs=row["intentNs"]+100,
                                         senderReceiptNs=row["intentNs"]+900_000_000,
                                         receiverFirstNs=90_000_000, receiverMotionNs=100_000_000,
                                         firstPtsUs=1, nextPtsUs=40_001)
        result = assess(row, remote=True)
        self.assertIsNone(result["elapsedNs"])
        self.assertEqual(900_000_000, result["upperBoundNs"])
        self.assertEqual([], result["failures"])
        row["report"]["receiver"]["receiverMotionNs"] = 700_000_000
        self.assertIn("RECEIVER_DEADLINE", assess(row, remote=True)["failures"])
        row["report"]["receiver"]["receiverMotionNs"] = 901_000_000
        result = assess(row, remote=True)
        self.assertEqual(900_000_000, result["upperBoundNs"])
        self.assertIn("RECEIVER_MOTION_PAIR", result["gaps"])
        self.assertNotIn("RECEIVER_DEADLINE", result["failures"])
        row["report"]["receiver"] = ["malformed"]
        result = assess(row, remote=True)
        self.assertIsNone(result["upperBoundNs"])
        self.assertIn("RECEIVER_IDENTITY_OR_CLOCK", result["gaps"])


if __name__ == "__main__":
    unittest.main()


class CampaignCoverageTest(unittest.TestCase):
    def test_receiver_upper_bound_does_not_fill_physical_or_local_cells(self):
        from a12_qualification import campaign_coverage
        source = "a" * 40
        row = dict(initiated=True, restored=True, state="OBSERVED", gaps=[], failures=[],
                   elapsedNs=None, submissionNs=None, upperBoundNs=450_000_000,
                   receiverContinuity={"decoder": "OBSERVED", "audioSinkProgress": "OBSERVED"},
                   session="one")
        candidate = dict(surface="TV", route="GRANDVISOR", secure=True, live=True, experiment="E3",
                         build=220, sourceSha=source, attempts=[row])
        result, = campaign_coverage([candidate], [(220, source)])
        self.assertEqual(120, len(result["cells"]))
        cell = next(c for c in result["cells"] if all(c[k] == candidate[k]
                    for k in ("surface", "route", "secure", "live", "experiment")))
        self.assertEqual(1, cell["receiverUpperBounds"])
        self.assertEqual(0, cell["displayTimings"])
        self.assertEqual("PHYSICAL_REQUIRED", cell["status"])
        stratum, = cell["strata"]
        self.assertEqual(99, stratum["remainingAttempts"])
        self.assertEqual(2, stratum["remainingSessions"])
        self.assertNotIn("remainingAttempts", cell)
        self.assertEqual(119, sum(c["status"] == "MISSING" for c in result["cells"]))

    def test_paired_diagnostics_keep_open_rows_visible_without_physical_credit(self):
        from a12_qualification import campaign_coverage
        source = "a" * 40
        row = dict(initiated=True, restored=True, state="OPEN", gaps=["RECEIVER_PROOF"], failures=[],
                   elapsedNs=None, submissionNs=None, upperBoundNs=None, session="one",
                   receiverPhaseSample={"index": {"scope": "INDEXED_RECEIVER_SUBMISSION_INTERVAL"}},
                   pairedReplacement={"status": "RECEIVER_DRAW_PAIR", "originRead": {"bytes": 1024}})
        paired = dict(surface="TV", route="GRANDVISOR", secure=True, live=True, experiment="E6",
                      build=220, sourceSha=source, attempts=[row, dict(row, restored=False)])
        google = dict(paired, route="GOOGLE")
        result, = campaign_coverage([paired, google], [(220, source)])
        for route, expected in (("GRANDVISOR", 1), ("GOOGLE", 0)):
            cell = next(c for c in result["cells"] if all(c[k] == paired[k]
                        for k in ("surface", "secure", "live", "experiment")) and c["route"] == route)
            self.assertEqual(expected, cell["receiverIndexedSubmissions"])
            self.assertEqual(expected, cell["pairedOriginReads"])
            self.assertEqual(0, cell["displayTimings"])

    def test_live_anchor_rejects_wrong_owner_stale_and_misaligned_samples(self):
        from a12_qualification import inspect_live_clock
        base = 1_745_000_000_000
        anchor = dict(scope="PAIRED_PROGRAMME_SAMPLE", baseMs=base,
                      samplePositionMs=1000, sampleAgeMs=200, programmeUtcMs=base+1000, private="skip")
        row = dict(positionMs=1200, liveClock=anchor)
        self.assertIsNone(inspect_live_clock(row, live=False, remote=True))
        self.assertIsNone(inspect_live_clock(row, live=True, remote=False))
        self.assertNotIn("private", inspect_live_clock(row, live=True, remote=True))
        for field, value in (("sampleAgeMs", 251), ("samplePositionMs", True), ("programmeUtcMs", base), ("scope", "GOOGLE")):
            invalid = dict(row, liveClock=dict(anchor, **{field: value}))
            self.assertIsNone(inspect_live_clock(invalid, live=True, remote=True))
        local = dict(row, liveClock=dict(anchor, scope="LOCAL_MEDIA_WINDOW", sampleAgeMs=0))
        self.assertIsNone(inspect_live_clock(local, live=True, remote=False))
        self.assertIsNotNone(inspect_live_clock(dict(local, positionMs=1000), live=True, remote=False))

    def test_mixed_arms_and_controllers_cannot_pool_the_qualification_shortfall(self):
        from a12_qualification import campaign_coverage
        build, sha = 22, "a"*40
        row = dict(initiated=True, restored=True, state="OBSERVED", gaps=[], failures=[],
                   elapsedNs=None, submissionNs=None, upperBoundNs=250_000_000)
        attempts = [dict(row, session=str(i % 2)) for i in range(50)]
        common = dict(surface="TV", route="GRANDVISOR", secure=True, live=False, experiment="E4",
                      build=build, sourceSha=sha, attempts=attempts)
        manual = dict(common, controller="PICKER", candidate="BASELINE", arm="MATCHED")
        director = dict(common, controller="DIRECTOR", candidate="ACQUISITION", arm="NATURAL")
        result, = campaign_coverage([manual, director], [(build, sha)])
        cell, = [c for c in result["cells"] if c["initiated"]]
        self.assertEqual(100, cell["initiated"])
        self.assertEqual(2, len(cell["strata"]))
        for stratum in cell["strata"]:
            self.assertEqual(50, stratum["remainingAttempts"])
            self.assertEqual(1, stratum["remainingSessions"])
        self.assertEqual(result, campaign_coverage([director, manual], [(build, sha)])[0])

    def test_receiver_probe_rejects_contracted_ranges_and_never_awards_index_credit(self):
        from a12_qualification import receiver_phase_sample
        sample = dict(scope="PAIRED_SUBMISSION_PROBE", samplePositionMs=1000, sampleAgeMs=10,
                      roundTripMs=20, lowerPositionMs=1009, upperPositionMs=1031,
                      submissionUs=980000, frameEpoch=2)
        row = dict(attempt(300_000_000), experiment="E6", receiverPhaseSample=sample)
        self.assertEqual(sample, receiver_phase_sample(row, True))
        self.assertIsNone(receiver_phase_sample(row, False))
        self.assertIn("PHASE", assess(row, remote=True)["gaps"])
        sample["index"] = dict(scope="INDEXED_RECEIVER_CONTROLLER_INTERVAL",
                               entryUs=1_000_000, entryEndUs=2_000_000, entryFrames=25, phase=0)
        self.assertEqual(0, receiver_phase_sample(row, True)["index"]["phase"])
        sample["index"]["scope"] = "INDEXED_RECEIVER_SUBMISSION_INTERVAL"
        self.assertNotIn("index", receiver_phase_sample(row, True))
        sample["submissionUs"] = 1_040_000
        self.assertNotIn("index", receiver_phase_sample(row, True))
        sample["submissionUs"] = 1_020_000
        self.assertEqual(0, receiver_phase_sample(row, True)["index"]["phase"])
        native = dict(sample, index=dict(sample["index"], controllerOriginMs=500))
        for field in ("samplePositionMs", "lowerPositionMs", "upperPositionMs"):
            native[field] += 500
        self.assertEqual(500, receiver_phase_sample(dict(row, receiverPhaseSample=native), True)
                         ["index"]["controllerOriginMs"])
        native["index"]["controllerOriginMs"] = 4999
        self.assertNotIn("index", receiver_phase_sample(dict(row, receiverPhaseSample=native), True))
        row.update(phase=0, actualPhase=0, phaseIndexed=True, phaseReady=True)
        self.assertNotIn("PHASE", assess(row, remote=True)["gaps"])
        self.assertIn("PHASE", assess(row, remote=True, secure=True)["gaps"])
        base = 1_745_000_000_000
        row["liveClock"] = dict(scope="PAIRED_PROGRAMME_SAMPLE", baseMs=base,
                                samplePositionMs=1000, sampleAgeMs=10, programmeUtcMs=base+1000)
        self.assertIn("PHASE", assess(row, remote=True, live=True)["gaps"])
        sample["index"].update(programmeBaseMs=base, controllerOriginMs=0)
        self.assertNotIn("PHASE", assess(row, remote=True, live=True, secure=True)["gaps"])
        sample["index"].pop("programmeBaseMs")
        sample["index"].pop("controllerOriginMs")
        sample["index"]["entryFrames"] = 50
        self.assertNotIn("index", receiver_phase_sample(row, True))
        sample["upperPositionMs"] -= 1
        self.assertIsNone(receiver_phase_sample(row, True))

    def test_unavailable_receiver_phase_is_open_without_a_started_attempt(self):
        row = dict(attempt(300_000_000), experiment="E6", state="OPEN", initiated=False,
                   reason="PAIRED_RECEIVER_PHASE_UNAVAILABLE", report={})
        result = assess(row, remote=True, live=True)
        self.assertFalse(result["initiated"])
        self.assertIn("PAIRED_RECEIVER_PHASE_UNAVAILABLE", result["gaps"])
        self.assertFalse(result["failures"])
        self.assertIsNone(result["elapsedNs"])

    def test_failures_and_unrestored_rows_stay_visible_by_build(self):
        from a12_qualification import campaign_coverage
        a, b = "a" * 40, "b" * 40
        row = dict(initiated=True, restored=False, state="OBSERVED", gaps=["CLOCK"], failures=["TIMEOUT"],
                   elapsedNs=230_000_000, submissionNs=None, upperBoundNs=None, session="one")
        cell = dict(surface="MOBILE", route="PHONE", secure=False, live=True, experiment="E4")
        results = campaign_coverage([dict(cell, build=1, sourceSha=a, attempts=[row])], [(1, a), (1, b)])
        reported = [next(c for c in report["cells"] if all(c[k] == v for k, v in cell.items()))
                    for report in results]
        self.assertEqual(["UNVERIFIED", "MISSING"], [c["status"] for c in reported])
        self.assertEqual({"TIMEOUT": 1}, reported[0]["failures"])
        self.assertEqual({"CLOCK": 1, "RESTORATION": 1}, reported[0]["gaps"])
        self.assertEqual(0, reported[0]["displayTimings"])


class PairedResourceTest(unittest.TestCase):
    def strata(self):
        from a12_pairs import CONDITIONS, DIMENSIONS
        def arm(name, delay):
            attempts = []
            for session in range(6):
                obs = dict.fromkeys(CONDITIONS, 1)
                obs.update(continuity="Observed", attemptCpuMs=30, attemptWallNs=1000000000, pssKb=14000,
                           process="WARM", tower=False, speedMilli=1000)
                attempts.append(dict(run="run"+str(session), session=str(session), observations=obs,
                    uiWindow=dict(frames=40, lostReports=0, overDeadline=1, p95Ms=15, stalls100Ms=0),
                    actualPhase=None, initiated=True, gaps=[], failures=[], restored=True, state="OBSERVED",
                    elapsedNs=delay, inclusiveNs=delay+10))
            return dict(dict.fromkeys(DIMENSIONS, "same"), candidate=name, attempts=attempts)
        return [arm("BASELINE", 500000000), arm("QUEUE", 400000000)]

    def test_live_rows_cannot_pair_by_coincident_player_position(self):
        from a12_pairs import matched
        arms = self.strata()
        for arm in arms:
            arm["live"] = True
        result, = matched(arms)
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertEqual({"UNVERIFIED_LIVE_CLOCK": 12}, result["blocked"])
        self.assertFalse(result["sessionMedians"])

    def test_matching_live_programme_does_not_match_by_sliding_window_position(self):
        from a12_pairs import matched
        base = 1_745_000_000_000
        arms = self.strata()
        for index, arm in enumerate(arms):
            arm.update(live=True, route="PHONE", receiverOwned=False, experiment="E5")
            for row in arm["attempts"]:
                row["liveClock"] = dict(scope="LOCAL_MEDIA_WINDOW", baseMs=base-index*100,
                                        samplePositionMs=1000+index*100, sampleAgeMs=0, programmeUtcMs=base+1000)
                row["observations"]["positionMs"] = 1000+index*100
        result, = matched(arms)
        self.assertEqual("DESCRIPTIVE_ONLY", result["status"])
        self.assertEqual(6, result["sessionMedians"]["motionNs"]["n"])
        row = arms[1]["attempts"][0]
        row["liveClock"].update(baseMs=base, programmeUtcMs=base+1100)
        result, = matched(arms)
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertFalse(result["sessionMedians"])

    def test_grandvisor_sender_upper_bound_never_populates_display_timing(self):
        from a12_pairs import matched
        base = 1_745_000_000_000
        arms = self.strata()
        for arm in arms:
            arm.update(live=True, route="GRANDVISOR", receiverOwned=True, experiment="E5")
            for row in arm["attempts"]:
                row["observations"]["decoders"] = 0
                row.update(liveClock=dict(scope="PAIRED_PROGRAMME_SAMPLE", baseMs=base,
                    samplePositionMs=1000, sampleAgeMs=30, programmeUtcMs=base+1000),
                    upperBoundNs=row["elapsedNs"], elapsedNs=None, inclusiveNs=None,
                    state="OPEN", gaps=["RECEIVER_PROOF", "RECEIVER_UPPER_BOUND_ONLY", "CONTINUITY"],
                    receiverContinuity=dict(decoder="OBSERVED", audioSinkProgress="ADVANCING"))
        result, = matched(arms)
        self.assertEqual("DESCRIPTIVE_ONLY", result["status"])
        self.assertNotIn("motionNs", result["sessionMedians"])
        self.assertEqual(6, result["sessionMedians"]["receiverUpperNs"]["n"])
        arms[1]["attempts"][0]["receiverContinuity"]["audioSinkProgress"] = "CONFIGURATION_ONLY"
        result, = matched(arms)
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertEqual({"RECEIVER_CONTINUITY_UNVERIFIED": 1}, result["blocked"])

    def test_e4_compares_manual_and_injected_director_for_the_same_candidate(self):
        from a12_pairs import matched_controllers
        manual, director = self.strata()
        for index, arm in enumerate((manual, director)):
            arm.update(experiment="E4", arm="MATCHED", candidate="ACQUISITION", route="PHONE",
                       controller=("PICKER","DIRECTOR")[index], operation=("ADD","DIRECTOR_REPLAY")[index],
                       injected=(None,True)[index])
            for row in arm["attempts"]:
                row["actualPhase"] = 1
                row["observations"].update(phaseIndexed=True, phaseReady=True, entryUs=1_000_000,
                    entryEndUs=2_920_000, entryFrames=96, positionMs=1020, offsetUs=20_000)
        result, = matched_controllers([director, manual])
        self.assertEqual("ACQUISITION", result["candidate"])
        self.assertEqual("DESCRIPTIVE_ONLY", result["status"])
        self.assertEqual(6, result["sessionMedians"]["motionNs"]["n"])
        director["attempts"][0]["gaps"] = ["UNPAIRED_READINESS"]
        result, = matched_controllers([manual, director])
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertFalse(result["sessionMedians"])
        director["operation"] = "DIRECTOR_NATURAL"
        result, = matched_controllers([manual, director])
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertEqual({"UNMATCHED_OR_AMBIGUOUS": 6}, result["blocked"])

    def test_duplicate_stratum_cannot_hide_an_unrestored_attempt(self):
        from a12_pairs import matched
        baseline, candidate = self.strata()
        extra = dict(candidate, attempts=[dict(candidate["attempts"][0], restored=False)])
        for order in ([baseline, extra, candidate], [candidate, baseline, extra]):
            result, = matched(order)
            self.assertEqual("INCOMPLETE", result["status"])
            self.assertEqual({"UNMATCHED_OR_AMBIGUOUS": 1}, result["blocked"])
            self.assertFalse(result["sessionMedians"])

    def test_pair_by_owner_and_conditions_never_export_order(self):
        from a12_pairs import matched
        arms = self.strata()
        a, = matched(arms)
        arms[0]["attempts"].reverse()
        self.assertEqual([a], matched(arms[::-1]))
        self.assertEqual("DESCRIPTIVE_ONLY", a["status"])
        self.assertEqual([-100000000]*2, a["sessionMedians"]["motionNs"]["medianDelta95"])
        self.assertEqual(500000010, a["sessionMedians"]["motionNs"]["baselineP95"])

    def test_never_cherry_pick_a_survivor(self):
        from a12_pairs import matched
        for change in ("loss", "extra", "clock", "driver", "phase", "rollback"):
            arms = self.strata()
            rows = arms[1]["attempts"]
            if change == "loss":
                rows[0]["uiWindow"]["lostReports"] = 1
            elif change == "extra":
                rows.append(rows[0])
            elif change == "clock":
                rows[0]["gaps"].append("CLOCK")
            elif change == "driver":
                rows[0]["observations"]["actualDriver"] = 3
            elif change == "phase":
                rows[0]["actualPhase"] = 3
            else:
                rows[0]["restored"] = False
            a, = matched(arms)
            self.assertEqual("INCOMPLETE", a["status"])
            self.assertFalse(a["sessionMedians"])

    def test_malformed_ui_counters_block_resource_comparison(self):
        from a12_pairs import matched
        for field, value in (("frames", "10"), ("frames", True), ("frames", -1),
                             ("overDeadline", False), ("overDeadline", 0.0),
                             ("lostReports", False)):
            with self.subTest(field=field, value=value):
                arms = self.strata()
                arms[1]["attempts"][0]["uiWindow"][field] = value
                result, = matched(arms)
                self.assertEqual("INCOMPLETE", result["status"])
                self.assertEqual({"MISSING_RESOURCES": 1}, result["blocked"])
                self.assertFalse(result["sessionMedians"])

    def test_equal_build_numbers_cannot_match_arms_from_different_source_commits(self):
        from a12_pairs import matched
        arms = self.strata()
        arms[0]["sourceSha"], arms[1]["sourceSha"] = "a" * 40, "b" * 40
        result, = matched(arms)
        self.assertEqual("b" * 40, result["sourceSha"])
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertEqual({"UNMATCHED_OR_AMBIGUOUS": 6}, result["blocked"])
        self.assertFalse(result["sessionMedians"])

    def test_indexed_arms_use_the_verified_parent_and_phase_at_dispatch(self):
        from a12_pairs import matched
        arms = self.strata()
        for index, arm in enumerate(arms):
            arm["experiment"] = "E6"
            for r in arm["attempts"]:
                r["actualPhase"] = 1
                r["observations"].update(phaseIndexed=True, phaseReady=True, entryUs=1_000_000,
                                         entryEndUs=2_920_000, entryFrames=96, positionMs=1020+index,
                                         offsetUs=20000+index*1000)
        result, = matched(arms)
        self.assertEqual("DESCRIPTIVE_ONLY", result["status"])
        victim = arms[1]["attempts"][0]["observations"]
        victim.update(positionMs=1040, offsetUs=40000)
        result, = matched(arms)
        self.assertEqual("INCOMPLETE", result["status"])
        self.assertEqual(1, result["blocked"]["MISSING_WORKLOAD"])
        self.assertFalse(result["sessionMedians"])

    def test_different_programme_or_network_cannot_supply_the_missing_arm(self):
        from a12_pairs import matched
        for field in ("content", "main", "networkEpoch", "programmeHeight"):
            arms = self.strata()
            arms[1]["attempts"][0]["observations"][field] += 1
            result, = matched(arms)
            self.assertEqual("INCOMPLETE", result["status"])
            self.assertFalse(result["sessionMedians"])
