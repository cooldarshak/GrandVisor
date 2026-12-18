package app.grandvisor.cast

import app.grandvisor.tiled.HeapFragmentLease
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class BakedCastDiskStoreTest {
    @Test fun sharedExpiryDoesNotInvalidateAnAlreadyAdmittedReader() {
        val parent=Files.createTempDirectory("baked-expiry-lease").toFile()
        try {
            BakedCastDiskStore(parent).use { store ->
                HeapFragmentLease.take(byteArrayOf(1,2,3)).use { source ->
                    store.put(source).use { producer ->
                        producer.retain().use { reader ->
                            producer.expireAt(100)
                            assertTrue(reader.availableAt(99))
                            assertFalse(reader.availableAt(100))
                            val out=ByteArrayOutputStream()
                            reader.writeTo(out,1,2)
                            assertArrayEquals(byteArrayOf(2,3),out.toByteArray())
                        }
                    }
                }
            }
        } finally { parent.deleteRecursively() }
    }

    @Test fun quotaIncludesPinnedReadersAndTeardownDoesNotDeleteTheirMedia() {
        val parent = Files.createTempDirectory("baked-disk-lease-test").toFile()
        try {
            val store = BakedCastDiskStore(parent, maxBytes = 8, maxFiles = 1)
            HeapFragmentLease.take(ByteArray(8) { it.toByte() }).use { source ->
                val producer = store.put(source)
                val reader = producer.retain()
                producer.close()
                assertEquals(8L, store.bytesInUse())
                assertThrows(IllegalArgumentException::class.java) { store.put(source) }
                store.close()
                val out = ByteArrayOutputStream()
                reader.writeTo(out, 2, 4)
                assertArrayEquals(byteArrayOf(2,3,4,5), out.toByteArray())
                reader.close()
                reader.close()
                assertEquals(0L, store.bytesInUse())
                val root=parent.resolve(BakedCastDiskDirectory.ROOT)
                assertTrue(root.listFiles().orEmpty().none { it.name.startsWith("session-") })
            }
        } finally { parent.deleteRecursively() }
    }
}
