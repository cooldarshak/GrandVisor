package app.grandvisor.cast.local

import org.junit.Assert.*
import org.junit.Test

class ReceiverSharedGrantTest {
    @Test fun requestedChannelsMustAllBePresentUnderTheProgrammeLicence() {
        val licences = mapOf(12 to "licence-a", 13 to "licence-a", 14 to "licence-b", 15 to null)
        assertEquals(setOf(12, 13), ReceiverSharedGrant.channels(12, listOf(12), licences))
        assertEquals(setOf(12, 13), ReceiverSharedGrant.channels(12, listOf(12, 13), licences))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12, 14), licences))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12, 15), licences))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12, 16), licences))
    }

    @Test fun invalidOrClearOffersCannotEstablishProtectedCoverage() {
        assertNull(ReceiverSharedGrant.channels(12, listOf(12), mapOf(12 to null)))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12), mapOf(12 to " ")))
        assertNull(ReceiverSharedGrant.channels(12, listOf(13), mapOf(12 to "a", 13 to "a")))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12, 12), mapOf(12 to "a")))
        assertNull(ReceiverSharedGrant.channels(12, emptyList(), mapOf(12 to "a")))
        assertEquals(setOf(12), ReceiverSharedGrant.channels(12, listOf(12), mapOf(12 to "a")))
    }
}
