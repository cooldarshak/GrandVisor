import json
from pathlib import Path
import re
import tempfile
import unittest
from unittest.mock import Mock, patch
import subprocess
from plan_a31_parity import A4_AVC_FIXTURES, a4_cases, inventory, review, digest, run_fixture


class Parity(unittest.TestCase):
    def setUp(self):
        work = tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.root = Path(work.name)
        self.source, self.apk = "a"*40, "b"*64

    def sample(self, i, outcome="OBSERVED"):
        f = self.root/f"{i}.log"
        f.write_text(f"fixture {i}")
        return dict(case="S22_ULTRA/single-8", outcome=outcome, reason="fixture",
                    appSourceSha=self.source, apkSha256=self.apk, physicalDeviceTag="device",
                    artifact=f.name, sha256=digest(f))

    def check(self, *records):
        return review(records,self.root,self.source,self.apk)

    def test_installed_fixture_sweep_keeps_failure_and_stops_on_package_replacement(self):
        class Device:
            command = ["adb","-s","fixture","shell","-T"]
            device_tag = "device"
            test = "c"*64
            def boot_epoch(self): return "boot"
            def apk_digest(self,package):
                return self.test if package.endswith(".test") else "b"*64

        device=Device()
        expected=["a.One#first","a.Two#second","a.Three#third","a.Four#fourth"]
        manifest=dict(sourceSha=self.source,apkSha256=self.apk,testApkSha256=device.test)
        def run(cmd,stdout,**options):
            cls,method=cmd[-2].split("#")
            if method=="second":
                raise subprocess.TimeoutExpired(cmd,options["timeout"])
            if method=="third":
                device.test="d"*64
            stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                          "INSTRUMENTATION_STATUS_CODE: 0\nOK (1 test)\n").encode())
            return subprocess.CompletedProcess(cmd,0)
        with patch("plan_a31_parity.cases",return_value=expected):
            results=run_fixture(device,manifest,self.source,self.root/"fixture",run)
        self.assertEqual("INCOMPLETE",results["outcome"])
        self.assertEqual(["OBSERVED","FAILED","FAILED"],[r["outcome"] for r in results["cases"]])
        self.assertEqual("DEVICE_OR_APK_CHANGED",results["cases"][-1]["reason"])
        self.assertEqual(expected[-1:],results["remaining"])
        checkpoint = json.loads((self.root/"fixture"/"checkpoint.json").read_text())
        self.assertEqual(results["cases"], checkpoint["cases"])
        self.assertEqual(results["remaining"], checkpoint["remaining"])
        with self.assertRaises(ValueError):
            run_fixture(device,manifest,self.source,self.root/"another",run)

    def test_resume_keeps_verified_cases_and_preserves_interrupted_log(self):
        expected = ["a.One#first", "a.Two#second", "a.Three#third"]
        candidate = dict(sourceSha=self.source, apkSha256=self.apk, testApkSha256="c"*64)
        directory = self.root/"resume"
        device = Mock(command=["adb", "shell"], device_tag="device")
        device.boot_epoch.return_value = "boot"
        device.apk_digest.side_effect = lambda package: "c"*64 if package.endswith(".test") else self.apk
        ran = []
        interrupted = True

        def run(cmd, stdout, **options):
            case = cmd[-2]
            ran.append(case)
            cls, method = case.split("#")
            if interrupted and method == "third":
                stdout.write(b"partial third test")
                raise KeyboardInterrupt()
            code = -3 if interrupted and method == "second" else 0
            stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                          f"INSTRUMENTATION_STATUS_CODE: {code}\nOK (1 test)\n").encode())
            return subprocess.CompletedProcess(cmd, 0)

        with patch("plan_a31_parity.a4_cases", return_value=expected):
            with self.assertRaises(KeyboardInterrupt):
                run_fixture(device, candidate, self.source, directory, run, a4=True, exclude_avc=True)
            checkpoint = json.loads((directory/"checkpoint.json").read_text())
            self.assertEqual(expected[1:], checkpoint["pending"])
            self.assertEqual(expected[2:], checkpoint["remaining"])
            # Confirm a checkpoint from before the resume feature can be resumed.
            for key in ("attempts", "expected", "pending"):
                checkpoint.pop(key)
            (directory/"checkpoint.json").write_text(json.dumps(checkpoint))
            interrupted = False
            result = run_fixture(device, candidate, self.source, directory, run, a4=True, exclude_avc=True, resume=True)

            self.assertEqual("OBSERVED", result["outcome"])
            self.assertEqual([], result["pending"])
            self.assertEqual("PENDING", result["physicalAcceptance"])
            self.assertEqual(expected+expected[1:], ran)
            self.assertEqual(["OBSERVED", "FAILED", "OBSERVED", "OBSERVED"],
                             [row["outcome"] for row in result["attempts"]])
            self.assertEqual("02-attempt-2.txt", result["cases"][1]["artifact"])
            self.assertEqual("03-attempt-2.txt", result["cases"][2]["artifact"])
            self.assertEqual(b"partial third test", (directory/"03.txt").read_bytes())

            device.boot_epoch.return_value = "new boot"
            with self.assertRaisesRegex(ValueError, "device or boot changed"):
                run_fixture(device, candidate, self.source, directory, run, a4=True, exclude_avc=True, resume=True)
            device.boot_epoch.return_value = "boot"
            (directory/"01.txt").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "log missing or changed"):
                run_fixture(device, candidate, self.source, directory, run, a4=True, exclude_avc=True, resume=True)
            self.assertEqual(expected+expected[1:], ran)

    def test_no_credit_for_phone_on_tv_or_for_last_failure(self):
        self.assertEqual(len(inventory()), len(set(inventory())))
        first = self.sample(0)
        report = self.check(first)
        self.assertIn("TCL_G09/single-8",report["remaining"])
        self.assertIn("FOLDABLE/fold-unfold",report["remaining"])
        self.assertNotIn(first["case"],report["remaining"])
        again = self.check(first,self.sample(1,"FAILED"))
        self.assertIn(first["case"],again["remaining"])
        self.assertEqual(["OBSERVED","FAILED"],again["history"][first["case"]])
        self.assertEqual("PENDING",again["physicalAcceptance"])

    def test_a4_installed_fixtures_select_named_local_gates_and_retain_skips(self):
        expected = a4_cases()
        runner = Path(__file__).with_name("run_rendernode_instrumentation.sh").read_text()
        block = runner.split('if [[ "$mode" == a4 ]]; then', 1)[1].split("  finish_gates", 1)[0]
        classes = {f"app.grandvisor.{name}" for name in re.findall(r"\b(\w+AndroidTest):\d+", block)}
        classes.update(re.findall(r"run_extra_integration_gate (app\.grandvisor\.[\w.]+)", block))
        self.assertEqual(classes, {case.split("#")[0] for case in expected})
        self.assertEqual(classes - A4_AVC_FIXTURES.keys(),
                         {case.split("#")[0] for case in a4_cases(exclude_avc=True)})
        skipped = "app.grandvisor.tiled.AvcTemporalDecoderAndroidTest#eightMixedCamerasChangeResolutionOnOneDecoder"
        self.assertIn(skipped, expected)
        device = Mock(command=["adb", "shell"], device_tag="device")
        device.boot_epoch.return_value = "boot"
        device.apk_digest.side_effect = lambda package: "c"*64 if package.endswith(".test") else self.apk
        candidate = dict(sourceSha=self.source, apkSha256=self.apk, testApkSha256="c"*64)
        commands = []

        def run(cmd, stdout, **options):
            case = cmd[-2]
            commands.append(case)
            cls, method = case.split("#")
            code = -3 if case == skipped else 0
            stdout.write((f"INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={method}\n"
                          f"INSTRUMENTATION_STATUS_CODE: {code}\nOK (1 test)\n").encode())
            return subprocess.CompletedProcess(cmd, 0)

        with patch("plan_a31_parity.cases", side_effect=AssertionError("unexpected legacy sweep")):
            result = run_fixture(device, candidate, self.source, self.root/"a4", run, a4=True)
        self.assertEqual(expected, commands)
        self.assertEqual("LOCAL_ANDROID_A4_FIXTURE_ONLY", result["scope"])
        self.assertEqual("INCOMPLETE", result["outcome"])
        self.assertEqual("PENDING", result["physicalAcceptance"])
        self.assertEqual("PENDING", result["providerAcceptance"])
        self.assertEqual("NONE", result["promotion"])
        self.assertEqual([(skipped, "MISSING_FAILED_OR_SKIPPED_CASE")],
                         [(r["case"], r["reason"]) for r in result["cases"] if r["outcome"] == "FAILED"])

        with patch("plan_a31_parity.cases", side_effect=AssertionError("unexpected legacy sweep")):
            active = run_fixture(device, candidate, self.source, self.root/"active", run, a4=True, exclude_avc=True)
        self.assertEqual("OBSERVED", active["outcome"])
        self.assertEqual(a4_cases(exclude_avc=True), [row["case"] for row in active["cases"]])
        self.assertEqual(sorted(A4_AVC_FIXTURES), active["heldFixtures"])
        self.assertEqual("PENDING", active["physicalAcceptance"])

    def test_a4_missing_gate_stops_before_device_access(self):
        device = Mock()
        candidate = dict(sourceSha=self.source, apkSha256=self.apk, testApkSha256="c"*64)
        original = Path.read_text
        with patch.object(Path, "read_text", lambda path: original(path).replace("@Test fun twoCameras()", "fun twoCameras()")):
            with self.assertRaisesRegex(ValueError, "Missing A4 gates.*twoCameras"):
                run_fixture(device, candidate, self.source, self.root/"missing", a4=True)
        device.apk_digest.assert_not_called()

    def test_held_avc_receipts_do_not_count_toward_active_physical_coverage(self):
        active = self.sample(0)
        active.update(bootEpochTag="boot", route="replay", replayId="session", protection="clear",
                      configurationSha256="c" * 64, testVersion="1", speed=1)
        held = dict(active, **self.sample(1))
        held["case"] = "S22_ULTRA/legacy-avc-2"
        result = review([active, held], self.root, self.source, self.apk, a4=True, exclude_avc=True)
        self.assertEqual({"OBSERVED": 1}, result["latest"])
        self.assertIn(held["case"], result["held"])
        self.assertEqual(["OBSERVED"], result["history"][held["case"]])
        self.assertNotIn(held["case"], result["remaining"])
        self.assertEqual("PENDING", result["physicalAcceptance"])

    def test_a4_receipts_cover_real_styles_and_reject_missing_identity(self):
        routes = inventory(a4=True)
        self.assertEqual(len(routes),len(set(routes)))
        self.assertTrue(set(inventory()).issubset(routes))
        self.assertIn("TABLET/theme-MERCURY-DARK", routes)
        self.assertIn("TCL_G09/dpad-panel-return", routes)
        self.assertIn("FOLDABLE/single-6", routes)
        self.assertNotIn("S22_ULTRA/theme-CRT-LIGHT", routes)
        item = self.sample(7)
        def audit(record):
            return review([record],self.root,self.source,self.apk,a4=True)
        with self.assertRaises(ValueError):
            audit(item)
        item.update(bootEpochTag="boot", route="clear", replayId="session", protection="CLEAR",
                    configurationSha256="a"*64, testVersion="v1", speed=1)
        result = audit(item)
        self.assertNotIn(item["case"],result["remaining"])
        self.assertEqual("PENDING",result["physicalAcceptance"])
        with self.assertRaises(ValueError):
            audit(dict(item,speed=True))

    def test_device_substitution_stale_duplicate_and_missing_artifacts(self):
        first, other = self.sample(0), self.sample(1)
        for record in (first,dict(other,case="TCL_G09/remote-focus"),dict(other,appSourceSha="e"*40),
                       dict(other,apkSha256="f"*64),dict(other,artifact="missing")):
            with self.assertRaises(ValueError):
                self.check(first,record)
