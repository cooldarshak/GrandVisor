package app.grandvisor.scene

/** Render-looper state. A shared-context encoder can change the active program
 * while the video program's cached uniforms remain valid. */
internal class SceneVideoShaderState {
    var bindingRequired = true
        private set
    private var transformKnown = false
    private val lastTransform = FloatArray(16)

    fun markBound() { bindingRequired = false }

    fun borrowedContext() { bindingRequired = true }

    fun reset() {
        bindingRequired = true
        transformKnown = false
    }

    fun updateTransform(transform: FloatArray): Boolean {
        if (transformKnown && lastTransform.contentEquals(transform)) return false
        transform.copyInto(lastTransform)
        transformKnown = true
        return true
    }
}
