package app.grandvisor.tiled

/**
 * A live CBCS output window is expensive to duplicate and publish to DASH.
 * Network polling and an unchanged fragment are not new composed video.
 *
 * Only a successfully published output advances the version. Failures remain
 * retryable and a new session has an independent gate. No encrypted payload
 * or license data is retained here, only the output version and its validated clock interval.
 */
internal class RollingPublicationVersion {
    private var lastPublishedVersion: Long? = null

    private var installedTiming: CmafWindowTiming? = null

    // A newer network snapshot is not playable until the source accepted it.
    // Conversely an installed preflight window needs no second network poll.
    fun coversProgramme(positionMs: Long, durationMs: Long, leadUs: Long): Boolean {
        if (positionMs < 0 || leadUs <= 0 || positionMs > Long.MAX_VALUE / 1000L ||
            durationMs > Long.MAX_VALUE / 1000L) return false
        return ArchiveBufferPolicy.ready(installedTiming, positionMs * 1000L,
            durationMs.takeIf { it > 0 }?.times(1000L), leadUs)
    }

    fun shouldPublish(latestVersion: Long?): Boolean =
        latestVersion != null && latestVersion != lastPublishedVersion

    fun published(latestVersion: Long, timing: CmafWindowTiming? = null) {
        require(latestVersion > 0L)
        lastPublishedVersion = latestVersion
        installedTiming = timing
    }
}
