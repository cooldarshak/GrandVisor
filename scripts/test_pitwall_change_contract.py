"""Regression tests for the pre-build coordinated-change contract."""
import unittest
import re
from pathlib import Path
from tempfile import TemporaryDirectory

from pitwall_change_contract import is_production, is_test, validate_change_set, PLAN, changed_paths
from run_g0_emulator_worker import run_owned_command


class CoordinatedChangeContractTests(unittest.TestCase):
    def test_production_without_plan_or_test_fails_both_conditions(self):
        issues = validate_change_set(["app/src/main/java/app/grandvisor/Viewer.kt"])
        self.assertEqual(2, len(issues))

    def test_plan_and_test_are_both_required(self):
        source = "app/src/main/java/app/grandvisor/Viewer.kt"
        test = "app/src/test/java/app/grandvisor/ViewerTest.kt"
        self.assertEqual(1, len(validate_change_set([source, PLAN])))
        self.assertEqual(1, len(validate_change_set([source, test])))
        self.assertEqual([], validate_change_set([source, PLAN, test]))

    def test_native_and_macrobenchmark_are_production_and_have_test_classification(self):
        self.assertTrue(is_production("native/architecture-g/src/engine.rs"))
        self.assertTrue(is_production("native/architecture-g/Cargo.lock"))
        self.assertTrue(is_production("macrobenchmark/src/main/java/PitwallBenchmark.kt"))
        self.assertTrue(is_production("macrobenchmark/build.gradle.kts"))
        self.assertTrue(is_test("macrobenchmark/src/androidTest/java/PitwallBenchmarkTest.kt"))
        self.assertTrue(is_test("native/architecture-g/src/engine.rs"))
        self.assertEqual(1,len(validate_change_set(["native/architecture-g/src/engine.rs"])))

    def test_merge_diff_includes_added_deleted_and_renamed_paths(self):
        import subprocess
        with TemporaryDirectory() as tmp:
            repo=Path(tmp)
            def git(*args):
                return subprocess.run(["git","-C",str(repo),*args],check=True,capture_output=True,text=True).stdout.strip()
            git("init","-q")
            git("config","user.email","contract@example.invalid")
            git("config","user.name","Contract Test")
            (repo/"gone.txt").write_text("base")
            (repo/"old-name.rs").write_text("base")
            git("add",".");git("commit","-qm","base");base=git("rev-parse","HEAD")
            git("checkout","-qb","feature")
            (repo/"gone.txt").unlink()
            (repo/"new-name.rs").write_text((repo/"old-name.rs").read_text())
            (repo/"old-name.rs").unlink()
            (repo/"native.rs").write_text("fn native() {}")
            git("add","-A");git("commit","-qm","feature");feature=git("rev-parse","HEAD")
            git("checkout","-q","-b","main",base)
            (repo/"main-only.txt").write_text("main")
            git("add","-A");git("commit","-qm","main change")
            git("merge","--no-ff","-qm","merge feature","feature")
            head=git("rev-parse","HEAD")
            changed=set(changed_paths("HEAD^1",head,repo))
            self.assertEqual({"gone.txt","old-name.rs","new-name.rs","native.rs"},changed)

    def test_worker_timeout_retires_owned_child_process_group(self):
        import os, sys, time, subprocess
        with TemporaryDirectory() as tmp:
            pid_file=Path(tmp)/"child.pid"
            child_code="import os,time;open(%r,'w').write(str(os.getpid()));time.sleep(20)" % str(pid_file)
            parent_code="import subprocess,sys,time;subprocess.Popen([sys.executable,'-c',sys.argv[1]]);time.sleep(20)"
            with self.assertRaises(subprocess.TimeoutExpired):
                run_owned_command([sys.executable,"-c",parent_code,child_code],os.environ.copy(),0.5)
            pid=int(pid_file.read_text())
            deadline=time.monotonic()+2
            while time.monotonic()<deadline:
                try:
                    os.kill(pid,0)
                    state=Path(f"/proc/{pid}/stat").read_text().rsplit(")",1)[1].split()[0]
                    if state=="Z":break
                except (ProcessLookupError,FileNotFoundError): break
                time.sleep(0.05)
            else:self.fail("timed-out worker left its child process alive")

    def test_jvm_proof_uses_same_stable_sdk_setup_as_full_apk(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/android-debug-apk.yml").read_text(encoding="utf-8")
        proof = workflow.split("  android_unit_proof:\n", 1)[1].split("\n  build:", 1)[0]
        self.assertIn('sdkmanager "platforms;android-36"', proof)
        self.assertNotRegex(proof, r'(?m)^\s*sdkmanager[^\n]*platforms;android-37')
        self.assertNotRegex(proof, r'(?m)^\s*test -s [^\n]*platforms/android-37')
        self.assertIn(":app:testDebugUnitTest", proof)
        self.assertIn("--tests app.grandvisor.OverlayRendererComparisonTest", proof)
        self.assertIn("--tests app.grandvisor.cast.local.CastTimingClockProbeTest", proof)
        self.assertIn("--tests app.grandvisor.scene.SceneOutputReadinessTest", proof)
        self.assertRegex((root / "app/build.gradle.kts").read_text(encoding="utf-8"), r'\bcompileSdk\s*=\s*37\b')

    def test_android12_minimum_and_constrained_tv_matrix(self):
        root = Path(__file__).resolve().parents[1]
        for module in ("app", "macrobenchmark"):
            gradle = (root / module / "build.gradle.kts").read_text(encoding="utf-8")
            self.assertRegex(gradle, r'\bminSdk\s*=\s*31\b')
        workflow = (root / ".github/workflows/android-debug-apk.yml").read_text(encoding="utf-8")
        self.assertNotRegex(workflow, r'(?m)^\s*(?:api-level|api):\s*29\s*$')
        matrix = workflow.split("  g0_emulator:\n", 1)[1].split("  g0_publish:\n", 1)[0]
        from emulator_shards import matrix as emulator_matrix
        self.assertIn("fromJSON((needs.build.outputs.test_matrix || needs.campaign_validate.outputs.test_matrix))", matrix)
        rows = emulator_matrix("serial", False)["include"]
        self.assertEqual({r["profile_id"] for r in rows}, {"phone31","phone36","tv31-lowram"})
        tv = next(r for r in rows if r["profile_id"] == "tv31-lowram")
        self.assertEqual((tv["api"],tv["target"],tv["arch"],tv["device"],tv["ram"],tv["mode"]),
                         (31,"android-tv","x86","tv_1080p","2048M","full"))
        self.assertIn("cores: 2", matrix)
        self.assertIn("matrix.profile_id", matrix)
        script = (root / "scripts/run_rendernode_instrumentation.sh").read_text(encoding="utf-8")
        for expected in ("PITWALL_TEST_PROFILE", "MEMTOTAL_KIB", "CPU_ONLINE",
                         "feature:android.software.leanback", "TCL_HARDWARE_PROOF=NO",
                         "mem >= 1000000 && mem <= 2200000"):
            self.assertIn(expected, script)

    def test_emulator_proof_runs_gates_but_never_publishes_installable_apks(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/android-debug-apk.yml").read_text(encoding="utf-8")
        self.assertIn("android_emulator_proof_only:", workflow)
        self.assertIn("inputs.android_emulator_proof_only && format('emulator-proof-{0}'", workflow)
        build = workflow.split("  build:\n", 1)[1].split("  g0_emulator:\n", 1)[0]
        self.assertIn("inputs.android_emulator_proof_only != true || github.ref == 'refs/heads/feature/architecture-g-rust-stitching'", build)
        self.assertIn(":app:assembleDebugAndroidTest", build)
        self.assertIn("Upload encrypted internal test bundle", build)
        emulator = workflow.split("  g0_emulator:\n", 1)[1].split("  g0_publish:\n", 1)[0]
        self.assertIn("needs.build.result == 'success'", emulator)
        self.assertIn("fromJSON((needs.build.outputs.test_matrix || needs.campaign_validate.outputs.test_matrix))", emulator)
        publish = workflow.split("  g0_publish:\n", 1)[1]
        self.assertIn("Require every emulator shard and both M75/M66 host proofs to succeed", publish)
        self.assertIn("Record test-only completion without APK publication", publish)
        for step in ("Download approved exact-source encrypted bundle",
                     "Restore verified APKs only after all gates",
                     "Upload debug APK", "Upload non-debuggable benchmark target APK",
                     "Upload physical-device FrameTimingMetric benchmark APK",
                     "Upload single-decoder instrumentation APK"):
            stanza = publish.split("- name: " + step, 1)[1].split("- name:", 1)[0]
            self.assertIn("inputs.android_emulator_proof_only != true", stanza)

    def test_full_ci_collects_independent_compile_and_lint_errors_and_fails_closed(self):
        root = Path(__file__).resolve().parents[1]
        workflow = (root / ".github/workflows/android-debug-apk.yml").read_text()
        step = workflow.split("- name: Run unit tests, including Kotlin analysis of real synthetic feeds",1)[1].split("- name:",1)[0]
        self.assertIn("--continue testDebugUnitTest",step)
        for task in (":app:lintDebug", ":app:compileDebugAndroidTestKotlin", ":app:compileBenchmarkKotlin", ":macrobenchmark:compileDebugKotlin", ":macrobenchmark:compileBenchmarkKotlin"):
            self.assertIn(task, step)
        self.assertIn("exit \"$TEST_STATUS\"",step)
        receiver = workflow.split("- name: Validate full-scene receiver protocol and JavaScript",1)[1].split("- name:",1)[0]
        self.assertIn("set -euo pipefail",receiver)
        self.assertIn("node tools/test_cast_layout_receiver.mjs",receiver)
        self.assertNotIn("run_cast_browser_pixel_proof.py",receiver)
        pixel = workflow.split("- name: Verify offline receiver pixels in Chromium",1)[1].split("- name:",1)[0]
        self.assertIn("!cancelled()",pixel)
        self.assertIn("set -euo pipefail",pixel)
        self.assertIn("run_cast_browser_pixel_proof.py --ci-offline-no-sandbox 2>&1 | tee",pixel)
        self.assertNotIn("continue-on-error",pixel)
        assemble = workflow.split("- name: Assemble debug APK",1)[1].split("- name:",1)[0]
        self.assertIn("--continue :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleBenchmark :macrobenchmark:assembleBenchmark",assemble)
        self.assertIn("PITWALL_MINIFIED_NATIVE_PROOF:",step)
        self.assertIn("PITWALL_MINIFIED_NATIVE_PROOF:",assemble)

    def test_g0_symbol_upload_requires_actual_producer_and_preserves_success_contract(self):
        workflow=(Path(__file__).resolve().parents[1] / ".github/workflows/android-debug-apk.yml").read_text()
        section=workflow.split("      - name: Verify G.0 signed native APK and build-ID-matched symbols",1)[1].split("      - name: Encrypt exact-source APKs",1)[0]
        self.assertIn("id: verify_g0_symbols",section)
        self.assertIn("steps.verify_g0_symbols.outcome == 'success'",section)
        self.assertIn("steps.verify_g0_symbols.outcome == 'failure'",section)
        self.assertIn("Successful G.0 verification must produce symbol evidence",section)
        self.assertIn("steps.g0_symbols_present.outputs.present == 'true'",section)
        self.assertIn("if-no-files-found: error",section)

    def test_workflow_changes_are_subject_to_same_contract(self):
        self.assertTrue(is_production(".github/workflows/android-debug-apk.yml"))
        self.assertEqual(2, len(validate_change_set([".github/workflows/android-debug-apk.yml"])))

    def test_script_changes_and_test_discovery(self):
        self.assertTrue(is_production("scripts/pitwall_change_contract.py"))
        self.assertTrue(is_test("scripts/test_pitwall_change_contract.py"))
        self.assertTrue(is_test("web/cast/receiver.test.mjs"))
        self.assertFalse(is_production("scripts/test_pitwall_change_contract.py"))

    def test_doc_only_or_test_only_does_not_trigger_an_apk_contract(self):
        self.assertEqual([], validate_change_set([PLAN, "README.md"]))
        self.assertEqual([], validate_change_set(["app/src/test/java/Test.kt"]))

    def test_test_and_plan_without_any_production_change_do_not_fail(self):
        self.assertEqual([], validate_change_set([PLAN, "scripts/test_other.py"]))

    def test_changes_across_phone_tv_cast_require_one_coordinated_ledger(self):
        files = ["app/src/main/java/app/grandvisor/Viewer.kt",
                 "app/src/main/java/app/grandvisor/cast/local/PitwallReceiverActivity.kt",
                 "app/src/test/java/app/grandvisor/CastTest.kt", PLAN]
        self.assertEqual([], validate_change_set(files))


if __name__ == "__main__":
    unittest.main()
