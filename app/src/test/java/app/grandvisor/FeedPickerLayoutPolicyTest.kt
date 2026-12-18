package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedPickerLayoutPolicyTest {
    @Test fun phoneAndTvFitTwoSmallEqualSizedCells() {
        for (width in listOf(160f, 216f, 360f, 1920f)) {
            val columns = FeedPickerLayoutPolicy.columns(width)
            val size = FeedPickerLayoutPolicy.cardSizeDp(width, 1f)
            assertEquals(2, columns)
            assertTrue(size in 48f..68f)
            assertTrue(columns * size + FeedPickerLayoutPolicy.GAP_DP +
                2 * FeedPickerLayoutPolicy.SIDE_PADDING_DP <= width)
        }
    }

    @Test fun narrowWindowsFallBackToOneColumnWithoutOverflow() {
        assertEquals(1, FeedPickerLayoutPolicy.columns(120f))
        assertEquals(68f, FeedPickerLayoutPolicy.cardSizeDp(120f, 1f))
        for (width in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f)) {
            assertEquals(1, FeedPickerLayoutPolicy.columns(width))
            assertEquals(0f, FeedPickerLayoutPolicy.cardSizeDp(width, 2f))
        }
    }

    @Test fun largeTextHasRoomAndKeepsBothFeedColumns() {
        val width = FeedPickerLayoutPolicy.panelWidthDp(2f)
        val columns = FeedPickerLayoutPolicy.columns(width)
        val size = FeedPickerLayoutPolicy.cardSizeDp(width, 2f)
        assertEquals(2, columns)
        assertTrue(size > FeedPickerLayoutPolicy.cardSizeDp(width, 1f))
        assertTrue(columns * size + FeedPickerLayoutPolicy.GAP_DP +
            2 * FeedPickerLayoutPolicy.SIDE_PADDING_DP <= width)
        val feeds = (1..25).toList()
        assertEquals(feeds, feeds.chunked(columns).flatten())
    }
}
