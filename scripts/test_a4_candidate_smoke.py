import hashlib
import json
import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import call, patch
import xml.etree.ElementTree as ET

import a4_candidate_smoke as smoke


def button(tree, text, focused=False):
    node = ET.SubElement(tree, "node", package=smoke.PACKAGE, enabled="true", clickable="true",
                         focused=str(focused).lower(), bounds="[10,20][70,80]")
    ET.SubElement(node, "node", {"package": smoke.PACKAGE, "enabled": "true", "content-desc": text})
    return node


def screen(focus=None, expanded=False):
    tree = ET.Element("hierarchy")
    for label in ("Sign in", "Receive from phone"):
        button(tree, label, focus == label)
    if expanded:
        ET.SubElement(tree, "node", package=smoke.PACKAGE, enabled="true", password="true")
        button(tree, "Use token")
    else:
        button(tree, smoke.FORM_LINK, focus == smoke.FORM_LINK)
    return tree


class CandidateInput(unittest.TestCase):
    def test_installed_digest_uses_the_package_manager_path_and_never_retries_a_mismatch(self):
        path = "/data/app/~~abc==/app.grandvisor-x_Y9==/base.apk"
        receipt = "1" * 64
        failed = subprocess.CalledProcessError(1, "adb")
        with patch.object(smoke.time, "sleep"), patch.object(smoke, "adb", side_effect=[
                "package:" + path, failed, receipt + "  " + path]) as adb:
            self.assertEqual(receipt, smoke.installed_digest(None))
            self.assertEqual(adb.call_args_list[1:], [call("shell", "sha256sum", path, timeout=60)] * 2)
        with self.assertRaisesRegex(RuntimeError, "Installed APK mismatch"):
            smoke.check_install(dict(component=smoke.PACKAGE + "/.MainActivity", versionName="1.0.42",
                versionCode=100042, apk="grandvisor-tv-1.0.42.apk", installedSha256=receipt,
                expectedSha256="a"*64, downloadedSha256="a"*64))
        for response in ("bad", receipt + "  /data/app/other/base.apk", receipt + "  " + path + " extra"):
            with patch.object(smoke, "adb", side_effect=["package:" + path, response]) as adb:
                with self.assertRaisesRegex(RuntimeError, "Invalid installed APK"):
                    smoke.installed_digest(None)
                self.assertEqual(2, adb.call_count)

    def test_installed_digest_fallback_still_requires_a_complete_pull(self):
        path = "/data/app/app.grandvisor-demo/base.apk"
        def bridge(*args, timeout=20):
            if args[0] == "pull":
                Path(args[2]).write_bytes(b"candidate")
                if broken:
                    raise subprocess.CalledProcessError(1, "adb")
            elif args[1] == "pm":
                return "package:" + path
            else:
                raise subprocess.TimeoutExpired("adb", timeout)
        with patch.object(smoke, "adb", side_effect=bridge), patch.object(smoke.time, "sleep"):
            broken = False
            self.assertEqual(hashlib.sha256(b"candidate").hexdigest(), smoke.installed_digest(None))
            broken = True
            with self.assertRaises(subprocess.CalledProcessError):
                smoke.installed_digest(None)

    def test_only_unambiguous_enabled_app_action_is_eligible(self):
        tree = screen()
        target = smoke.action(tree, smoke.FORM_LINK)
        target.set("enabled", "false")
        self.assertIsNone(smoke.action(tree, smoke.FORM_LINK))
        target.set("enabled", "true")
        target.set("package", "another.app")
        self.assertIsNone(smoke.action(tree, smoke.FORM_LINK))
        target.set("package", smoke.PACKAGE)
        button(tree, smoke.FORM_LINK)
        self.assertIsNone(smoke.action(tree, smoke.FORM_LINK))

    def test_requires_replaced_link_and_password_and_action(self):
        tree = screen(expanded=True)
        self.assertTrue(smoke.form_visible(tree))
        tree.find("node[@password]").set("password", "false")
        self.assertFalse(smoke.form_visible(tree))
        tree = screen(expanded=True)
        button(tree, smoke.FORM_LINK)
        self.assertFalse(smoke.form_visible(tree))
        tree = screen(expanded=True)
        smoke.action(tree, "Use token").set("enabled", "false")
        self.assertFalse(smoke.form_visible(tree))

    def exercise(self, tv, screens, failure=None):
        report = dict(leanback=tv, pid=42)
        with patch.object(smoke, "hierarchy", side_effect=screens), patch.object(smoke.time, "sleep"), \
                patch.object(smoke, "check_activity") as activity, patch.object(smoke, "adb") as adb:
            if failure:
                with self.assertRaisesRegex(RuntimeError, failure):
                    smoke.open_form(report, "42")
            else:
                smoke.open_form(report, "42")
                smoke.check_input(report)
                self.assertGreaterEqual(activity.call_count, 2)
                activity.assert_called_with("42")
            return adb.call_args_list

    def test_launch_starts_the_resolved_profile_component_explicitly(self):
        for _, _, category in smoke.PROFILES.values():
            report = dict(component=smoke.PACKAGE + "/.MainActivity", category=category)
            with self.subTest(category=category), patch.object(smoke, "adb", side_effect=[
                    "Starting: localized launcher intent\n  Status: ok  \nComplete", "42"]) as adb:
                self.assertEqual("42", smoke.launch_activity(report))
                self.assertEqual([
                    call("shell", "am", "start", "-W", "-a", "android.intent.action.MAIN",
                         "-c", "android.intent.category." + category, "-n", report["component"], timeout=60),
                    call("shell", "pidof", smoke.PACKAGE),
                ], adb.call_args_list)
        with patch.object(smoke, "adb", return_value="Error: Activity not started") as adb:
            with self.assertRaisesRegex(RuntimeError, "Activity not started"):
                smoke.launch_activity(report)
            self.assertEqual(1, adb.call_count)

    def test_phone_taps_once_at_local_link_center(self):
        self.assertEqual(self.exercise(False, [ET.ParseError(), screen(), screen(expanded=True)]),
                         [call("shell", "input", "tap", "40", "50")])
        tree = screen()
        smoke.action(tree, smoke.FORM_LINK).set("bounds", "[0,0][0,0]")
        self.assertEqual(self.exercise(False, [tree], "Empty form link"), [])

    def test_tv_never_activates_neighbor_or_types_into_form(self):
        screens = [screen("Sign in"), screen("Receive from phone"), screen(smoke.FORM_LINK),
                   screen(expanded=True)]
        self.assertEqual(self.exercise(True, screens),
                         [call("shell", "input", "keyevent", "KEYCODE_DPAD_DOWN")] * 2
                         + [call("shell", "input", "keyevent", "KEYCODE_DPAD_CENTER")])

    def test_ambiguous_focus_stops_after_bounded_navigation(self):
        tree = screen("Sign in")
        smoke.action(tree, smoke.FORM_LINK).set("focused", "true")
        self.assertEqual(self.exercise(True, [tree] * (smoke.MAX_DOWN + 1), "did not focus"),
                         [call("shell", "input", "keyevent", "KEYCODE_DPAD_DOWN")] * smoke.MAX_DOWN)

    def test_restored_focus_requires_navigation_before_activation(self):
        screens = [screen(smoke.FORM_LINK), screen("Receive from phone"), screen(smoke.FORM_LINK),
                   screen(expanded=True)]
        self.assertEqual(self.exercise(True, screens),
                         [call("shell", "input", "keyevent", "KEYCODE_DPAD_" + key)
                          for key in ("UP", "DOWN", "CENTER")])

    def test_pair_requires_profile_specific_input_and_continuous_process(self):
        sha = "a" * 64
        base = dict(stage="complete", result="SIGNED_OUT_LAUNCH_OBSERVED", formObserved=True,
                    commit="abc", run="1", attempt="1", artifactId="2", api="31", pid=42, resumedPid=42,
                    versionName="1.0.1", versionCode=100001, apk="grandvisor-tv-1.0.1.apk",
                    component=smoke.PACKAGE + "/.MainActivity", expectedSha256=sha,
                    installedSha256=sha, downloadedSha256=sha)
        phone = dict(base, device="phone31", abi="x86_64", leanback=False, category="LAUNCHER",
                     inputMethod="TAP")
        tv = dict(base, device="tv31-lowram", abi="x86", leanback=True, category="LEANBACK_LAUNCHER",
                  inputMethod="DPAD_CENTER", downPresses=2, linkFocused=True)
        with tempfile.TemporaryDirectory() as folder:
            paths = [Path(folder) / name for name in ("phone.json", "tv.json")]

            def review(first, second):
                for path, row in zip(paths, (first, second)):
                    path.write_text(json.dumps(row))
                return smoke.review_pair(paths)

            self.assertEqual(review(phone, tv)["scope"], "SIGNED_OUT_EMULATOR_FORM_ONLY")
            third = Path(folder) / "standard.json"
            review(phone, dict(tv,memoryKiB=1_990_000))
            standard = dict(tv,device="tv31-standard",memoryKiB=3_000_000)
            third.write_text(json.dumps(standard))
            self.assertEqual(3,len(smoke.review_pair(paths,third)["devices"]))
            for field in (dict(memoryKiB=1_990_000),dict(commit="wrong"),dict(artifactId="wrong")):
                third.write_text(json.dumps(dict(standard,**field)))
                with self.assertRaises(RuntimeError):
                    smoke.review_pair(paths,third)
            for change in (dict(linkFocused=False), dict(inputMethod="TAP"), dict(downPresses=True),
                           dict(resumedPid=43), dict(formObserved=None), dict(downPresses=0),
                           dict(downPresses=smoke.MAX_DOWN + 1)):
                with self.subTest(change=change), self.assertRaises(RuntimeError):
                    review(phone, dict(tv, **change))
            with self.assertRaises(RuntimeError):
                review(dict(phone, inputMethod="DPAD_CENTER"), tv)
