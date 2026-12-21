"""Source contracts for the known Cast handoff and incomplete timing defects."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1] / "app/src/main/java/app/grandvisor"

class RecoveryWiringTest(unittest.TestCase):
    def source(self, name):
        return (ROOT / name).read_text(encoding="utf-8")

    def test_private_session_and_logical_dimensions(self):
        owner = self.source("cast/local/BakedCastPresentationOwner.kt")
        viewer = self.source("Viewer.kt")
        self.assertIn("BakedPresentationCanvas(app, output, logicalWidth, logicalHeight, session)", owner)
        self.assertIn("renderContent(output, logicalWidth, logicalHeight)", owner)
        self.assertIn("if (app.bakedCastSession !== session) return", viewer)
        self.assertIn("if (captureOverlay == null || bakedSession == null) return@LaunchedEffect", viewer)
        self.assertIn("view?.stopBakedCast(bakedSession)", viewer)
        self.assertIn("if (app.bakedCastSession !== bakedSession) return@LaunchedEffect", viewer)
        self.assertIn("!composedGlReady || !captureOverlay.hasRecordedFrame()", viewer)
        self.assertIn("val bakedSession = privateSession", viewer)
        self.assertIn("!session.acceptingCapture()", self.source("scene/SingleDecoderSceneView.kt"))
        self.assertIn("!session.acceptingCapture()", self.source("scene/BakedCastCaptureWorker.kt"))
        self.assertIn("main.postDelayed({ submitOverlay() }, 16L)", self.source("scene/BakedCastGpuCapture.kt"))

    def test_current_selection_and_receiver_before_load(self):
        app = self.source("AppState.kt")
        self.assertIn("check(tiles.map { it.id to it.feed.sourceStream.profileLabel } == selected &&", app)
        self.assertIn("check(localChosen == originalLocal", app)

    def test_baked_receiver_terminal_and_custom_ack(self):
        app = self.source("AppState.kt")
        self.assertIn("rendered && !baked.receiverRendering", app)
        self.assertIn("state == 0 && packetId == localLoadId && bakedCastSession?.receiverRendering == true", app)
        self.assertIn("duration > 0 && bakedCastSession == null", app)

    def test_map_index_checkpoint_precedes_tower_wait(self):
        timing = self.source("LiveTiming.kt")
        cache = self.source("ReplayCoreCache.kt")
        self.assertIn("replayCache?.readMap(nativeRequested())", timing)
        self.assertLess(timing.index("replayCache.writeMap(mapCore)"), timing.index("historyTask.await()"))
        self.assertIn("it.path == path && it.type == type", timing)
        self.assertIn("priorTower?.laps ?: laps", cache)
        self.assertIn("priorMap?.tracks ?: tracks", cache)

    def test_incomplete_archive_never_commits_core(self):
        timing = self.source("LiveTiming.kt")
        app = self.source("AppState.kt")
        gate = timing.split("val complete=withContext(Dispatchers.Main.immediate){positionsIndexed&&towerIndexed}", 1)[1]
        self.assertTrue(gate.lstrip().startswith("if (!complete) {"))
        self.assertIn("towerIndexed = history.laps.isNotEmpty() || primaryVerifiedEmpty", timing)
        report = timing.split("internal data class PositionParseReport(", 1)[1].split("\n    }", 1)[0]
        self.assertIn("val verifiedEmpty get() = tracks.isEmpty() && inputRecords > 0 && "
                      "decodedRecords == inputRecords && malformedRecords == 0", " ".join(report.split()))
        self.assertIn("positionsIndexed = cachedMap != null || built.isNotEmpty() || positionReport?.verifiedEmpty == true", timing)
        self.assertIn("core.tracks.isNotEmpty() && core.laps.isNotEmpty()", timing)
        incomplete = gate.split("\n            }", 1)[0]
        self.assertIn("if (!positionsIndexed) add(mapFailure ?: TimingArchiveTopic.POSITIONS.unindexed(", incomplete)
        self.assertIn("if (!towerIndexed) add(towerFailure ?: TimingArchiveTopic.TOWER.unindexed(", incomplete)
        self.assertTrue(incomplete.rstrip().endswith(
            "throw failures.firstOrNull { it is TimingArchiveFormatException } ?: failures.first()"))
        self.assertNotIn("ReplayCore(", incomplete)
        self.assertIn("ReplayCore(", gate.split("val loadJob =", 1)[0])
        self.assertIn("?.takeIf { it.tracks.isNotEmpty() && it.laps.isNotEmpty() }", timing)
        self.assertIn("followReplayTiming(owner, ref, token, attempt, replayPublication)", app)

if __name__ == "__main__":
    unittest.main()
