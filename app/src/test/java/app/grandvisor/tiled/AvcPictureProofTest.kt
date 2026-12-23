package app.grandvisor.tiled

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AvcPictureProofTest {
    @Test fun blackOnboardWithAdvancingClockCannotPromoteAndEventuallyDeclines() {
        val health = AvcPictureHealth()
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 1, 0))
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 1, 400))
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 1, 800))
        assertEquals(AvcPictureHealth.Verdict.BLACK, health.observe(3, 1, 1_200))
        assertTrue(AvcOutputFailure.keepsSingleDecoder("BLACK_PICTURE"))
        assertFalse(AvcOutputFailure.keepsSingleDecoder("MPEG_TS_UNSUPPORTED"))
    }

    @Test fun darkSourceAndShortBlackFadeRecoverWithoutRejectingAHealthyPicture() {
        val health = AvcPictureHealth()
        assertEquals(AvcPictureHealth.Verdict.WAITING, health.observe(0, 0, 0))
        assertEquals(AvcPictureHealth.Verdict.READY, health.observe(1, 1, 400))
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(0, 0, 800))
        assertEquals(AvcPictureHealth.Verdict.READY, health.observe(3, 3, 1_200))
    }

    @Test fun staleOrUnrelatedSamplesCannotCombineToRejectTheInstalledPicture() {
        val health = AvcPictureHealth()
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 0, 0))
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 2, 400))
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 1, 800))
        assertEquals(AvcPictureHealth.Verdict.SUSPECT, health.observe(3, 1, 4_000))
        assertEquals(AvcPictureHealth.Verdict.READY, health.observe(3, 3, 4_400))
    }

    @Test fun usesActualTileOrderAndIgnoresTransparentOrCoveredContent() {
        val rear = VideoWindow(1, 0, 0f, 0f, 320f, 160f, 0f)
        val front = VideoWindow(2, 1, 0f, 0f, 320f, 160f, 1f)
        val scene = VideoScene(320f, 160f, 4, 2, 2, listOf(front, rear))
        val grid = AvcPictureGrid(scene)
        val clear = IntArray(AvcPictureGrid.WIDTH * AvcPictureGrid.HEIGHT) { 0x00fefefe }
        assertEquals(0, grid.outputSignal(clear))
        clear.fill(0xffbcbcbc.toInt())
        assertEquals(2, grid.outputSignal(clear))
        val split = AvcPictureGrid(scene.copy(windows = listOf(
            rear.copy(width = 160f), front.copy(x = 160f, width = 160f))))
        for (i in clear.indices) if (i % AvcPictureGrid.WIDTH >= AvcPictureGrid.WIDTH / 2)
            clear[i] = 0xff000000.toInt()
        assertEquals(1, split.outputSignal(clear))
    }
}
