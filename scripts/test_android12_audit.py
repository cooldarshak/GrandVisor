import unittest
from pathlib import Path
from android12_audit import classify, scan_text, review_guards, REVIEWED_GUARDS, MAIN_PREFIX

class Android12AuditTest(unittest.TestCase):
    def test_hud_surface_hosts_use_public_api31_compatible_calls(self):
        root = Path(__file__).resolve().parents[1] / MAIN_PREFIX
        for name, layer in (("HudPanelSurface.kt", "child"), ("OverlayRawMarkerView.kt", "layer")):
            source = (root / name).read_text()
            root_view="touchRoot" if name=="HudPanelSurface.kt" else "view"
            self.assertIn(f"actual.setView({root_view},width,height)", source, name)
            self.assertNotRegex(source,r"actual\.setView\([^,]+,\s*params\)")
            self.assertNotIn("SurfaceControlViewHost.LayoutParams(", source, name)
            self.assertNotRegex(source, r"\bit\.(?:show|hide)\(")
            self.assertIn("it.setVisibility(" + layer + ",false).reparent(" + layer + ",null).apply()", source)
            self.assertIn("setChildSurfacePackage(pkg)", source)
            self.assertIn("it.setVisibility(" + layer + ",true).apply()", source)
        hwui=(root / "HudPanelSurface.kt").read_text()
        self.assertIn("addView(view,android.widget.FrameLayout.LayoutParams(-1,-1))",hwui)
        self.assertLess(hwui.index("val handled=super.dispatchTouchEvent(event)"),hwui.index("&&published)onInteractionFinished()"))
        self.assertIn("ACTION_UP||event.actionMasked==android.view.MotionEvent.ACTION_CANCEL",hwui)
        raw = (root / "OverlayRawMarkerView.kt").read_text()
        self.assertIn("isFocusableInTouchMode=false", raw)
        self.assertIn("isClickable=false", raw)
        self.assertIn("if(Build.VERSION.SDK_INT>=33)",raw)
        self.assertIn("setTouchableRegion(android.graphics.Region())",raw)
        self.assertIn("root.dispatchTouchEvent(event)",raw)
        self.assertIn("interactive->HudRawIneligibility.INTERACTIVE", (root / "HudPanelEligibility.kt").read_text())

    def test_reviewed_production_paths_have_no_obsolete_guards(self):
        root = Path(__file__).resolve().parents[1] / "app/src/main/java/app/grandvisor"
        for name in ("MainActivity.kt", "Reminders.kt", "scene/SingleDecoderSceneView.kt",
                     "scene/ProtectedDecoderSceneView.kt", "LiveRecorder.kt", "Viewer.kt", "ComposedCodecBufferFactory.kt"):
            source = (root / name).read_text()
            guards = [h for h in scan_text(name, source) if h["category"] == "api_guard"]
            self.assertTrue(all(h["classification"] == "supported-version-dependent" for h in guards), name)
        self.assertIn("alarms.canScheduleExactAlarms()", (root / "Reminders.kt").read_text())
        for name in ("scene/SingleDecoderSceneView.kt", "scene/ProtectedDecoderSceneView.kt"):
            self.assertIn("Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS", (root / name).read_text())

    def test_complete_reviewed_production_guard_inventory(self):
        root = Path(__file__).resolve().parents[1]
        records = []
        # Scan all production sources, not just known allowlisted files.
        # A new SDK check anywhere in the app must be explicitly reviewed.
        for path in sorted((root / MAIN_PREFIX).rglob("*")):
            if path.is_file() and path.suffix in {".kt", ".java", ".xml"}:
                records += scan_text(path.relative_to(root).as_posix(), path.read_text(encoding="utf-8"))
        result = review_guards(records)
        self.assertTrue(result["complete"], result)
        expected = sum(len(rules) for rules in REVIEWED_GUARDS.values())
        self.assertEqual(expected, result["reviewed"])
        self.assertEqual(expected, result["expected"])
        self.assertEqual(5, len(REVIEWED_GUARDS["Transcriber.kt"]))
        self.assertEqual(2, len(REVIEWED_GUARDS["HudPanelSurface.kt"]))
        self.assertEqual(3, len(REVIEWED_GUARDS["OverlayRawMarkerView.kt"]))
        catch_up = next(h for h in records if h["path"] == MAIN_PREFIX+"CatchUpCodecAdapter.kt"
                        and h["category"] == "api_guard")
        self.assertEqual((">=", 34), (catch_up["operator"], catch_up["api"]))
        wrong_api = dict(catch_up, source=catch_up["source"].replace(">=34", ">=33"), api=33)
        self.assertFalse(review_guards([wrong_api if h is catch_up else h for h in records])["complete"])
        guard = next(h for h in records if h["category"] == "api_guard")
        self.assertFalse(review_guards(records + [guard.copy()])["complete"])
        extra = scan_text(MAIN_PREFIX + "New.kt", "if (Build.VERSION.SDK_INT >= 35) newer()")
        self.assertFalse(review_guards(records + extra)["complete"])
        self.assertFalse(review_guards([h for h in records if h["path"]!=MAIN_PREFIX+"A3DeviceQualification.kt"])["complete"])

    def test_classifies_only_supported_sdk_domain(self):
        self.assertEqual("always-true-on-supported-os", classify(">=", 31))
        self.assertEqual("always-false-on-supported-os", classify("<", 31))
        self.assertEqual("always-true-on-supported-os", classify(">", 30))
        self.assertEqual("supported-version-dependent", classify(">", 31))
        self.assertEqual("supported-version-dependent", classify(">=", 36))
        self.assertEqual("manual-review", classify(">=", None))

    def test_inventory_retains_vendor_and_jni_candidates_without_deleting(self):
        source = '\n'.join([
            'if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {',
            'if (Build.VERSION.SDK_INT >= 36) {',
            '// if (Build.VERSION.SDK_INT < 31) comment only',
            'if (vendorSupportsSecureSurface) player.setVideoSurface(surface)',
            'System.loadLibrary("stitch")',
            'val session = PerformanceHintManager::class.java',
            'minSdk = 31',
        ])
        hits = scan_text("app/Example.kt", source)
        guards = [hit for hit in hits if hit["category"] == "api_guard"]
        self.assertEqual([1, 2], [hit["line"] for hit in guards])
        self.assertEqual("always-true-on-supported-os", guards[0]["classification"])
        self.assertEqual("supported-version-dependent", guards[1]["classification"])
        categories = {hit["category"] for hit in hits}
        self.assertTrue({"surface", "jni_reflection_r8", "performance", "dependency"} <= categories)

    def test_inventory_normalizes_sdk_guard_with_version_on_left(self):
        source = '\n'.join([
            'if (31 <= Build.VERSION.SDK_INT) {',
            'if (30 >= android.os.Build.VERSION.SDK_INT) {',
            'if (Build.VERSION_CODES.TIRAMISU <= Build.VERSION.SDK_INT) {',
            'if (Build.VERSION_CODES.FUTURE_RELEASE != Build.VERSION.SDK_INT) {',
        ])
        guards = [h for h in scan_text("app/Example.kt", source) if h["category"] == "api_guard"]
        self.assertEqual([1, 2, 3, 4], [h["line"] for h in guards])
        self.assertEqual([">=", "<=", ">=", "!="], [h["operator"] for h in guards])
        self.assertEqual(["always-true-on-supported-os", "always-false-on-supported-os",
                          "supported-version-dependent", "manual-review"],
                         [h["classification"] for h in guards])

if __name__ == "__main__":
    unittest.main()
