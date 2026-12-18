import os
import unittest
from pathlib import Path
from unittest.mock import patch
import plan_i_reuse as r

ROOT=Path(__file__).resolve().parents[1]
WF=(ROOT/r.WORKFLOW).read_text()

class PlanIReuseTests(unittest.TestCase):
    def test_dependency_invalidation(self):
        self.assertTrue(r.changed_ok("apk",["scripts/plan_i_campaign.py",r.WORKFLOW,"docs/example.md"]))
        for file in ("app/src/main/java/app/grandvisor/TrackMap.kt",
                     "app/src/androidTest/java/app/grandvisor/OverlayProductionComparisonAndroidTest.kt",
                     "app/build.gradle.kts","native/architecture-g/Cargo.lock",
                     "tools/generate_rust_feed_benchmark.py","unknown.py"):
            self.assertFalse(r.changed_ok("apk",[file]),file)
        self.assertTrue(r.changed_ok("native",list(r.HUD_ONLY)))
        self.assertTrue(r.changed_ok("m66",list(r.HUD_ONLY)))
        self.assertTrue(all(r.changed_ok(kind,list(r.PLAN_J_ISOLATED_ONLY)) for kind in ("native","browser","m66","m75")))
        self.assertFalse(r.changed_ok("apk",list(r.PLAN_J_ISOLATED_ONLY)))
        self.assertFalse(r.changed_ok("host",list(r.PLAN_J_ISOLATED_ONLY)))
        self.assertFalse(r.changed_ok("m75",["scripts/ci_ffmpeg.sh"]))
        for kind in ("native","browser","m66","m75"):
            self.assertFalse(r.changed_ok(kind,["native/architecture-g/src/lib.rs"]))
        self.assertFalse(r.compatible("host","a"*40,"b"*40))

    def test_device_gate_repair_reuses_only_independent_host_proofs(self):
        paths = [
            "app/src/androidTest/java/app/grandvisor/A1ComposedRelayoutAndroidTest.kt",
            "app/src/androidTest/java/app/grandvisor/tiled/HevcComposedPlaybackInstrumentationTest.kt",
            "scripts/plan_i_reuse.py", "scripts/test_plan_i_reuse.py",
            "docs/PITWALL_PERFORMANCE_AUDIT_PLAN.md",
        ]
        for kind in ("native", "browser", "m66", "m75"):
            self.assertTrue(r.changed_ok(kind, paths), kind)
        for kind in ("apk", "host"):
            self.assertFalse(r.changed_ok(kind, paths), kind)

    def test_exact_command_contract(self):
        for kind,job in r.JOBS.items():
            original=r.step_contract(WF,kind)
            self.assertEqual(original,r.step_contract(WF.replace("name: Plan I campaign admission (no release)","name: Different proof gate"),kind))
        self.assertNotEqual(r.step_contract(WF,"native"),r.step_contract(WF.replace("cargo test --locked","cargo test"),"native"))
        self.assertNotEqual(r.step_contract(WF,"apk"),r.step_contract(WF.replace("actions/setup-java@v4","actions/setup-java@v5"),"apk"))
        self.assertNotEqual(r.step_contract(WF,"host"),r.step_contract(WF.replace("host-regression.txt","different-report.txt"),"host"))

    def test_green_job_not_green_whole_run_required(self):
        job=dict(id=1,name=r.JOB_NAMES["native"],status="completed",conclusion="success",
                 steps=[dict(name=r.STEP_NAMES["native"],conclusion="success")])
        self.assertIs(job,r.good_job([job],job["name"],r.STEP_NAMES["native"]))
        self.assertIsNone(r.good_job([dict(job,conclusion="failure")],job["name"]))
        self.assertIsNone(r.good_job([dict(job,steps=[dict(name=r.STEP_NAMES["native"],conclusion="skipped")])],job["name"],r.STEP_NAMES["native"]))
        self.assertIsNone(r.good_job([job,job],job["name"]))
        self.assertEqual("g0-encrypted-stage-99-2",r.artifact_for(dict(id=99,run_attempt=2),"apk"))

    def test_run_inventory_since_1015(self):
        repo="cooldarshak/GrandVisor"
        base=dict(status="completed",head_branch=r.c.BRANCH,head_sha="a"*40,
                  head_repository={"full_name":repo},conclusion="failure")
        runs=[dict(base,id=1,run_number=1014),dict(base,id=2,run_number=1015),
              dict(base,id=3,run_number=1018,conclusion="success"),
              dict(base,id=4,run_number=1020,status="in_progress"),
              dict(base,id=5,run_number=1021),dict(base,id=6,run_number=1022,head_repository=None)]
        with patch.dict(os.environ,{"GITHUB_RUN_ID":"5"}),patch.object(r.c,"api",return_value=[{"workflow_runs":runs}]):
            self.assertEqual([3,2],[x["id"] for x in r.run_inventory(repo,"a"*40)])

    def test_workflow_fails_closed_and_keeps_original_source(self):
        validate=r.job_text(WF,"campaign_validate")
        self.assertIn("fetch-depth: 0",validate)
        self.assertIn("scripts/plan_i_reuse.py prepare",validate)
        self.assertIn("STAGING_KEY_MATERIAL:",validate)
        self.assertIn("needs.campaign_validate.outputs.apk_reused != 'true'",r.job_text(WF,"build"))
        for name in ("g0_critical","g0_soak","g0_emulator","campaign_priority_tv","campaign_priority_phone","campaign_breadth","campaign_repeat","campaign_endurance"):
            block=r.job_text(WF,name)
            self.assertIn("scripts/plan_i_reuse.py restore",block)
            self.assertIn("steps.reused_worker.outputs.reused != 'true'",block)
            self.assertIn("needs.campaign_validate.outputs.measured_source || github.sha",block)
            self.assertIn("sha256sum -c -",block)
        self.assertIn("needs.native_kernel_checks.result == 'success'",r.job_text(WF,"g0_critical"))
        self.assertIn("inputs.plan_i_phase == 'none'",r.job_text(WF,"g0_publish"))

    def test_partial_worker_candidate_requires_completed_measurement_step(self):
        step=dict(name="Run fresh matched cases without adaptive candidate elimination",status="completed",conclusion="failure")
        job=dict(name="worker",status="completed",conclusion="failure",steps=[step])
        self.assertIs(job,r.completed_benchmark_job([job],"worker"))
        self.assertIsNone(r.completed_benchmark_job([dict(job,conclusion="cancelled")],"worker"))
        self.assertIsNone(r.completed_benchmark_job([dict(job,steps=[dict(step,conclusion="skipped")])],"worker"))
        self.assertIsNone(r.completed_benchmark_job([job,job],"worker"))

    def test_raw_gate_repair_hash_is_pinned_and_production_not_allowlisted(self):
        actual=(ROOT/r.PRE_RAW_GATE_TEST).read_text().strip()
        # This digest is a historical compatibility boundary, not a requirement
        # that all later APK test harnesses remain byte-identical to Plan I.
        self.assertEqual(r.CURRENT_TEST_SHA,"92e569a7f8b8f4578e36bc3ba50a2f76d73fae7c9f2020ad9ec5a7b60f3354e5")
        self.assertIn("val researchLiveness=feedProof && traceHud && shortProtocol",actual)
        self.assertIn("if (!researchLiveness && scope",actual)
        self.assertIn("PLAN_I_LIVENESS_V2 ",actual)
        self.assertEqual({r.PRE_RAW_GATE_RUN,r.POST_RAW_GATE_RUN},set(r.PRIOR_HARNESS_EPOCHS))
        self.assertFalse(r.changed_ok("apk",[r.PRE_RAW_GATE_TEST]))

    def test_historical_raw_gate_reuse_rejects_unapproved_harness_changes(self):
        import hashlib
        from types import SimpleNamespace
        old_text="original harness"
        approved_text="reviewed liveness-only repair"
        actual=(ROOT/r.PRE_RAW_GATE_TEST).read_text().strip()
        epoch=dict(r.PRIOR_HARNESS_EPOCHS[r.POST_RAW_GATE_RUN],
                   test_sha=hashlib.sha256(old_text.encode()).hexdigest())
        old=epoch["tooling"]
        head="f"*40
        def check(head_text,extra_paths=()):
            def git(*args):
                if args[:3]==("diff","--name-only","--no-renames"):
                    return "\n".join((r.PRE_RAW_GATE_TEST,*extra_paths))
                if args[:2]==("diff","--name-only"):
                    return ""
                if args[0]=="rev-parse":
                    commit,path=args[1].split(":",1)
                    before,after=r.LIVENESS_PARSER_BLOBS[path.split("/")[-1]]
                    return before if commit==old else after
                if args[0]=="show":
                    commit,path=args[1].split(":",1)
                    return WF if path==r.WORKFLOW else old_text if commit==old else head_text
                raise AssertionError(args)
            with patch.object(r.subprocess,"run",return_value=SimpleNamespace(returncode=0)),patch.object(r.c,"git",side_effect=git):
                return r.prior_raw_gate_compatible(head,epoch)
        with patch.object(r,"CURRENT_TEST_SHA",hashlib.sha256(approved_text.encode()).hexdigest()):
            self.assertTrue(check(approved_text))
            self.assertFalse(check(approved_text+"\nnew release protocol"))
            self.assertFalse(check(approved_text,("app/src/main/java/app/grandvisor/AppState.kt",)))
        # The real historical pin must reject an arbitrary modified harness.
        self.assertFalse(check(actual+"\nadditional unreviewed change"))

if __name__=="__main__":unittest.main()
