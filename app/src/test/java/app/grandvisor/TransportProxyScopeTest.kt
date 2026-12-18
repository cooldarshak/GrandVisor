package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TransportProxyScopeTest {
    @Test fun onlyObservedDirectOsProxyIsEligibleForMatchedCampaign() {
        val direct=TransportProxyScope(TransportProxyScope.Mode.DIRECT_OS,null)
        val unknown=TransportProxyScope.observe(null)
        val configured=TransportProxyScope(TransportProxyScope.Mode.CONFIGURED,"digest-one")
        assertTrue(direct.comparable)
        assertFalse(unknown.comparable)
        assertFalse(configured.comparable)
        assertNotEquals(configured,TransportProxyScope(TransportProxyScope.Mode.CONFIGURED,"digest-two"))
        assertNotEquals(direct.checkpointIdentity(),unknown.checkpointIdentity())
    }
}
