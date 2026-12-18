package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlayOfferEpochTest {
    @Test fun queuedAndLateOffersCannotReenterClearedSession() {
        val epoch = PlayOfferEpoch()
        val queued = epoch.ticket()
        val active = epoch.ticket()
        epoch.invalidate()
        val replacement = epoch.ticket()
        assertFalse(epoch.owns(queued))
        assertFalse(epoch.owns(active))
        assertTrue(epoch.owns(replacement))
    }

    @Test fun networkChangeDistinguishesKnownSupersessionFromUnknownStart() {
        val network = DefaultNetworkEpochReducer()
        val unknown = network.snapshot()
        val wifi = network.observed(1)
        assertFalse(PlayOfferEpoch.networkSuperseded(unknown, wifi))
        assertFalse(PlayOfferEpoch.networkSuperseded(wifi, network.observed(1)))
        val mobile = network.observed(2)
        assertTrue(PlayOfferEpoch.networkSuperseded(wifi, mobile))
        assertTrue(PlayOfferEpoch.networkSuperseded(mobile, network.unknown()))
        assertTrue(PlayOfferEpoch.networkSuperseded(wifi, network.observed(1)))
    }
}
