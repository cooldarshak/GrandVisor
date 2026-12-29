package app.grandvisor.tiled

import app.grandvisor.DefaultNetworkEpochReducer
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class RollingFeedPreparationTest {
    private val programme = F1DashFeedCapture.Feed("profile", "https://example.test/offer.mpd", 540,
        listOf("https://example.test/sibling.mpd"))
    private val network = DefaultNetworkEpochReducer.Snapshot(2, true, 11)
    private val transport = Any()
    private val authority = RollingFeedAuthority("ua", "account", "entitlement", transport)
    private val body = Any()
    private val window = PublishedMediaWindow(7_000, 10_000)

    private fun staged(responseExpiry: Long = 2_500, snapshot: DefaultNetworkEpochReducer.Snapshot = network) =
        RollingFeedHandoff(programme, authority, snapshot, 1_000, responseExpiry, window, body)

    @Test fun oneFreshMatchingSelectionCanCarryTheExactPublishedWindow() {
        val handoff = staged()
        assertNull(handoff.take(programme.copy(preferredHeight = 270), authority, network, 1_200))
        assertNull(handoff.take(programme.copy(manifestUrl = "https://example.test/other.mpd"), authority, network, 1_200))
        assertNull(handoff.take(programme.copy(alternativeManifestUrls = emptyList()), authority, network, 1_200))
        assertNull(handoff.take(programme, RollingFeedAuthority("ua", "other", "entitlement", transport), network, 1_200))
        assertNull(handoff.take(programme, RollingFeedAuthority("ua", "account", "entitlement", Any()), network, 1_200))
        assertNull(handoff.take(programme, authority, network, 1_200, 10_000))
        assertSame(body, handoff.take(programme.copy(label = "successor"), authority, network, 1_200, 7_000))
        assertNull(handoff.take(programme, authority, network, 1_200))
    }

    @Test fun expirationRevocationAndNetworkTransitionsRequireANewRead() {
        assertNull(staged(0).take(programme, authority, network, 1_200))
        assertNull(staged().take(programme, authority, network, 2_500))
        assertNull(staged(9_000).take(programme, authority, network, 3_500))
        assertNull(staged().apply { clear() }.take(programme, authority, network, 1_200))
        assertNull(staged(snapshot = network.copy(known = false)).take(programme, authority, network, 1_200))
        val changed = staged()
        assertNull(changed.take(programme, authority, network.copy(generation = 3), 1_200))
        assertNull(changed.take(programme, authority, network, 1_300))
    }
}
