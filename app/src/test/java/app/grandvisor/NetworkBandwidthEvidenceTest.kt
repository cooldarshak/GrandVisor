package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class NetworkBandwidthEvidenceTest {
    @Test fun rejectUnknownAndCrossNetworkTransferWindow() {
        val evidence = NetworkBandwidthEvidence()
        val epochs = DefaultNetworkEpochReducer()
        val unknown = epochs.snapshot()
        evidence.sample(unknown, 10, 100_000, 10_000, 90)
        assertNull(evidence.current(unknown))
        val mobile = epochs.observed(1)
        evidence.sample(mobile, 10, 100_000, 10_000, 100)
        assertNull(evidence.current(mobile))
        evidence.sample(mobile, 30, 100_000, 10_000, 150)
        assertEquals(NetworkBandwidthEvidence.Sample(10_000, 150), evidence.current(mobile))
        val wifi = epochs.observed(2)
        assertNull(evidence.current(wifi))
        evidence.sample(wifi, 5, 100_000, 20_000, 160)
        evidence.sample(wifi, 100, 100_000, 20_000, 170)
        assertNull(evidence.current(wifi))
        evidence.sample(wifi, 10, 100_000, 30_000, 180)
        assertEquals(NetworkBandwidthEvidence.Sample(30_000, 180), evidence.current(wifi))
        assertNull(evidence.current(epochs.unknown()))
        val reappeared = epochs.observed(2)
        assertNull(evidence.current(reappeared))
        evidence.sample(reappeared, 5, 100_000, 20_000, 200)
        assertNull(evidence.current(reappeared))
    }
}
