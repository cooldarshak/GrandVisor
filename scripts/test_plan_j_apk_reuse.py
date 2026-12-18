"""Independent APK selection must fail closed and retain exact original runtime bytes."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import plan_j_apk_reuse as r

ROOT = Path(__file__).resolve().parents[1]
WF = (ROOT/r.ci.WORKFLOW).read_text()


class IndependentApkReuseTest(unittest.TestCase):
    def make_bundle(self, root, test_code=b"old-tests"):
        files = {
            r.DEBUG: b"app-original",
            Path("app/build/outputs/apk/benchmark/app-benchmark.apk"): b"benchmark-original",
            Path("macrobenchmark/build/outputs/apk/benchmark/macrobenchmark-benchmark.apk"): b"macro-original",
            Path(r.stage.BASELINE): b"predecessor",
        }
        for path, data in files.items():
            dest = root/path
            dest.parent.mkdir(parents=True, exist_ok=True)
            dest.write_bytes(data)
        dest = root/r.TEST
        dest.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(dest, "w") as z:
            z.writestr("assets/generated.mp4", b"fixture")
            z.writestr("classes.dex", test_code)
        return r.apk_files(root)

    def test_only_test_kotlin_and_narrow_tooling_allowed(self):
        self.assertTrue(r.test_source("app/src/androidTest/java/a/Test.kt"))
        for path in ("app/src/main/java/a/Test.kt", "app/src/androidTest/assets/a.mp4",
                     "app/src/androidTest/AndroidManifest.xml", "app/build.gradle.kts",
                     "native/architecture-g/src/lib.rs", "scripts/ci_compile_cache.gradle",
                     "tools/generate_rust_feed_benchmark.py"):
            with self.subTest(path=path), patch.object(r.subprocess,"run"), patch.object(r.ci,"git",return_value=path):
                with self.assertRaisesRegex(ValueError,"inputs changed"):
                    r.compatible("a"*40,"b"*40)

    def test_contract_preserves_full_build_commands(self):
        original = r.build_contract(WF)
        self.assertEqual(original, r.build_contract(WF.replace("fetch-depth: 0","fetch-depth: 2")))
        mutated = WF.replace(":app:assembleDebug :app:assembleDebugAndroidTest",
                             ":app:assembleDebugAndroidTest",1)
        self.assertNotEqual(original,r.build_contract(mutated))
        self.assertNotEqual(original,r.build_contract(WF.replace("distribution: temurin","distribution: other")))

    def test_receipt_checks_every_runtime_apk_and_test_identity(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            old = root/"old"; new = root/"new"
            identities = self.make_bundle(old)
            actual = self.make_bundle(new,b"new-tests")
            paths = ["app/src/androidTest/java/a/Test.kt"]
            receipt = dict(schema=1, originalSource="a"*40, toolingSource="b"*40,
                           changedPaths=paths, originalApks=identities, stagedApks=actual,
                           rebuildInstrumentation=True, testSource="b"*40)
            with patch.object(r,"compatible",return_value=paths):
                self.assertEqual(r.verify_receipt(receipt,"b"*40,new),receipt)
                for path in identities:
                    if path==r.TEST.as_posix():
                        continue
                    changed = dict(receipt, originalApks=dict(identities,**{path:"0"*64}))
                    with self.assertRaisesRegex(ValueError,"production identity"):
                        r.verify_receipt(changed,"b"*40,new)
                with self.assertRaisesRegex(ValueError,"staged receipt"):
                    r.verify_receipt(dict(receipt,stagedApks=identities),"b"*40,new)
            # No test source change: both exact APKs can be retained.
            with patch.object(r,"compatible",return_value=[]):
                unchanged=dict(receipt, changedPaths=[], stagedApks=identities,
                               rebuildInstrumentation=False,testSource="a"*40)
                self.assertEqual(r.verify_receipt(unchanged,"b"*40,old),unchanged)

    def test_finish_discards_incidental_gradle_app_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp); saved=root/"original"; checkout=root/"checkout"
            old=self.make_bundle(saved)
            self.make_bundle(checkout,b"new-tests")
            (checkout/r.DEBUG).write_bytes(b"incidental build")
            receipt=dict(originalApks=old,originalBuild=1170,rebuildInstrumentation=True,toolingSource="b"*40,
                         originalSource="a"*40)
            r.ci.dump(root/"provenance.json",receipt)
            def aapt(args,**kwargs):
                if "xmltree" in args:
                    return 'A: android:targetPackage(0x01010021)="app.grandvisor"'
                return "package: name='app.grandvisor.test'" if "androidTest" in args[-1] else "package: name='app.grandvisor' versionCode='102340'"
            env=root/"env"
            with patch.dict(os.environ,{"GITHUB_ENV":str(env)}), patch.object(r,"cert",return_value="same"), patch.object(r.subprocess,"check_output",side_effect=aapt):
                r.finish(root,checkout,root/"tools")
            actual=r.apk_files(checkout)
            self.assertEqual(actual[r.DEBUG.as_posix()],old[r.DEBUG.as_posix()])
            self.assertNotEqual(actual[r.TEST.as_posix()],old[r.TEST.as_posix()])
            self.assertEqual(r.ci.read(root/"provenance.json")["stagedApks"],actual)

    def test_asset_hashes_reject_duplicate_or_traversal(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk=Path(tmp)/"test.apk"
            with zipfile.ZipFile(apk,"w") as z:
                z.writestr("assets/../bad",b"x")
            with self.assertRaisesRegex(ValueError,"unsafe"):
                r.asset_hashes(apk)

    def test_new_gh_log_escape_guard_retries_only_known_error(self):
        log = "\n".join("2026-12-10T05:10:59Z   "+line for line in (
            "PITWALL_MINIFIED_NATIVE_PROOF: 1", "PITWALL_ENABLE_HUD_SWAPPY: 1",
            "PITWALL_BUILT_AT: Dec 10, 05:10", "PITWALL_CAST_RECEIVER_ID: "))
        denied = subprocess.CompletedProcess([],1,"","the response contains terminal escape sequences")
        good = subprocess.CompletedProcess([],0,log,"")
        with patch.dict(os.environ,{"PITWALL_CAST_RECEIVER_ID":""}), patch.object(
                r.subprocess,"run",side_effect=[denied,good]) as run:
            self.assertEqual(r.original_environment("owner/repo",123),"Dec 10, 05:10")
            self.assertIn("--allow-escape-sequences",run.call_args.args[0])
            self.assertTrue(run.call_args.kwargs["capture_output"])
        with patch.object(r.subprocess,"run",return_value=subprocess.CompletedProcess([],1,"","HTTP 404")) as run:
            with self.assertRaisesRegex(ValueError,"unable to retrieve"):
                r.original_environment("owner/repo",123)
            self.assertEqual(run.call_count,1)

    def test_a1_pixel_proof_reproduces_idle_viewer_and_retains_failure_image(self):
        fixture=(ROOT/"app/src/androidTest/java/app/grandvisor/A1ComposedRelayoutAndroidTest.kt").read_text()
        self.assertIn("state.chromeVisible=false",fixture)
        self.assertLess(fixture.index("state.chromeVisible=false"),fixture.index("fun sample():Picture?"))
        self.assertIn("view.player===survivor.feed.player",fixture)
        self.assertIn("surface.getLocationOnScreen(location)",fixture)
        self.assertIn("whites>=7",fixture)
        self.assertIn("difference>4.0",fixture)
        self.assertIn("state.towerOpen&&state.mapMode==MapMode.TRACK",fixture)
        self.assertIn("No parallel decoder during pixel proof",fixture)
        script=(ROOT/"scripts/run_plan_j_playback_matrix.sh").read_text()
        self.assertIn("cache/a1-relayout-last.png",script)
        self.assertLess(script.index("cache/a1-relayout-last.png"),script.index("verify_a1_relayout"))

    def test_workflow_keeps_release_gate_on_fresh_device_evidence(self):
        build = r.reuse.job_text(WF,"build")
        self.assertIn('Independent APK reuse - compile only changed instrumentation',build)
        self.assertIn(':app:assembleDebugAndroidTest',build)
        self.assertIn("inputs.production_reuse_run_id == ''",build)
        gate=r.reuse.job_text(WF,"campaign_regression_report")
        self.assertIn("--reuse-receipt",gate)
        self.assertIn('test "$PLAN_J_MATRIX" = success',gate)
        self.assertIn('for result in "$NATIVE" "$CRITICAL" "$PERF" "$SOAK"',gate)
        self.assertLess(gate.index("Verify phone 1–8"),gate.index("Upload debug APK only after"))
