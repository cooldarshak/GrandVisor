package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AvcArchiveSamplesTest {
    @Test fun stagingCoversCompressedGroupAndWorstCasePacketHeaders() {
        for ((index, mib) in listOf(8, 8, 8, 10, 12, 14, 16).withIndex()) {
            val lanes = index + 2
            val overhead = 32 + lanes * (100 * (32 + 64 * 4) + 2 * 4104)
            assertEquals(mib * 1024 * 1024 + overhead, AvcArchiveSamples.stagingBytes(lanes))
        }
        assertEquals(AvcArchiveSamples.STAGING_BYTES, AvcArchiveSamples.stagingBytes(8))
        for (invalid in listOf(1, 9, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { AvcArchiveSamples.stagingBytes(invalid) }
        }
    }
}
