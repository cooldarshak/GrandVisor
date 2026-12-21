package app.grandvisor

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class HudCombinedPanelTest {
    private val asset = OverlaySpriteAsset(4, 4, Density(1f), LayoutDirection.Ltr) {}

    @Test fun translatesOnceAndSharesOnlyMatchingPanelAndRowClips() {
        val panel = OverlaySpriteClip(10f, 20f, 100f, 80f)
        val row = OverlaySpriteClip(-1f, 3f, 50f, 100f)
        val outside = OverlaySpriteClip(90f, 0f, 100f, 10f)
        val marker = OverlaySpritePlacement(asset, 1.25f, 2.5f, 2f, 3f, 45f)
        val cell = marker.copy(x = 6f, clip = row)
        val hidden = marker.copy(clip = outside)
        val out = mutableListOf<OverlaySpritePlacement>()
        appendHudPanel(out, listOf(marker, cell, cell.copy(x = 8f), hidden, hidden, marker), panel)

        val moved = marker.copy(x = 11.25f, y = 22.5f, clip = panel)
        val firstCell = cell.copy(x = 16f, y = 22.5f, clip = OverlaySpriteClip(10f, 23f, 60f, 80f))
        assertEquals(listOf(moved, firstCell, firstCell.copy(x = 18f), moved), out)
        assertSame(panel, out.first().clip)
        assertSame(out[1].clip, out[2].clip)
        assertSame(panel, out.last().clip)
    }

    @Test fun sameViewportInNextPanelUsesItsOwnOriginAndKeepsPriorOutput() {
        val cell = OverlaySpritePlacement(asset, 1f, 2f, clip = OverlaySpriteClip(0f, 1f, 5f, 6f))
        val out = mutableListOf<OverlaySpritePlacement>()
        appendHudPanel(out, listOf(cell), OverlaySpriteClip(0f, 0f, 10f, 10f))
        appendHudPanel(out, listOf(cell), OverlaySpriteClip(10f, 0f, 20f, 10f))
        assertEquals(listOf(cell, cell.copy(x = 11f, clip = OverlaySpriteClip(10f, 1f, 15f, 6f))), out)
    }
}
