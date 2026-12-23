package app.grandvisor.scene

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneVideoShaderStateTest {
    @Test fun sharedRecordingContextRebindsTheVideoProgramWithoutReuploadingItsUnchangedUniform() {
        val state = SceneVideoShaderState()
        val matrix = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        assertTrue(state.bindingRequired)
        state.markBound()
        assertFalse(state.bindingRequired)
        assertTrue(state.updateTransform(matrix))
        assertFalse(state.updateTransform(matrix.copyOf()))

        state.borrowedContext()
        assertTrue(state.bindingRequired)
        state.markBound()
        assertFalse(state.updateTransform(matrix))
        matrix[12] = 0.125f
        assertTrue(state.updateTransform(matrix))
        assertFalse(state.updateTransform(matrix))

        state.reset()
        assertTrue(state.bindingRequired)
        assertTrue(state.updateTransform(matrix))
    }
}
