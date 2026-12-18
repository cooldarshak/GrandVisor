import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import plan_i_focus_recover as f
import rust_feed_benchmark as r
import plan_i_continuous as c
import plan_i_reuse as reuse

ROOT=Path(__file__).resolve().parents[1]

class RecoveryTests(unittest.TestCase):
    def samples(self):
        return [dict(chunk=str(i),speed="1.0",case="compose",feeds="4",quality="sd576",fresh="10") for i in range(1,21)]

    def test_actual_android_float_token_and_exact_identity(self):
        job=dict(feeds=4,quality="sd576");case=dict(variant="compose")
        self.assertFalse(r.validate_focus_samples(self.samples(),job,case))
        for k,v in (("speed","1x"),("speed","1.5"),("case","native"),("feeds","8"),("quality","mixed"),("chunk","21")):
            samples=self.samples();samples[0][k]=v
            with self.assertRaises(ValueError):r.validate_focus_samples(samples,job,case)
        samples=self.samples();samples[4]["fresh"]="0"
        self.assertTrue(r.validate_focus_samples(samples,job,case))
        with self.assertRaises(ValueError):r.validate_focus_samples(samples[:-1],job,case)

    def test_original_launch_and_only_known_parser_failure(self):
        w=dict(id="phone31-decision-04",profile_id="phone31",api=31,target="google_apis",arch="x86_64",device="pixel_2",ram="3072M")
        session=dict(id="continuous-abc",source=["phone31","sd576",50,4],windows=[["MAP","compose"]])
        names=["Run actions/checkout@v4","Fetch exact campaign test APK bundle","Restore exact APKs (runner verifies sealed hashes)","Run actions/download-artifact@v4","Run actions/upload-artifact@v4"]
        job=dict(conclusion="failure",steps=[dict(name=n,status="completed",conclusion="success") for n in names]+
            [dict(name=f.MEASUREMENT_STEP,status="completed",conclusion="failure")])
        logs="\n".join(["  api-level: 31","  target: google_apis","  arch: x86_64","  profile: pixel_2","  ram-size: 3072M","  cores: 2","Emulator booted.",f.SOURCE,
            "START continuous-abc ['phone31', 'sd576', 50, 4] 1","CONTINUOUS FAILED continuous-abc wrong focus sample identity"])
        with tempfile.TemporaryDirectory() as tmp:
            p=Path(tmp);(p/"continuous-abc").mkdir()
            (p/"worker-launch.txt").write_text(f"mode=campaign-tranche\nworker=phone31-decision-04\nstage=breadth\nsource={f.SOURCE}\nqualification=LAUNCH_DIAGNOSTIC_ONLY\n")
            f.verify_launch(job,logs,w,session,p)
            for bad in (logs.replace("wrong focus sample identity","decoder failed"),logs.replace("3072M","2048M"),logs.replace("Emulator booted.","")):
                with self.assertRaises(ValueError):f.verify_launch(job,bad,w,session,p)
            (p/"worker-launch.txt").write_text("wrong")
            with self.assertRaises(ValueError):f.verify_launch(job,logs,w,session,p)

    def test_exact_original_job_and_archive_identity(self):
        job=dict(name="worker",head_sha=f.SOURCE,run_id=f.RUN,run_attempt=1,status="completed")
        self.assertIs(job,f.job_by_name([job],"worker"))
        for bad in (dict(job,run_attempt=2),dict(job,status="in_progress"),dict(job,head_sha="wrong")):
            with self.assertRaises(ValueError):f.job_by_name([bad],"worker")
        with self.assertRaises(ValueError):f.job_by_name([job,job],"worker")

    def test_recovery_phase_cannot_launch_any_original_job(self):
        import re
        wf=(ROOT/reuse.WORKFLOW).read_text().split("\njobs:\n",1)[1]
        blocks=re.split(r"(?m)^  ([a-z0-9_]+):\n",wf)
        jobs=dict(zip(blocks[1::2],blocks[2::2]))
        self.assertIn("focus_recovery",jobs)
        for name,block in jobs.items():
            if name=="focus_recovery":
                self.assertIn("inputs.plan_i_phase == 'campaign-focus-recovery'",block)
                self.assertNotIn("android-emulator-runner",block)
                self.assertNotIn("setup-java",block)
                self.assertNotIn("gradlew",block)
            elif name=="focus_repair":
                self.assertIn("inputs.plan_i_phase == 'campaign-focus-recovery'",block)
                self.assertIn("phone31-decision-03 breadth",block)
                self.assertIn("Restore exact original APKs",block)
                self.assertNotIn("gradlew",block)
                self.assertEqual(1,block.count("uses: reactivecircus/android-emulator-runner@v2"))
            elif name=="plan_s_device_diagnostic":
                self.assertIn("inputs.plan_i_phase == 'plan-s-device-diagnostic'",block)
                self.assertNotIn("inputs.plan_i_phase == 'campaign-focus-recovery'",block)
            elif name in ("plan_s_1126_repair_prepare", "plan_s_layout_diagnostic"):
                condition = next(line for line in block.splitlines() if line.startswith("    if:"))
                self.assertIn("inputs.plan_i_phase == 'plan-s-device-diagnostic'", condition)
                checkpoint = ("47870515345:fixture-repair" if name == "plan_s_1126_repair_prepare"
                              else "47878275418:layout-diagnostic")
                self.assertIn(f"inputs.resume_run_id == '{checkpoint}'", condition)
            elif name in ("plan_s_1126_repair_workers", "plan_s_1126_repair_performance", "plan_s_1126_repair_diagnostic"):
                condition = next(line for line in block.splitlines() if line.startswith("    if:"))
                self.assertTrue(condition.startswith("    if: ${{ needs.plan_s_1126_repair_prepare.result == 'success'"))
            elif name == "plan_a21_player_pilot":
                condition = next(line for line in block.splitlines() if line.startswith("    if:"))
                self.assertIn("github.event_name == 'workflow_dispatch'", condition)
                self.assertIn("inputs.plan_i_phase == 'plan-v-phone-apk'", condition)
                self.assertIn("github.ref == 'refs/heads/native-rust'", condition)
                self.assertIn("needs.plan_v_host_regression.result == 'success'", condition)
                self.assertIn("grandvisor-a21-player-pilot-NOT-PRODUCTION", block)
            elif name in ("plan_v_native", "plan_v_host_regression", "plan_v_inputs", "plan_v_phone"):
                condition = next(line for line in block.splitlines() if line.startswith("    if:"))
                self.assertIn("inputs.plan_i_phase == 'plan-v-phone-apk'", condition)
                self.assertIn("github.event_name == 'workflow_dispatch'", condition)
                self.assertIn("github.ref == 'refs/heads/feature/architecture-g-rust-stitching'", condition)
            else:
                self.assertIn("inputs.plan_i_phase != 'campaign-focus-recovery'", block, name)
        runner=(ROOT/"scripts/plan_i_continuous.py").read_text()
        self.assertLess(runner.index('ci_resume.dump(directory/"execution-provenance.json"'),runner.rindex("measured=parse_session(directory,session,lookup)"))

    def test_pinned_original_job_logs_without_endpoint_dependency(self):
        audit=f.load_audit()
        self.assertEqual(30,len(audit))
        self.assertEqual(30,len({x["worker"] for x in audit.values()}))
        self.assertEqual(30,len({x["artifact"]["id"] for x in audit.values()}))
        for jid,entry in audit.items():
            job=dict(id=int(jid),run_attempt=1)
            w=dict(id=entry["worker"]);session=dict(id=entry["session"])
            self.assertEqual(entry["excerpt"],f.audited_logs(audit,job,w,session,entry["artifact"]))
            with self.assertRaises(ValueError):
                f.audited_logs(audit,job,w,session,dict(entry["artifact"],id=0))
            with self.assertRaises(ValueError):
                f.audited_logs(audit,dict(job,run_attempt=2),w,session,entry["artifact"])
            bad=dict(audit);bad[jid]=dict(entry,excerpt=entry["excerpt"]+"tampered")
            with self.assertRaises(ValueError):f.audited_logs(bad,job,w,session,entry["artifact"])
        self.assertNotIn('actions/jobs/',(ROOT/"scripts/plan_i_focus_recover.py").read_text())

if __name__=="__main__":unittest.main()
