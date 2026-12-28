package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ChromeLayoutPolicyTest {
    @Test fun playbackCanvasHasNoTransformUntilVotingNeedsSpace() {
        val identity = androidx.compose.ui.Modifier
        assertSame(identity, voteSheetTransform(false, 0f, 0f))
        for (fixed in listOf(false, true)) {
            for (progress in listOf(0.25f, 0.5f, 1f)) {
                assertEquals(fixed, identity === voteSheetTransform(fixed, progress, 0f))
                assertEquals(fixed, identity === voteSheetTransform(fixed, 0f, 120f * progress))
            }
        }
    }

    @Test fun phoneUsesTwoRowsWhileTvPreservesWideTransport() {
        assertTrue(ChromeLayoutPolicy.compact(360f, 1f))
        assertTrue(ChromeLayoutPolicy.compact(800f, 2f))
        assertTrue(ChromeLayoutPolicy.compact(960f, 2f))
        assertTrue(ChromeLayoutPolicy.compact(1080f, 2f))
        assertFalse(ChromeLayoutPolicy.compact(1200f, 2f))
        assertFalse(ChromeLayoutPolicy.compact(1080f, 1f))
        assertFalse(ChromeLayoutPolicy.compact(1920f, 2f))
        assertTrue(ChromeLayoutPolicy.compact(Float.NaN, 1f))
    }

    @Test fun overlaysShrinkRealPlayerChromeWidthAtNormalAndLargeFonts() {
        assertFalse(ChromeLayoutPolicy.compactWithClearance(
            1080f, 1f, 0f, 0f, 2f))
        assertTrue(ChromeLayoutPolicy.compactWithClearance(
            1080f, 1f, 600f, 600f, 2f))
        assertTrue(ChromeLayoutPolicy.compactWithClearance(
            1200f, 2f, 1f, 0f, 1f))
        assertFalse(ChromeLayoutPolicy.compactWithClearance(
            1200f, 2f, 0f, 0f, 1f))
        assertTrue(ChromeLayoutPolicy.compactWithClearance(
            1080f, 1f, 0f, 0f, Float.NaN))
    }
}
