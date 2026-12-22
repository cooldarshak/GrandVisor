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


def make_packages(root, machine=183, classes=lab.TESTS):
    media = root / "media"
    media.mkdir(exist_ok=True)
    os.environ["GRANDVISOR_HEVC_TILE_FIXTURE_DIR"] = str(media)
    with zipfile.ZipFile(lab.APP, "w") as apk:
        header = b"\x7fELF\x02\x01" + bytes(10) + b"\x03\x00" + machine.to_bytes(2, "little")
        apk.writestr("lib/arm64-v8a/libpitwall_g0.so", header.ljust(64, b"\0"))
    with zipfile.ZipFile(lab.TEST, "w") as apk:
        apk.writestr("classes2.dex", b"".join(f"Lapp/grandvisor/tiled/{cls};".encode() for cls in classes))
        names = ["hevc_tizen_cmaf_grid.mp4", "long-phase-0.m3u8", "long-phase-1.m3u8"]
        names.extend(f"long-phase-{group}-{camera}.ts" for group in range(2) for camera in range(2))
        names.extend(f"transport-{h}.{ext}" for h in (1080, 540) for ext in ("ts", "pts"))
        for name in names:
            (media / name).write_bytes(b"fixture")
            apk.writestr("assets/"+name, b"fixture")


class Farm(unittest.TestCase):
    def test_verify_requires_complete_arm64_packages_without_aws(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, clear=True), \
                patch.object(lab, "call") as aws, patch.object(lab, "upload") as upload, \
                patch.object(lab, "APP", Path(tmp)/"app.apk"), patch.object(lab, "TEST", Path(tmp)/"tests.apk"):
            root = Path(tmp)
            make_packages(root)
            lab.main("verify")
            (root / "media/long-phase-1-0.ts").write_bytes(b"changed")
            with self.assertRaisesRegex(lab.LabError, "asset"):
                lab.main("verify")
            make_packages(root, machine=62)
            with self.assertRaisesRegex(lab.LabError, "architecture"):
                lab.main("verify")
            make_packages(root, classes=list(lab.TESTS)[1:])
            with self.assertRaisesRegex(lab.LabError, "test classes"):
                lab.main("verify")
            aws.assert_not_called()
            upload.assert_not_called()

    def test_selected_android_test_counts(self):
        src = Path(__file__).resolve().parents[1] / "app/src/androidTest/java/app/grandvisor/tiled"
        for name, count in lab.TESTS.items():
            self.assertEqual(count, (src / (name + ".kt")).read_text().count("@Test"), name)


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
            make_packages(Path(tmp))
            balance = iter([100, 100, 0])
            with self.assertRaises(lab.LabError):
                lab.main("fixtures")
            self.assertNotIn("schedule-run",events)
            self.assertEqual(2, events.count("delete-upload"))
            balance = iter([100, 100, 100])
            lab.main("fixtures")
            self.assertEqual(1, events.count("schedule-run"))
            self.assertEqual(4, events.count("delete-upload"))
