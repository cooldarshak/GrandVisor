package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AvcArchiveSamplesTest {
    @Test fun stagingCoversCompressedGroupAndWorstCasePacketHeaders() {
        for ((index, mib) in listOf(8, 8, 8, 10, 12, 14, 16).withIndex()) {
            val lanes = index + 2
            val overhead = 32 + lanes * (AvcCadence.MAX_GROUP * (32 + 64 * 4) + 2 * 4104)
            assertEquals(mib * 1024 * 1024 + overhead, AvcArchiveSamples.stagingBytes(lanes))
        }
        val limit = app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS
        for (count in 9..limit) {
            assertEquals(16 * 1024 * 1024, AvcArchiveSamples.inputBytes(count))
            assertEquals(16 * 1024 * 1024 + 32 + count * (AvcCadence.MAX_GROUP * (32 + 64 * 4) + 2 * 4104),
                AvcArchiveSamples.stagingBytes(count))
        }
        assertEquals(AvcArchiveSamples.STAGING_BYTES, AvcArchiveSamples.stagingBytes(limit))
        for (invalid in listOf(1, limit + 1, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { AvcArchiveSamples.stagingBytes(invalid) }
        }
    }
}
