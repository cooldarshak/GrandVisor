import unittest
import zipfile
from pathlib import Path
from tempfile import TemporaryDirectory

from plan_t_phone_apk import ci, native_inventory, test_count, validate_inputs, validate_run

WORKFLOW = """on:
  workflow_dispatch:
permissions:
  contents: read
jobs:
  build:
    run: build-native
  plan_s_layout_diagnostic:
    run: assemble
"""


class CombinedApkTest(unittest.TestCase):
    def test_native_inventory_rejects_missing_frame_pacing_backend(self):
        with TemporaryDirectory() as tmp:
            apk = Path(tmp) / "test.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64"):
                    archive.writestr(f"lib/{abi}/libpitwall_g0.so", b"fixture")
            with self.assertRaisesRegex(ValueError, "HUD ABI"):
                native_inventory(apk)

    def test_native_dependency_and_compiler_changes_require_full_build(self):
        validate_inputs(["app/src/main/java/app/grandvisor/Viewer.kt", ci.WORKFLOW], WORKFLOW,
                        WORKFLOW.replace("run: assemble", "run: phone-tests"))
        for path in ("native/src/lib.rs", "gradle.properties", "app/build.gradle.kts",
                     "app/src/main/jniLibs/lib.so", "scripts/ci_compile_cache.gradle"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                validate_inputs([path], WORKFLOW, WORKFLOW)
        with self.assertRaises(ValueError):
            validate_inputs([ci.WORKFLOW], WORKFLOW, WORKFLOW.replace("build-native", "change-native"))

    def test_baseline_must_be_successful_and_on_the_same_branch(self):
        repo = "cooldarshak/GrandVisor"
        run = dict(head_branch=ci.BRANCH, path=ci.WORKFLOW, head_repository=dict(full_name=repo),
                   status="completed", conclusion="success")
        validate_run(run, repo)
        for key, value in (("head_branch", "main"), ("conclusion", "cancelled"),
                           ("head_repository", dict(full_name="another/repo"))):
            with self.subTest(key=key), self.assertRaises(ValueError):
                validate_run(dict(run, **{key: value}), repo)

    def test_phone_publication_waits_for_four_android_cases(self):
        repo = Path(__file__).resolve().parents[1]
        workflow = (repo / ci.WORKFLOW).read_text().split("\n  plan_s_layout_diagnostic:\n")[1]
        self.assertLess(workflow.index("bash scripts/plan_t_phone_instrumentation.sh"), workflow.index("name: pitwall-combined-phone-apk"))
        from emulator_shards import PROFILES
        api, target, arch, profile, ram = PROFILES["phone31"]
        for field, value in (("api-level", api), ("target", target), ("arch", arch), ("profile", profile), ("ram-size", ram)):
            self.assertIn(f"{field}: {value}", workflow)
        script = (repo / "scripts/plan_t_phone_instrumentation.sh").read_text()
        self.assertIn(r"OK \(4 tests\)", script)
        for case in ("SingleFeedRelayoutAndroidTest", "visibleFallbackHandoffAndCancellationRestoreRealMedia3Decoder",
                     "productionViewerLayersReuseMatchesFreshClearCapture"):
            self.assertIn(case, script)

    def test_skipped_and_missing_fixture_results_fail(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with self.assertRaises(ValueError):
                test_count(root)
            report = root / "TEST-one.xml"
            report.write_text('<testsuite><testcase name="testWarm"><skipped/></testcase></testsuite>')
            with self.assertRaises(ValueError):
                test_count(root)
