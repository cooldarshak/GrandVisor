package app.grandvisor.tiled

import app.grandvisor.DefaultNetworkEpoch
import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.PickerWarmSelectionPolicy

/** Transient continuation of one authorized live offer. The ordinary network
 * path remains authoritative when timing, request identity or freshness changes. */
internal interface RollingFeedPreparation : AutoCloseable {
    val window: PublishedMediaWindow
    fun reusable(nowMs:Long):Boolean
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

    // Checking eligibility does not consume the single-use offer or extend
    // its TTL. take() still checks the actual transport, offer and timeline.
    @Synchronized fun reusable(nowMs:Long):Boolean {
        val owned=pending ?: return false
        return nowMs in beginsMs until expiresMs && network.known && owned.authority.network()==network
    }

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

/** Main-thread ownership transfer between consecutive selections on the same
 * output. No new cache, media body, licence, subscriber or deadline. */
internal object PublishedProbeReuse {
    fun move(previous:MutableMap<F1DashFeedCapture.Feed,RollingFeedPreparation>,
             next:MutableMap<F1DashFeedCapture.Feed,RollingFeedPreparation>,
             requests:List<F1DashFeedCapture.Feed>,nowMs:Long,sameOwner:Boolean):Int {
        if (!sameOwner || previous===next) return 0
        var count=0
        for (feed in requests) {
            val probe=previous[feed] ?: continue
            if (feed in next || !probe.reusable(nowMs)) continue
            previous.remove(feed)
            next[feed]=probe
            count++
        }
        return count
    }

    fun skipLookup(active:Boolean,ageMs:Long,complete:Boolean):Boolean =
        ageMs in 0L until PickerWarmSelectionPolicy.PICKER_BUDGET_MS &&
            (active || complete || ageMs<200L)
}
