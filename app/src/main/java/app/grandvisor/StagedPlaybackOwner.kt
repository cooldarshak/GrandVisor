package app.grandvisor

/** Transfer temporary ownership before configuration can fail. The caller's
 * transaction finally block remains the sole retirement owner. */
internal fun <T> configureStagedPlaybackOwner(owner:T, register:(T)->Unit, configure:(T)->Unit):T {
    register(owner)
    configure(owner)
    return owner
}

/** A newly constructed owner has not reached its caller's temporary registry.
 * Retire it on configuration failure, retaining the original error. */
internal fun <T> configureNewPlaybackOwner(owner:T, retire:(T)->Unit, configure:(T)->Unit):T {
    try {
        configure(owner)
        return owner
    } catch (error:Exception) {
        try { retire(owner) }
        catch (releaseError:Exception) {
            if (error !== releaseError) error.addSuppressed(releaseError)
        }
        throw error
    }
}
