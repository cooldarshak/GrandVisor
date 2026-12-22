import contextlib
import io
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

from scripts import a4_device_farm as lab

PROJECT = "arn:aws:devicefarm:us-west-2:123456789012:project:example"
PHONE = dict(name="Samsung Galaxy S22 Ultra", manufacturer="Samsung", os="13",
             platform="ANDROID", type="PHYSICAL", availability="HIGHLY_AVAILABLE",
             fleetType="PUBLIC", formFactor="PHONE", arn="arn:aws:devicefarm:us-west-2::device:example")
SUCCESS = dict(arn="run", status="COMPLETED", result="PASSED", totalJobs=1, completedJobs=1,
               counters=dict(passed=16, total=16))


class Farm(unittest.TestCase):
    def test_only_public_physical_phones_and_prefer_ultra(self):
        phones = [dict(PHONE, **c) for c in (dict(name="Samsung Galaxy S23"), dict(os="11"),
                  dict(fleetType="PRIVATE"), dict(type="VIRTUAL"), dict(availability="BUSY"),
                  dict(platform="IOS"), dict(formFactor="TABLET"), dict(arn="wrong"))]
        with patch.object(lab, "call", return_value=dict(devices=phones + [PHONE])):
            self.assertEqual([PHONE, phones[0]], lab.inventory())

    def test_refuses_unknown_exhausted_or_concurrent_runs(self):
        for value in [None, 29.99, True, float("nan"), "999"]:
            with patch.object(lab, "call", return_value=dict(accountSettings=dict(trialMinutes=dict(remaining=value)))):
                with self.assertRaises(lab.LabError):
                    lab.check_trial(PROJECT)
        with patch.object(lab, "remaining", return_value=100), patch.object(lab, "call", return_value=dict(runs=[dict(status="RUNNING")])):
            with self.assertRaises(lab.LabError):
                lab.check_trial(PROJECT)

    def test_missing_test_or_second_device_cannot_pass(self):
        with contextlib.redirect_stdout(io.StringIO()):
            lab.verify(SUCCESS)
        for update in [dict(totalJobs=2), dict(counters=dict(passed=15,total=16)), dict(result="FAILED")]:
            with self.assertRaises(lab.LabError):
                lab.verify(dict(SUCCESS, **update))

    def test_no_uploads_during_inspection_and_recheck_before_scheduling(self):
        events = []
        def stub(action, **params):
            events.append(action)
            if action == "get-project":
                return dict(project=dict(arn=PROJECT))
            if action == "list-devices":
                return dict(devices=[PHONE])
            if action == "list-runs":
                return dict(runs=[])
            if action == "get-account-settings":
                return dict(accountSettings=dict(trialMinutes=dict(remaining=next(balance))))
            if action == "schedule-run":
                self.assertEqual(1, params["deviceSelectionConfiguration"]["maxDevices"])
                self.assertFalse(params["executionConfiguration"]["videoCapture"])
                self.assertEqual(10, params["executionConfiguration"]["jobTimeoutMinutes"])
                self.assertEqual(3, len(params["test"]["parameters"]["filter"].split(",")))
                return dict(run=SUCCESS)
            if action == "delete-upload":
                return {}
            self.fail(action)

        def upload(project, apk, kind, uploads):
            events.append(kind)
            uploads.append(kind)
            return kind

        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, GV_FARM_PROJECT=PROJECT, GITHUB_RUN_ATTEMPT="1"), \
                patch.object(lab, "call", side_effect=stub), patch.object(lab, "upload", side_effect=upload), \
                patch.object(lab, "APP", Path(tmp)/"app.apk"), patch.object(lab, "TEST", Path(tmp)/"tests.apk"), \
                contextlib.redirect_stdout(io.StringIO()):
            balance = iter([100])
            lab.main("inventory")
            self.assertEqual(["get-project","get-account-settings","list-devices"], events)
            with zipfile.ZipFile(lab.APP, "w") as apk:
                apk.writestr("lib/arm64-v8a/libpitwall_g0.so", b"fixture")
            with zipfile.ZipFile(lab.TEST, "w") as apk:
                for name in ["hevc_tizen_cmaf_grid.mp4", "long-phase-0.m3u8", "long-phase-1.m3u8"]:
                    apk.writestr("assets/"+name, b"fixture")
            balance = iter([100, 100, 0])
            with self.assertRaises(lab.LabError):
                lab.main("fixtures")
            self.assertNotIn("schedule-run",events)
            self.assertEqual(2, events.count("delete-upload"))
            balance = iter([100, 100, 100])
            lab.main("fixtures")
            self.assertEqual(1, events.count("schedule-run"))
            self.assertEqual(4, events.count("delete-upload"))
