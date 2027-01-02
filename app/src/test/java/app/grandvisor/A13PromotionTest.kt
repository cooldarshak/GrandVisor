package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A13PromotionTest {
    @Test fun stalledEditorDoesNotExpireDemandAndRetriesAreBounded() {
        val queue = A13Promotion<Any>()
        val owner = Any()
        assertTrue(queue.due(owner, 20_000))
        queue.requested(owner, 20_000)
        assertTrue(queue.pending(owner))
        assertFalse(queue.due(owner, 22_999))
        assertTrue(queue.due(owner, 23_000))
        queue.requested(owner, 23_000)
        assertFalse(queue.due(owner, 31_999))
        assertTrue(queue.due(owner, 32_000))
        queue.requested(owner, 32_000)
        assertFalse(queue.due(owner, 99_999))
        assertTrue(queue.exhausted(owner))
        queue.forget(owner)
        assertFalse(queue.pending(owner))
    }

    @Test fun replacementWithEqualMetadataDoesNotInheritTheOldAttempt() {
        data class Feed(val label: String)
        val old = Feed("driver")
        val replacement = old.copy()
        val queue = A13Promotion<Feed>()
        queue.requested(old, 0)
        assertTrue(queue.due(replacement, 1))
        queue.retain(listOf(replacement))
        assertFalse(queue.pending(old))
        queue.requested(replacement, 2)
        queue.clear()
        assertFalse(queue.pending(replacement))
    }
}
