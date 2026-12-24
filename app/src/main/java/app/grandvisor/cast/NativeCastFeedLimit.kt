package app.grandvisor.cast

/** The wire limit bounds the relay offer. The receiver still has to qualify
 * the actual atlas against its hardware decoder and authorization. */
internal object NativeCastFeedLimit {
    const val LEGACY = 6
    const val CURRENT = 8
    fun reported(value: Int): Int = value.takeIf { it in LEGACY..CURRENT } ?: LEGACY
}
