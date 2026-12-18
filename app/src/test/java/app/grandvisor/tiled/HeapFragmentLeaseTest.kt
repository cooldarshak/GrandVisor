package app.grandvisor.tiled
import org.junit.Assert.*
import org.junit.Test
class HeapFragmentLeaseTest {
    @Test fun retainedBackingSurvivesOwnerCloseAndZeroesOnlyAfterLastReader() {
        val bytes = byteArrayOf(1,2,3,4)
        val owner = HeapFragmentLease.take(bytes)
        val reader = owner.retain()
        assertSame(owner.storageIdentity,reader.storageIdentity)
        owner.close(); owner.close()
        val target = ByteArray(2)
        reader.readTo(target,0,1,2)
        assertArrayEquals(byteArrayOf(2,3),target)
        assertThrows(IllegalArgumentException::class.java) { reader.readTo(target,0,3,2) }
        reader.close(); reader.close()
        assertArrayEquals(ByteArray(4),bytes)
        assertThrows(IllegalStateException::class.java) { reader.retain() }
    }
    @Test fun exactLeaseComparisonDoesNotRetireEitherOwner() {
        val bytes=byteArrayOf(1,2,3)
        val other=byteArrayOf(1,2,3)
        val left=HeapFragmentLease.take(bytes)
        val right=HeapFragmentLease.take(other)
        assertTrue(left.matches(right))
        assertTrue(right.matches(left))
        HeapFragmentLease.take(byteArrayOf(1,2,4)).use { assertFalse(left.matches(it)) }
        assertArrayEquals(byteArrayOf(1,2,3),bytes)
        left.close()
        assertArrayEquals(ByteArray(3),bytes)
        assertArrayEquals(byteArrayOf(1,2,3),other)
        assertThrows(IllegalStateException::class.java){left.matches(right)}
        right.close()
        assertArrayEquals(ByteArray(3),other)
    }
}
