package app.grandvisor.scene

/** A default buffer-size request is not a new coded frame or driver pool.
 * The caller must reset accepted dimensions when the texture is replaced. */
internal object DecoderBufferSizePolicy {
    fun needsRequest(acceptedWidth: Int, acceptedHeight: Int, width: Int, height: Int): Boolean {
        require(width > 0 && height > 0)
        return width != acceptedWidth || height != acceptedHeight
    }
}
