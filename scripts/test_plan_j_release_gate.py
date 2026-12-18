import json
import tempfile
import unittest
from pathlib import Path
from plan_j_release_gate import verify,digest,verify_plan_j_playback,DEBUG,TESTS
from plan_j_playback_coverage import audit
import test_plan_j_playback_coverage as fixture
class ReleaseGateTest(unittest.TestCase):
    playback_receipt=("INSTRUMENTATION_STATUS: class=app.grandvisor.PlanJPlaybackMatrixAndroidTest\n"
                      "INSTRUMENTATION_STATUS: test=oneDecoderSurvivesEveryProfileAndScope\n"
                      "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\n")

    def test_named_playback_status_and_footer(self):
        valid=self.playback_receipt
        verify_plan_j_playback(valid)
        invalid=("OK (1 test)\n", valid.replace("oneDecoderSurvivesEveryProfileAndScope","wrong"),
                 valid.replace("PlanJPlaybackMatrixAndroidTest","OtherTest"),
                 valid.replace("CODE: 0","CODE: -2"),
                 valid+valid, valid+"INSTRUMENTATION_ABORTED: aborted\n",
                 valid+"FAILURES!!!\n", valid+"OK (1 test)\n")
        for report in invalid:
            with self.subTest(report=report), self.assertRaisesRegex(ValueError,"Plan J playback instrumentation"):
                verify_plan_j_playback(report)

    def test_complete_inventory_and_tamper(self):
        with tempfile.TemporaryDirectory() as td:
            root=Path(td);e=root/"evidence";e.mkdir()
            for name in (DEBUG,TESTS):
                p=root/name;p.parent.mkdir(parents=True,exist_ok=True);p.write_text(name)
            for n in range(1,9):
                d=e/f"plan-j-playback-{n}";d.mkdir()
                rows=[r.replace("feeds=8",f"feeds={n}") for r in fixture.PlaybackCoverageTest().fixture()]
                (d/"plan-j-playback.log").write_text("\n".join(rows))
                (d/"coverage.json").write_text(json.dumps(audit(n,rows)))
                (d/"instrumentation.txt").write_text(self.playback_receipt)
                (d/"apk-identities.sha256").write_text("".join(f"{digest(root/name)}  {name}\n" for name in (DEBUG,TESTS)))
            for n in (1,4,8):
                d=e/f"plan-j-playback-tv-{n}";d.mkdir()
                rows=fixture.PlaybackCoverageTest().tv_fixture(n)
                (d/"plan-j-playback.log").write_text("\n".join(rows))
                (d/"coverage.json").write_text(json.dumps(audit(n,rows,"tv")))
                (d/"instrumentation.txt").write_text(self.playback_receipt)
                (d/"apk-identities.sha256").write_text("".join(f"{digest(root/name)}  {name}\n" for name in (DEBUG,TESTS)))
            receipt=("INSTRUMENTATION_STATUS: class=app.grandvisor.A1ComposedRelayoutAndroidTest\n"
                     "INSTRUMENTATION_STATUS: test=fiveToOneKeepsMapAndTowerAndRestoresCorrectDirectPicture\n"
                     "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\n")
            for path in (e/"plan-j-playback-5",e/"plan-j-playback-tv-4"):
                (path/"a1-composed-relayout.txt").write_text(receipt)
            report=verify(e,"a"*40,"b"*64,root)
            self.assertEqual(report["a1ComposedRelayoutDevices"],["phone","tv"])
            (e/"plan-j-playback-tv-4"/"a1-composed-relayout.txt").write_text(receipt.replace("CODE: 0","CODE: -2"))
            with self.assertRaisesRegex(ValueError,"A1 composed relayout"):
                verify(e,"a"*40,"b"*64,root)
            (e/"plan-j-playback-tv-4"/"a1-composed-relayout.txt").write_text(receipt)
            self.assertEqual(report["cases"],844)
            self.assertEqual(report["overlapCases"],176)
            (e/"plan-j-playback-8"/"instrumentation.txt").write_text("OK (1 test)\n")
            with self.assertRaisesRegex(ValueError,"Plan J playback instrumentation"):
                verify(e,"a"*40,"b"*64,root)
            (e/"plan-j-playback-8"/"instrumentation.txt").write_text(self.playback_receipt)
            (e/"plan-j-playback-8"/"apk-identities.sha256").write_text("x  "+DEBUG+"\n")
            with self.assertRaisesRegex(ValueError,"different APK"):verify(e,"a"*40,"b"*64,root)
