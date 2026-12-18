package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test
import java.io.InputStream

class HeapFragmentStreamTest {
    @Test fun sameBackingSupportsScopedReadWithoutFullCopyAndRetiresLastOwner() {
        val bytes = ByteArray(1024) { (it % 251).toByte() }
        val owner = HeapFragmentLease.take(bytes)
        val reader = owner.retain()
        lateinit var escaped: InputStream
        try {
            reader.readStream { input ->
                escaped = input
                owner.close()
                assertEquals(0,input.read())
                val small = ByteArray(8)
                assertEquals(8,input.read(small,0,8))
                assertArrayEquals(byteArrayOf(1,2,3,4,5,6,7,8),small)
                assertEquals(1015,input.available())
                assertEquals(0,input.read(small,0,0))
                while (input.read(small,0,8) != -1) Unit
                assertEquals(-1,input.read())
                assertEquals(0,input.available())
            }
            assertThrows(IllegalStateException::class.java) { escaped.read() }
            assertTrue(bytes.any { it.toInt() != 0 })
        } finally { reader.close(); owner.close() }
        assertArrayEquals(ByteArray(1024),bytes)
    }
    @Test fun nativeInitializationBorrowUsesSameBackingAndPinsThroughPublisherRetirement() {
        val bytes = byteArrayOf(1, 2, 3)
        val publisher = HeapFragmentLease.take(bytes)
        val reader = publisher.retain()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                reader.withReadOnlyBytes { borrowed ->
                    assertSame(bytes, borrowed)
                    publisher.close()
                    assertArrayEquals(byteArrayOf(1, 2, 3), borrowed)
                    throw IllegalArgumentException("composition failed")
                }
            }
            assertArrayEquals(byteArrayOf(1, 2, 3), bytes)
        } finally { reader.close(); publisher.close() }
        assertArrayEquals(ByteArray(3), bytes)
        assertThrows(IllegalStateException::class.java) {
            reader.withReadOnlyBytes { it.size }
        }
    }

    @Test fun failedParserCannotLeaveAnAccessibleStream() {
        val owner = HeapFragmentLease.take(byteArrayOf(1,2,3))
        lateinit var escaped: InputStream
        owner.use {
            assertThrows(IllegalArgumentException::class.java) {
                owner.readStream { input -> escaped = input; throw IllegalArgumentException("invalid XML") }
            }
            assertThrows(IllegalStateException::class.java) { escaped.read() }
        }
    }
}
