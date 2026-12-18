"""Regression checks for Build 997 Android lint/compatibility repairs."""
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "app/src/main/java/app/grandvisor"

class Build997LintContract(unittest.TestCase):
    def test_surface_package_guard_and_pending_ownership(self):
        for name, readiness in (("HudPanelSurface.kt", "committed"), ("OverlayRawMarkerView.kt", "swapped")):
            with self.subTest(name=name):
                source = (JAVA / name).read_text()
                self.assertIn("if(Build.VERSION.SDK_INT>=34)", source)
                self.assertIn("packageAttached=false", source)
                self.assertIn("!packageAttached||", source)
                self.assertNotIn("pendingPackage", source)
                self.assertIn("setChildSurfacePackage(pkg)", source)
                self.assertIn(readiness, source)
                self.assertNotIn('SuppressLint("NewApi")', source)

    def test_lint_opts_in_only_to_pinned_media3_marker(self):
        root = ET.parse(ROOT / "app/lint.xml").getroot()
        self.assertEqual(len(root), 1)
        self.assertEqual(root[0].attrib, {"id": "UnsafeOptInUsageError"})
        self.assertEqual(root[0][0].attrib, {"name": "opt-in", "value": "androidx.media3.common.util.UnstableApi"})

    def test_speech_uses_explicit_android13_guard(self):
        source = (JAVA / "Transcriber.kt").read_text()
        self.assertIn("Build.VERSION.SDK_INT < 33 || checkedOnDevice", source)
        self.assertIn('Build.VERSION.SDK_INT < 33) throw IOException', source)

    def test_instrumentation_uses_public_settings_mutator(self):
        source = (ROOT / "app/src/androidTest/java/app/grandvisor/scene/BakedCastCaptureAndroidTest.kt").read_text()
        self.assertIn("settings.updateShowStats(true)", source)
        self.assertNotIn("settings.showStats=true", source)

if __name__ == "__main__":
    unittest.main()
