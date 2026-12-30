import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

from a12_qualification import assess, summarize, timeline


def attempt(duration, index=1, category="FRESH_NETWORK"):
    start = 9_000_000_000_000_000
    return dict(index=index, experiment="E4", arm="MATCHED", intent=index, intentNs=start, prepNs=0,
                requestedHeight=540, actualHeight=540, elapsedNs=duration, state="OBSERVED", initiated=True,
                report=dict(intent=index, dropped=0, clock="MONOTONIC", frameEvidenceScope="EGL_COMPOSITOR_TIMESTAMP",
                            outcome="MOVING_REQUESTED_ATLAS", firstMovingCodecPtsUs=20, confirmedMovingCodecPtsUs=40,
                            tapMonotonicNs=start+10, firstMovingNs=start+100, confirmedMovingNs=start+duration,
                            a7=dict(intent=index, senderOnly=False, continuityObserved=True, category=category)))


class Qualification(unittest.TestCase):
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
