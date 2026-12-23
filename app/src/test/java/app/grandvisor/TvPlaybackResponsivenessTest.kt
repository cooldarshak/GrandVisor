package app.grandvisor

import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.ExperimentalFoundationApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPlaybackResponsivenessTest {
    @Test fun remoteRepeatsExtendOneDeadlineAndPanelDismissalRestartsTheIdleWindow() {
        val idle = ChromeIdleDeadline()
        idle.onInput(50L)
        val visibleSince = 100L
        assertEquals(5_000L, idle.remainingMs(visibleSince, 5_000L, 100L))
        idle.onInput(4_900L)
        idle.onInput(5_050L)
        assertEquals(4_950L, idle.remainingMs(visibleSince, 5_000L, 5_100L))
        assertEquals(0L, idle.remainingMs(visibleSince, 5_000L, 10_050L))
        assertEquals(5_000L, idle.remainingMs(12_000L, 5_000L, 12_000L))
    }

    @Test fun tvReplaySharesTimingOnlyAcrossMultipleConsumers() {
        assertFalse(shouldShareTvReplayHudClock(false, true, false))
        assertFalse(shouldShareTvReplayHudClock(true, false, false))
        assertTrue(shouldShareTvReplayHudClock(true, true, false))
        assertTrue(shouldShareTvReplayHudClock(false, true, true))
        assertTrue(shouldShareTvReplayHudClock(true, false, true))
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Suppress("DEPRECATION")
    @Test fun tvFocusScrollSettlesSoonerWithoutChangingTheFocusDestination() {
        val television = TvFocusScrolling(reducedMotion = false)
        for (offset in listOf(-100f, 200f, 350f, 520f)) {
            assertEquals(PhoneScrolling.calculateScrollDistance(offset, 160f, 600f),
                television.calculateScrollDistance(offset, 160f, 600f), 0f)
        }
        val from = AnimationVector1D(150f)
        val to = AnimationVector1D(0f)
        val still = AnimationVector1D(0f)
        val phone = PhoneScrolling.scrollAnimationSpec.vectorize(Float.VectorConverter)
        val tv = television.scrollAnimationSpec.vectorize(Float.VectorConverter)
        val reduced = TvFocusScrolling(reducedMotion = true).scrollAnimationSpec.vectorize(Float.VectorConverter)
        assertTrue(tv.getDurationNanos(from, to, still) < phone.getDurationNanos(from, to, still))
        assertEquals(0L, reduced.getDurationNanos(from, to, still))
    }

    @Test fun tvArtworkRequestsUseViewportBucketsAndTheExistingSourceCeiling() {
        assertEquals(320, tvArtworkWidth(294, 640))
        assertEquals(tvArtworkWidth(294, 640), tvArtworkWidth(316, 640))
        assertEquals(640, tvArtworkWidth(900, 640))
        assertEquals(400, tvArtworkWidth(390, 400))
    }
}
