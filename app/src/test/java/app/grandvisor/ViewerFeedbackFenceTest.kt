package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewerFeedbackFenceTest {
    private val owner = Any()

    @Test fun lateCommitIsValidOnceForTheAlreadyDrawnEditOnly() {
        val fence = ViewerFeedbackFence(owner)
        fence.observeDraw(10, owner, sameTrace = true, pickerClosed = true)
        assertTrue(fence.consume(35, owner, attached = true))
        assertFalse(fence.consume(36, owner, attached = true))
    }

    @Test fun laterDrawCannotReplaceAnUnobservedOrUnqualifiedFirstFrame() {
        for (fence in listOf(
            ViewerFeedbackFence(owner).apply { observeDraw(10, owner, false, true) },
            ViewerFeedbackFence(owner).apply { observeDraw(10, owner, true, false) },
            ViewerFeedbackFence(owner).apply { observeDraw(10, Any(), true, true) },
        )) {
            fence.observeDraw(20, owner, true, true)
            assertFalse(fence.consume(40, owner, true))
        }
        assertFalse(ViewerFeedbackFence(owner).consume(50, owner, true))
    }

    @Test fun staleOrReleasedOwnersAndCancelledOrDetachedWindowsCannotQualify() {
        fun drawn() = ViewerFeedbackFence(owner).apply { observeDraw(100, owner, true, true) }
        assertFalse(drawn().consume(120, Any(), true))
        assertFalse(drawn().consume(120, null, true))
        assertFalse(drawn().consume(120, owner, false))
        assertFalse(drawn().consume(90, owner, true))
        assertFalse(drawn().apply { cancel() }.consume(120, owner, true))
    }
}
