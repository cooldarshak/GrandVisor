package app.grandvisor.tiled

import app.grandvisor.DefaultNetworkEpochReducer
import org.junit.Assert.*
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

    @Test fun extendingASelectionPreservesOnlyExactUnclaimedInputs() {
        var epoch=network
        val owner=RollingFeedAuthority("ua","account","entitlement",transport) { epoch }
        val receipt=RollingFeedHandoff(programme,owner,network,1000,2200,window,body)
        val probe=object:RollingFeedPreparation {
            override val window=receipt.window
            override fun reusable(nowMs:Long)=receipt.reusable(nowMs)
            override fun close()=receipt.clear()
        }
        val previous=mutableMapOf<F1DashFeedCapture.Feed,RollingFeedPreparation>(programme to probe)
        val next=mutableMapOf<F1DashFeedCapture.Feed,RollingFeedPreparation>()
        fun move(feed:F1DashFeedCapture.Feed=programme, at:Long=1100, same:Boolean=true)=
            PublishedProbeReuse.move(previous,next,listOf(feed),at,same)
        assertEquals(0,move(same=false))
        assertEquals(0,move(programme.copy(preferredHeight=720)))
        assertEquals(0,move(programme.copy(manifestUrl="https://example.test/new.mpd")))
        assertEquals(0,move(at=999))
        epoch=network.copy(generation=9)
        assertEquals(0,move())
        epoch=network
        assertEquals(1,move())
        assertTrue(previous.isEmpty())
        assertSame(probe,next[programme])
        assertTrue(probe.reusable(2199))
        assertFalse(probe.reusable(2200))
        assertSame(body,receipt.take(programme,owner,network,2199))
        assertFalse(probe.reusable(2199))
    }

    @Test fun failedManifestIsRetriedWithoutRestartingActiveOrReadyWork() {
        assertTrue(PublishedProbeReuse.skipLookup(false,199,false))
        assertFalse(PublishedProbeReuse.skipLookup(false,200,false))
        assertTrue(PublishedProbeReuse.skipLookup(true,500,false))
        assertTrue(PublishedProbeReuse.skipLookup(false,500,true))
        assertFalse(PublishedProbeReuse.skipLookup(true,2500,true))
        assertFalse(PublishedProbeReuse.skipLookup(true,-1,true))
    }
}
