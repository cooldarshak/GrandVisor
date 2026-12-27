package app.grandvisor.scene

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneVideoShaderStateTest {
    @Test fun clientArraysAreRetainedOnlyForTheSameVideoBinding() {
        val state = SceneVideoShaderState()
        val positions = Any()
        val uv = Any()
        assertTrue(state.needsVertexBinding(positions, uv))
        assertFalse(state.needsVertexBinding(positions, uv))
        state.borrowedContext()
        assertTrue(state.needsVertexBinding(positions, uv))
        state.discardAttributes()
        assertTrue(state.needsVertexBinding(positions, uv))
        assertTrue(state.needsVertexBinding(positions, Any()))
        state.reset()
        assertTrue(state.needsVertexBinding(positions, uv))
    }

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
