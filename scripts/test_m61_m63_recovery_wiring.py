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
        self.assertIn("val complete=withContext(Dispatchers.Main.immediate){positionsIndexed&&towerIndexed}", timing)
        self.assertIn("if (!complete)", timing)
        self.assertIn("towerIndexed = history.laps.isNotEmpty() || primaryVerifiedEmpty", timing)
        self.assertIn("it.decodedRecords==it.inputRecords&&it.malformedRecords==0", timing)
        self.assertIn("core.tracks.isNotEmpty() && core.laps.isNotEmpty()", timing)
        self.assertIn("throw IOException(\"Incomplete replay topics:", timing)
        self.assertIn("?.takeIf { it.tracks.isNotEmpty() && it.laps.isNotEmpty() }", timing)
        self.assertIn("followReplayTiming(owner, ref, token, attempt, replayPublication)", app)

if __name__ == "__main__":
    unittest.main()
