import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from a12_qualification import assess, summarize, timeline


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
        row["report"]["receiver"] = dict(senderReceiptNs=row["intentNs"]+400_000_000,
                                           receiverMotionNs=200_000_000)
        for item in (dict(videoDecoders=2), dict(sameDecoder=False), dict(drops=3), dict(underruns=1)):
            row["report"]["receiver"].update(item)
            self.assertIn("CONTINUITY", assess(row, remote=True)["failures"])
            row["report"]["receiver"].pop(next(iter(item)))
        row["report"]["receiver"].update(underruns=1)
        row.update(intent=42)
        self.assertNotIn("CONTINUITY", assess(row, remote=True)["failures"])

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
        row["report"]["receiver"] = dict(senderReceiptNs=row["intentNs"]+600_000_000,
                                         receiverMotionNs=450_000_000)
        self.assertNotIn("RECEIVER_DEADLINE", assess(row, remote=True)["failures"])

    def test_video_breakdown_does_not_mix_requests_or_programme(self):
        row = attempt(600_000_000)
        row.update(operation="ADD", feedCount=2, actualDriver="23")
        start = row["intentNs"]
        video = dict(role="VIDEO", lane=1, completed=True, requestId=30, bytes=512,
                     beginNs=start+10_000_000, endNs=start+550_000_000,
                     beforeUpstreamMs=50, upstreamToFirstByteMs=240)
        row["report"]["reads"] = [dict(video, lane=0, upstreamToFirstByteMs=1),
                                   dict(video, completed=False, upstreamToFirstByteMs=1),
                                   dict(video, beginNs=start-1), video,
                                   dict(video, requestId=31, beforeUpstreamMs=5, upstreamToFirstByteMs=400)]
        for op in ("ADD", "DIRECTOR_REPLAY", "DIRECTOR_NATURAL"):
            row.update(operation=op)
            self.assertEqual(dict(readIndex=3, intentToReadNs=10_000_000, readToDispatchNs=50_000_000,
                                  dispatchToBodyNs=240_000_000, bodyToMotionNs=300_000_000),
                             assess(row)["videoStages"])
        row.update(operation="BATCH")
        self.assertEqual({}, assess(row)["videoStages"])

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
                    prefix = f"runs/{session}-{i}/"
                    prefixes.append(prefix)
                    run = dict(schema=1, id=session, session=session, part=i, surface="MOBILE", route="PHONE",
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
            self.assertEqual(3, group["sessions"])
            self.assertEqual(0, group["remainingAttempts"])
            self.assertEqual(0, group["remainingSessions"])
            self.assertTrue(all(r["status"] == "Open" for r in output["matrix"]))

    def test_stale_receiver_mismatch_is_neither_a_bound_nor_a_failure(self):
        row = attempt(100_000_000)
        row.update(evidence="INTENT_MISMATCH", state="OPEN")
        row["report"]["receiver"] = dict(senderReceiptNs=row["intentNs"]+900_000_000,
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
            cast = checkpoint("cast.zip",2,False,"GOOGLE")
            for paths in ([first,final,cast],[cast,final,first]):
                result = summarize(paths)
                self.assertFalse(result["incompleteOrInvalid"])
                self.assertEqual({"PHONE":True,"GOOGLE":False},
                                 {g["route"]:g["restorationVerified"] for g in result["strata"]})
            for paths in ([final,conflict],[conflict,final]):
                self.assertFalse(summarize(paths)["strata"][0]["restorationVerified"])

    def test_late_receiver_ack_is_not_a_presentation_measurement(self):
        row = attempt(150_000_000)
        row["report"]["receiver"] = dict(senderReceiptNs=row["intentNs"]+900_000_000,
                                           receiverMotionNs=100_000_000)
        result = assess(row, remote=True)
        self.assertIsNone(result["elapsedNs"])
        self.assertEqual(900_000_000, result["upperBoundNs"])
        self.assertEqual([], result["failures"])
        row["report"]["receiver"]["receiverMotionNs"] = 700_000_000
        self.assertIn("RECEIVER_DEADLINE", assess(row, remote=True)["failures"])


if __name__ == "__main__":
    unittest.main()
