package app.grandvisor.scene

import org.junit.Test
import org.junit.Assert.*

class LocalPreviewBufferStateTest {
    @Test fun restoreAfterFrameworkResizeDoesNotForgetPreviousReduction() {
        val state = LocalPreviewBufferState()
        val small = LocalPreviewBufferPolicy.Size(16, 16)
        val full = LocalPreviewBufferPolicy.Size(1920, 1080)
        state.applied(small, true)
        state.frameworkResized()
        assertNull(state.accepted)
        assertTrue(state.needsRequest(1920, 1080, false))
        assertTrue(state.failed(full, false))
        state.reset()
        assertFalse(state.failed(full, false))
    }

    @Test fun failureIsNotAnAcceptedSizeAndDoesNotRepeatEveryFrame() {
        val state = LocalPreviewBufferState()
        val small = LocalPreviewBufferPolicy.Size(16, 16)
        assertFalse(state.failed(small, true))
        assertNull(state.accepted)
        assertEquals(small, state.requested)
        assertFalse(state.needsRequest(1920, 1080, true))
        assertTrue(state.needsRequest(16, 16, false))
        state.applied(small, false)
        assertFalse(state.needsRequest(16, 16, false))
        assertTrue(state.needsRequest(16, 16, true))
    }
}
