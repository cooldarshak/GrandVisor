import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest
from plan_a31_recording import audit, correlate, digest, parse


class Recording(unittest.TestCase):
    def setUp(self):
        self.report=dict(run=123,sourceSha="a"*40,apkSha256="b"*64,actions=[
            dict(actionId="123:8",action="A22_CONTINUITY_0_TO_2",result="READY",
                 intentAtElapsedMs=1500,readinessObservedAtElapsedMs=1900)])
        self.sync=dict(run=123,sourceSha="a"*40,apkSha256="b"*64,anchors=[
            dict(elapsedMs=1000+i*1000,recordingPtsUs=i*1_000_000,uncertaintyUs=1000) for i in range(3)])
        self.trace=(list(range(0,2_000_001,20000)),(0,2_000_000),[])

    def test_timestamp_gaps_and_trailing_freeze_remain_visible(self):
        lines = [
            "[Parsed_showinfo_4] n: 0 pts: 0 pts_time:0 mean:[0] stdev:[1]",
            "[Parsed_showinfo_4] n: 1 pts: 101000 pts_time:.101 mean:[32] stdev:[55]",
            "[Parsed_ashowinfo_1] n:0 pts:0 pts_time:0 rate:48000 nb_samples:480",
            "[Parsed_ashowinfo_1] n:1 pts:1536 pts_time:.032 rate:48000 nb_samples:480",
            "[freezedetect @ test] lavfi.freezedetect.freeze_start: 0"]
        _,_,events=parse(lines)
        self.assertEqual({"AUDIO_TIMESTAMP_GAP","VIDEO_TIMESTAMP_GAP","NEAR_BLACK","FREEZE"},{r[0] for r in events})
        with self.assertRaises(ValueError):
            parse(lines+[lines[1]])

    def test_clock_identity_coverage_and_order(self):
        result=correlate(self.report,self.sync,self.trace)
        self.assertEqual(76,len(result["missing"]))
        self.assertEqual("PENDING",result["physicalAcceptance"])
        self.assertEqual("NO_ANOMALY_DETECTED",result["actions"][0]["status"])
        for field,value in (("apkSha256","e"*64),("run",44),("sourceSha","a")):
            with self.assertRaises(ValueError):
                correlate(self.report,dict(self.sync,**{field:value}),self.trace)
        self.report["actions"][0]["intentAtElapsedMs"]=1030
        self.assertEqual("OUTSIDE_SYNC_MARKS",correlate(self.report,self.sync,self.trace)["actions"][0]["reason"])
        self.sync["anchors"][1]["recordingPtsUs"]=1_020_000
        with self.assertRaises(ValueError):
            correlate(self.report,self.sync,self.trace)

    def test_short_campaign_keeps_recovery_windows_separate_from_planned_cases(self):
        selection = dict(self.report["actions"][0], action="A22_CONTINUITY_1_TO_4",
                         result="TERMINAL_COMPOSITION_FAILURE_RECOVERABLE")
        recovery = dict(selection, actionId="123:9", action="A31_RECOVERY_1_0",
                        intentAtElapsedMs=1920, readinessObservedAtElapsedMs=2300,
                        result="TERMINAL_COMPOSITION_FAILURE")
        self.report.update(campaignMode="QUALIFICATION", actions=[selection, recovery],
                           continuity=[dict(index=1, actionStart=0, actionEnd=2)])
        self.trace = self.trace[:2] + ([("FREEZE", 1_200_000, 1_250_000)],)
        result = correlate(self.report, self.sync, self.trace)
        self.assertEqual((29, 28), (result["expected"], len(result["missing"])))
        planned, restored = result["actions"]
        self.assertEqual("PLANNED_SELECTION", planned["actionScope"])
        self.assertEqual("RECOVERY_SELECTION", restored["actionScope"])
        self.assertEqual(1, restored["expectedFeeds"])
        self.assertEqual("TERMINAL_COMPOSITION_FAILURE", restored["appResult"])
        self.assertEqual("REVIEW", restored["status"])
        self.assertEqual(["FREEZE"], [event["kind"] for event in restored["events"]])
        self.assertEqual("PENDING", result["physicalAcceptance"])
        for bad in (dict(recovery, action="A31_RECOVERY_0_0"), dict(recovery, action="A31_RECOVERY_1_99")):
            self.report["actions"][1] = bad
            result = correlate(self.report, self.sync, self.trace)
            self.assertEqual("UNMATCHED_RECOVERY", result["actions"][1]["reason"])
        self.report["actions"][1] = recovery
        selection["actionId"] = "999:8"
        self.assertEqual("UNMATCHED_RECOVERY", correlate(self.report, self.sync, self.trace)["actions"][1]["reason"])
        selection["actionId"] = "123:8"
        selection["result"] = "READY"
        self.assertEqual("UNMATCHED_RECOVERY", correlate(self.report, self.sync, self.trace)["actions"][1]["reason"])

    @unittest.skipUnless(shutil.which("ffmpeg"),"FFmpeg required")
    def test_real_decoder_finds_inserted_black_freeze_and_audio_dropout(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp)
            clip=root/"fixture.mkv"
            subprocess.run(["ffmpeg","-nostdin","-loglevel","error","-f","lavfi","-i",
                "testsrc2=duration=2:size=160x90:rate=50,drawbox=color=black:t=fill:enable='between(t,0.5,0.8)'",
                "-f","lavfi","-i","sine=frequency=440:sample_rate=48000:duration=2,volume=0:enable='between(t,0.5,0.8)'",
                "-c:v","ffv1","-threads","1","-c:a","pcm_s16le",str(clip)],check=True,timeout=15)
            report=root/"campaign.json"
            report.write_text(json.dumps(self.report))
            self.sync.update(campaignSha256=digest(report),recordingSha256=digest(clip))
            result=audit(report,clip,self.sync)
            self.assertEqual(100,result["frames"])
            self.assertEqual("REVIEW",result["actions"][0]["status"])
            self.assertEqual({"NEAR_BLACK","FREEZE","SILENCE"},{r["kind"] for r in result["actions"][0]["events"]})
            self.sync["recordingSha256"]="c"*64
            with self.assertRaises(ValueError):
                audit(report,clip,self.sync)
