package app.grandvisor.scene

/** The black local sender may use a small aligned buffer. Visible video,
 * source atlas and Cast encoder resolution never use these dimensions. */
internal object LocalPreviewBufferPolicy {
    data class Size(val width: Int, val height: Int)
    fun size(width: Int, height: Int, producerOnly: Boolean): Size? =
        if (width <= 0 || height <= 0) null else if (producerOnly) Size(16, 16) else Size(width, height)
}

/** One output SurfaceTexture lifetime, GL-thread owned. A resize invalidates the
 * last request because TextureView can overwrite its default buffer size.
 * It does not prove that the previous small queue has actually retired.
 * Keep the restoration obligation until a visible-size request succeeds. */
internal class LocalPreviewBufferState {
    var requested: LocalPreviewBufferPolicy.Size? = null
        private set
    var accepted: LocalPreviewBufferPolicy.Size? = null
        private set
    private var attemptedProducerOnly: Boolean? = null
    private var mayBeReduced = false

    fun needsRequest(width: Int, height: Int, producerOnly: Boolean): Boolean {
        if (width <= 0 || height <= 0) return false
        return attemptedProducerOnly != producerOnly ||
            requested?.width != (if (producerOnly) 16 else width) ||
            requested?.height != (if (producerOnly) 16 else height)
    }

    fun applied(size: LocalPreviewBufferPolicy.Size, producerOnly: Boolean) {
        requested = size
        accepted = size
        attemptedProducerOnly = producerOnly
        mayBeReduced = producerOnly
    }

    /** A failed optional reduction is not accepted. It might have partially
     * changed the platform state, so visible restoration still must succeed.
     * Return true when the failure cannot safely be ignored. */
    fun failed(size: LocalPreviewBufferPolicy.Size, producerOnly: Boolean): Boolean {
        requested = size
        accepted = null
        attemptedProducerOnly = producerOnly
        if (producerOnly) mayBeReduced = true
        return !producerOnly && mayBeReduced
    }

    fun frameworkResized() {
        requested = null
        accepted = null
        attemptedProducerOnly = null
    }

    fun reset() {
        frameworkResized()
        mayBeReduced = false
    }
}
