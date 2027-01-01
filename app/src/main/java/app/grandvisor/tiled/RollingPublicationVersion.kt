package app.grandvisor.tiled

/**
 * A live CBCS output window is expensive to duplicate and publish to DASH.
 * Network polling and an unchanged fragment are not new composed video.
 *
 * Only a successfully published output advances the version. Failures remain
 * retryable until a candidate crossed the install boundary and was rolled back.
 * A new session has an independent gate. No encrypted payload
 * or license data is retained here, only the output version and its validated clock interval.
 */
internal class RollingPublicationVersion {
    // Confined to this capture's update coroutine. A stale preparation
    // cannot be claimed again by a later refresh or extend its lifetime.
    private var firstLookup=true
    private var startupRetry=true
    fun claimFirstLookup():Boolean = firstLookup.also { firstLookup=false }

    // One bounded follow-up when a new aligned segment was consumed
    // without producing the first window. Keep the normal live cadence
    // for unchanged playlists, failures, low reserve and subsequent reads.
    fun nextRefreshMs(started:Boolean,failed:Boolean,captured:Int,lowReserve:Boolean):Long {
        if (started || lastPublishedVersion!=null || failed || captured<=0 || lowReserve || !startupRetry)
            return 1000L
        startupRetry=false
        return 150L
    }

    private var lastPublishedVersion: Long? = null
    private var rolledBackVersion: Long? = null

    internal var installedTiming: CmafWindowTiming? = null
        private set

    // A newer network snapshot is not playable until the source accepted it.
    // Conversely an installed preflight window needs no second network poll.
    fun coversProgramme(positionMs: Long, durationMs: Long, leadUs: Long): Boolean {
        if (positionMs < 0 || leadUs <= 0 || positionMs > Long.MAX_VALUE / 1000L ||
            durationMs > Long.MAX_VALUE / 1000L) return false
        return ArchiveBufferPolicy.ready(installedTiming, positionMs * 1000L,
            durationMs.takeIf { it > 0 }?.times(1000L), leadUs)
    }

    fun shouldPublish(latestVersion: Long?): Boolean =
        latestVersion != null && latestVersion != lastPublishedVersion && latestVersion != rolledBackVersion

    fun rolledBack(version: Long) {
        require(version > 0)
        rolledBackVersion = version
    }

    fun published(latestVersion: Long, timing: CmafWindowTiming? = null) {
        require(latestVersion > 0L)
        lastPublishedVersion = latestVersion
        installedTiming = timing
    }
}
