package app.grandvisor.cast

/** A baked programme uses the HLS producer's clock. The standard Cast
 * receiver may report the zero point for its own live media timeline. */
internal fun bakedGoogleMediaPositionMs(producerEpochMs: Long, receiverEpochMs: Long, positionMs: Long,
                                        seekStartMs: Long, seekEndMs: Long): Long? {
    val supportedEpoch = 946684800000L..4102444800000L
    if (producerEpochMs !in supportedEpoch || receiverEpochMs !in supportedEpoch ||
        seekStartMs !in 0L until seekEndMs || seekEndMs > 604_800_000L || positionMs !in seekStartMs until seekEndMs) return null
    return (receiverEpochMs - producerEpochMs + positionMs).takeIf { it in 0L..604_800_000L }
}
