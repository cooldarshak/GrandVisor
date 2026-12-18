package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class NetworkBandwidthEvidenceTest {
    @Test fun rejectUnknownAndCrossNetworkTransferWindow() {
        val evidence = NetworkBandwidthEvidence<String>()
        evidence.sample("mobile", 10, 100_000, 10_000, 100)
        assertNull(evidence.current("mobile"))
        evidence.observe("mobile", 100)
        evidence.sample("mobile", 30, 100_000, 10_000, 150)
        assertEquals(NetworkBandwidthEvidence.Sample(10_000, 150), evidence.current("mobile"))
        evidence.observe("wifi", 160)
        evidence.lost("mobile", 165)
        evidence.sample("wifi", 100, 100_000, 20_000, 170)
        assertNull(evidence.current("wifi"))
        evidence.sample("wifi", 10, 100_000, 30_000, 180)
        assertEquals(NetworkBandwidthEvidence.Sample(30_000, 180), evidence.current("wifi"))
        assertNull(evidence.current("mobile"))
        evidence.lost("wifi", 190)
        assertNull(evidence.current("wifi"))
    }
}
