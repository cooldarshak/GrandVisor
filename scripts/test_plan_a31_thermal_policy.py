"""Inventory direct Android readings and check the decision at each consumer."""
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app/src/main/java/app/grandvisor"


class TemperatureRoutes(unittest.TestCase):
    def test_new_direct_thermal_reads_require_review(self):
        reviewed = {
            "PlanVTransportComparison.kt": "if (app.settings.thermalPlaybackAdaptation)",
            "tiled/F1HlsFeedCapture.kt": "VideoThermalBudget.effectiveStatus(power?.currentThermalStatus",
            "tiled/ArchiveNetworkParallelism.kt": "VideoThermalBudget.archiveStatus(thermal),\n            (h.available-h.threshold)",
            "FeedPlayer.kt": "session.updateThermalStatus(VideoThermalBudget.archiveStatus(archivePower?.currentThermalStatus",
            "PlanJAutoBenchmark.kt": "app.settings.thermalPlaybackAdaptation && (power?.currentThermalStatus",
            "AppState.kt": "VideoThermalBudget.effectiveStatus(thermal, settings.thermalPlaybackAdaptation)",
            "PlanRProductionBenchmark.kt": "app.playbackThermalStatus",
            "PlanA23ReplayProbeActivity.java": "VideoThermalBudget.POLICY_CHANGED",
            "AdaptivePlaybackCadence.kt": "VideoThermalBudget.effectiveStatus(thermalStatus)",
            "scene/ProtectedDecoderSceneView.kt": "VideoThermalBudget.effectiveStatus(cachedThermal)",
            "scene/SingleDecoderSceneView.kt": "VideoThermalBudget.effectiveStatus(cachedThermal)",
        }
        diagnostics = {"PlanJBatteryCapture.kt","ProcessMemoryDiagnostic.kt","WindowFrameDiagnostics.kt"}
        found = set()
        for file in APP.rglob("*"):
            if file.suffix not in (".kt",".java"):
                continue
            source = file.read_text()
            if re.search(r"\b(?:getCurrentThermalStatus|currentThermalStatus)\b", source):
                found.add(file.relative_to(APP).as_posix())
        self.assertEqual(set(reviewed) | diagnostics,found)
        for path, token in reviewed.items():
            with self.subTest(path=path):
                self.assertIn(token,(APP/path).read_text())
