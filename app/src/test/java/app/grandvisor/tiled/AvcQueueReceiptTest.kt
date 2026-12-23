package app.grandvisor.tiled

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AvcQueueReceiptTest {
    // Construct independently of the native serializer. Decode order is 0,2,1
    // and the replay clock starts at 100 us, unrelated to token base 10.
    private fun wire(): ByteBuffer {
        val bytes = ByteBuffer.allocate(32 + 6 * 33)
        bytes.putInt(0x47565131).putLong(4608L).putInt(6)
            .putInt(20_000).putInt(3).putLong(60_100L)
        for ((lane, camera) in listOf(11, 22).withIndex()) {
            for (slot in listOf(0, 2, 1)) {
                bytes.putLong(10L + lane * 3 + slot).putLong(100L + slot * 20_000L)
                    .putInt(camera).putInt(32).putInt(16).putInt(1).put(1.toByte())
            }
        }
        bytes.flip()
        return bytes
    }

    private fun read(bytes: ByteBuffer) =
        AvcSequenceDecoder.unpack(bytes, 10L, 100L, 4608L, 32, 16)

    @Test fun acceptsReorderedPacketsWithExactNextStart() {
        val batch = read(wire())
        assertEquals(20_000L, batch.periodUs)
        assertEquals(3, batch.framesPerLane)
        assertEquals(60_100L, batch.nextRaceUs)
        assertEquals(listOf(10L, 12L, 11L, 13L, 15L, 14L), batch.packets.map { it.token })
    }

    @Test fun laterProbeRequiresTheExactTimingAndRequestedLaneOrder() {
        val batch = read(wire())
        fun matches(start: Long = 100L, end: Long = 60_100L, cadence: Long = 20_000L,
                    ids: List<Int> = listOf(11, 22)) =
            batch.matchesProbe(start, end, cadence, ids.size) { ids[it] }
        assertTrue(matches())
        assertFalse(matches(start = 101L))
        assertFalse(matches(end = 60_101L))
        assertFalse(matches(cadence = 40_000L))
        assertFalse(matches(ids = listOf(22, 11)))
        assertFalse(matches(ids = listOf(11, 22, 33)))
    }

    @Test fun rejectsInconsistentHeadersAndPacketOwners() {
        fun rejects(edit: ByteBuffer.() -> Unit) {
            assertThrows(IllegalArgumentException::class.java) { read(wire().apply(edit)) }
        }
        rejects { putInt(0, 0) }
        rejects { putLong(4, 4609L) }
        rejects { putInt(12, Int.MAX_VALUE) }
        rejects { putInt(16, 40_000) }
        rejects { putInt(20, 0) }
        rejects { putLong(24, 60_101L) }
        rejects { putLong(65, 10L) } // duplicate token
        rejects { putLong(65, 15L) } // other lane, same presentation slot
        rejects { putLong(65 + 8, 20_100L) }
        rejects { putInt(65 + 16, 22) }
        rejects { putInt(65 + 20, 16) }
        rejects { putInt(32 + 3 * 33 + 16, 11) }
        rejects { limit(limit() - 1) }
    }
}
