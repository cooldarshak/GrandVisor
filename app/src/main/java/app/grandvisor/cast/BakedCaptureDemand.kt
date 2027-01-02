package app.grandvisor.cast

/** Startup and receiver starvation may remove optional capture delay, but
 * never override producer pressure, the encoder cadence or queue limits. */
internal object BakedCaptureDemand {
    // Stop speculative traffic if publication falls behind by a full low-water queue.
    fun canWarmReplay(buffering: Boolean, pressureLow: Boolean, publicationAgeNs: Long): Boolean =
        !buffering && pressureLow && publicationAgeNs in 0L..2_000_000_000L

    fun urgent(rendering: Boolean, buffering: Boolean, pressureHigh: Boolean): Boolean =
        !pressureHigh && (!rendering || buffering)
}
