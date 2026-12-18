package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test

class FeedSelectionBatchTest {
    @Test fun replacesAllAndAddsLeftovers() {
        val p=FeedSelectionBatch.plan(listOf(4,2),listOf("A","B","C"))
        assertEquals(listOf(4 to "A",2 to "B"),p.replacements)
        assertEquals(emptyList<Int>(),p.removals)
        assertEquals(listOf("C"),p.additions)
    }
    @Test fun replacesAllAndRemovesLeftovers() {
        val p=FeedSelectionBatch.plan(listOf(3,8,2),listOf("A"))
        assertEquals(listOf(3 to "A"),p.replacements)
        assertEquals(listOf(8,2),p.removals)
        assertEquals(emptyList<String>(),p.additions)
    }
    @Test fun removalOnlyRetainsOrder() {
        val p=FeedSelectionBatch.plan(listOf(3,2,1),emptyList<String>())
        assertEquals(emptyList<Pair<Int,String>>(),p.replacements)
        assertEquals(listOf(3,2,1),p.removals)
    }
    @Test(expected=IllegalArgumentException::class) fun rejectsDuplicateInputs() {
        FeedSelectionBatch.plan(listOf(1,1),listOf("A"))
    }
}
