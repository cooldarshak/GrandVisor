package app.grandvisor.scene

/** Render-looper state. A shared-context encoder can change the active program
 * while the video program's cached uniforms remain valid. */
internal class SceneVideoShaderState {
    var bindingRequired = true
        private set
    private var transformKnown = false
    private val lastTransform = FloatArray(16)

    fun markBound() { bindingRequired = false }

    private var positions: Any? = null
    private var coordinates: Any? = null

    // GL retains direct array addresses. A borrowed context, quad fallback,
    // EGL recreation or changed buffer must rebind both attributes.
    fun needsVertexBinding(p: Any, uv: Any): Boolean {
        if (positions === p && coordinates === uv) return false
        positions = p
        coordinates = uv
        return true
    }

    fun discardAttributes() {
        positions = null
        coordinates = null
    }

    fun borrowedContext() {
        bindingRequired = true
        discardAttributes()
    }

    fun reset() {
        borrowedContext()
        transformKnown = false
    }

    fun updateTransform(transform: FloatArray): Boolean {
        if (transformKnown && lastTransform.contentEquals(transform)) return false
        transform.copyInto(lastTransform)
        transformKnown = true
        return true
    }
}
