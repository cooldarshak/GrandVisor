package app.grandvisor.cast

/** Startup and receiver starvation may remove optional capture delay, but
 * never override producer pressure, the encoder cadence or queue limits. */
internal object BakedCaptureDemand {
    fun urgent(rendering: Boolean, buffering: Boolean, pressureHigh: Boolean): Boolean =
        !pressureHigh && (!rendering || buffering)
}
