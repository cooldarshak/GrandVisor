package app.grandvisor.tiled

import app.grandvisor.DefaultNetworkEpoch
import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.PickerWarmSelectionPolicy

/** Transient continuation of one authorized live offer. The ordinary network
 * path remains authoritative when timing, request identity or freshness changes. */
internal interface RollingFeedPreparation : AutoCloseable {
    val window: PublishedMediaWindow
}

internal class RollingFeedAuthority(
    private val userAgent: String,
    private val ascendon: String,
    private val entitlement: String,
    private val customTransport: Any?,
    val network: () -> DefaultNetworkEpochReducer.Snapshot = DefaultNetworkEpoch::snapshot,
) {
    fun matches(other: RollingFeedAuthority): Boolean = userAgent == other.userAgent &&
        ascendon == other.ascendon && entitlement == other.entitlement && customTransport === other.customTransport

    override fun toString() = "RollingFeedAuthority"
}

internal class RollingFeedHandoff<T : Any>(
    request: F1DashFeedCapture.Feed,
    authority: RollingFeedAuthority,
    private val network: DefaultNetworkEpochReducer.Snapshot,
    startedMs: Long,
    responseExpiryMs: Long,
    val window: PublishedMediaWindow,
    prepared: T?,
) {
    private class Pending<T>(val request: F1DashFeedCapture.Feed, val authority: RollingFeedAuthority, val value: T)
    private var pending = prepared?.let {
        Pending(request.copy(alternativeManifestUrls = request.alternativeManifestUrls.toList()), authority, it)
    }
    private val expiresMs = minOf(responseExpiryMs, startedMs + PickerWarmSelectionPolicy.PICKER_BUDGET_MS)
    private val beginsMs = startedMs

    @Synchronized fun clear() { pending = null }

    /** Internal labels may be rebound to the successor graph's lane labels.
     * The authorized request and its quality selection must be identical. */
    @Synchronized fun take(
        feed: F1DashFeedCapture.Feed,
        owner: RollingFeedAuthority,
        currentNetwork: DefaultNetworkEpochReducer.Snapshot,
        nowMs: Long,
        positionUtcMs: Long? = null,
    ): T? {
        if (nowMs !in beginsMs until expiresMs || !network.known || network != currentNetwork) {
            pending = null
            return null
        }
        val prepared = pending ?: return null
        if (!prepared.authority.matches(owner) || feed.manifestUrl != prepared.request.manifestUrl ||
            feed.alternativeManifestUrls != prepared.request.alternativeManifestUrls ||
            feed.preferredHeight != prepared.request.preferredHeight ||
            positionUtcMs?.let { it !in window.firstMs until window.endMs } == true) return null
        pending = null
        return prepared.value
    }
}
