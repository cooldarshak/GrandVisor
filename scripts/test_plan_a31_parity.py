from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import subprocess
from plan_a31_parity import inventory, review, digest, run_fixture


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
        self.assertTrue((self.root/"fixture"/"checkpoint.json").is_file())
        with self.assertRaises(ValueError):
            run_fixture(device,manifest,self.source,self.root/"another",run)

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
