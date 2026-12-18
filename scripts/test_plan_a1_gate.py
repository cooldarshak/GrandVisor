import tempfile
import time
import unittest
from pathlib import Path
from unittest.mock import patch

from plan_a1_gate import (coding_inventory, gradle_report, host_report,
                          jvm_report, rust_report, read_fresh, fixture_inventory, android_native_report, focused_jvm_report)


def inventory():
    return [{"id": f"A1-{n:02d}", "coding": "CODED",
             "evidence": "source invariant exercised", "physical": "PENDING"}
            for n in range(1, 41)]


class PlanA1GateTest(unittest.TestCase):
    def test_exact_inventory_distinguishes_coding_and_device(self):
        rows = inventory()
        rows[12]["coding"] = "BLOCKED"
        self.assertEqual(coding_inventory(rows)["remaining"], ["A1-13"])
        rows[12]["coding"] = "NO_CHANGE_EVIDENCE"
        self.assertEqual(coding_inventory(rows)["coded"], 40)
        rows[39] = rows[0]
        with self.assertRaises(ValueError):
            coding_inventory(rows)

    def test_no_stale_report_or_skipped_test(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-example.xml"
            path.write_text('<testsuite name="Example" tests="1" failures="0" errors="0" skipped="0">'
                            '<testcase classname="Example" name="checked"/></testsuite>')
            with self.assertRaises(ValueError):
                read_fresh(path, time.time_ns()+1_000_000_000)
            with patch("plan_a1_gate.REQUIRED_JVM_CLASSES", {"Example"}), patch("plan_a1_gate.BASELINE", {"jvm": 1}):
                self.assertEqual(jvm_report(directory, 0)["passed"], 1)
                path.write_text(path.read_text().replace('skipped="0"', 'skipped="1"'))
                with self.assertRaises(ValueError):
                    jvm_report(directory, 0)

    def test_gradle_must_run_both_tasks_without_apk(self):
        good = "> Task :app:testDebugUnitTest\n> Task :app:compileDebugAndroidTestKotlin\nBUILD SUCCESSFUL in 1m"
        gradle_report(good)
        for changed in (good.replace("compileDebugAndroidTestKotlin", "compileDebugAndroidTestKotlin SKIPPED"),
                        good + "\n> Task :app:assembleDebug", good.replace("SUCCESSFUL", "FAILED")):
            with self.assertRaises(ValueError):
                gradle_report(changed)

    def test_fixture_bytes_are_bound(self):
        import hashlib
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            specs = []
            for label in ("hevc", "tiles", "baked-ts"):
                path = root / label
                path.mkdir()
                (path / "marker").write_bytes(label.encode())
                specs.append(f"{label}={path}")
            control = root / "control.apk"
            control.write_bytes(b"control")
            specs.append(f"control={control}")
            with patch("plan_a1_gate.CONTROL_APK_SHA256", hashlib.sha256(b"control").hexdigest()):
                before = fixture_inventory(specs)
                (root / "hevc" / "marker").write_bytes(b"changed")
                self.assertNotEqual(before, fixture_inventory(specs))
                control.write_bytes(b"wrong")
                with self.assertRaises(ValueError):
                    fixture_inventory(specs)

    def test_host_and_rust_fail_closed(self):
        self.assertEqual(host_report("Ran 580 tests in 1.1s\n\nOK\n"), 580)
        good = "test result: ok. 143 passed; 0 failed; 0 ignored; 0 measured; 0 filtered out;"
        self.assertEqual(rust_report(good), 143)
        for changed in (good.replace("0 ignored", "1 ignored"), good.replace("143 passed", "142 passed")):
            with self.assertRaises(ValueError):
                rust_report(changed)
        with self.assertRaises(ValueError):
            host_report("Ran 580 tests in 1.1s\n\nFAILED (failures=1)\n")

    def test_android_native_gate_requires_fresh_every_abi_and_jni_symbols(self):
        import struct
        from verify_minified_native_packaging import ABIS, MACHINES
        with tempfile.TemporaryDirectory() as directory, patch("plan_a1_gate.required_jni_symbols", return_value=set()):
            root = Path(directory)
            symbol = b"Java_app_grandvisor_tiled_NativeProgressiveDownload_deliveryUnitOwned\0"
            for abi in ABIS:
                path = root / abi / "libpitwall_g0.so"
                path.parent.mkdir()
                header = bytearray(64)
                header[:7] = b"\x7fELF" + bytes((2 if abi in ("arm64-v8a", "x86_64") else 1, 1, 1))
                struct.pack_into("<HH", header, 16, 3, MACHINES[abi])
                path.write_bytes(header + symbol)
            log = "    Finished `release` profile [optimized] target(s) in 1.00s\n"*4
            self.assertEqual(set(ABIS), set(android_native_report(root, log, 0)))
            with self.assertRaises(ValueError):
                android_native_report(root, log+"error[E0308]: mismatch", 0)
            with self.assertRaises(ValueError):
                android_native_report(root, log.splitlines()[0], 0)
            with self.assertRaises(ValueError):
                android_native_report(root, log, time.time_ns()+1_000_000_000)
            path.write_bytes(header)
            with self.assertRaises(ValueError):
                android_native_report(root, log, 0)
            path.unlink()
            with self.assertRaises(ValueError):
                android_native_report(root, log, 0)

    def test_focused_gate_rejects_sdk_filtered_classes(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "TEST-example.xml"
            path.write_text('<testsuite name="Example" tests="1" failures="0" errors="0" skipped="0">'
                            '<testcase classname="Example" name="checked"/></testsuite>')
            with patch("plan_a1_gate.FOCUSED_JVM_CLASSES", {"Example", "Filtered"}):
                with self.assertRaisesRegex(ValueError, "Filtered"):
                    focused_jvm_report(directory, 0)
