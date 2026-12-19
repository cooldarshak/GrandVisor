import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import zipfile

from scripts.a401_switch_timing import analyze, next_cut_ms, summaries, runtime_evidence


class A401SwitchTimingTest(unittest.TestCase):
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
            self.assertEqual(counts, {"cancelBuffer": 2, "cameraIncomplete": 1})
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

    def test_incompatible_evidence_is_not_combined(self):
        for field,value in (("playbackSpeed",2),("device","other"),("sourceSha","different")):
            with self.assertRaises(ValueError):
                analyze([self.report,dict(self.report,run=2,**{field:value})])
        with self.assertRaises(ValueError):
            analyze([self.report,dict(self.report,plannedSwitches=3)])
