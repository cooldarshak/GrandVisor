package app.grandvisor.cast

import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class BakedCastDiskDirectoryTest {
    @Test fun crashOrphanScavengedButLockedSessionAndReaderPreserved() {
        val parent=Files.createTempDirectory("baked-directory-test").toFile()
        try {
            val first=BakedCastDiskDirectory.open(parent)
            try {
                val active=File.createTempFile("segment-", ".ts", first.directory).apply { writeBytes(byteArrayOf(1,2)) }
                val root=parent.resolve(BakedCastDiskDirectory.ROOT)
                // A process killed after creation or after writing loses its
                // file lock. Leave two realistic flat orphan inventories.
                val crashed=root.resolve("session-123").apply { mkdir() }
                crashed.resolve(".owner.lock").createNewFile()
                crashed.resolve("segment-123.ts").writeBytes(byteArrayOf(9))
                val interrupted=root.resolve("session-124").apply { mkdir() }
                BakedCastDiskDirectory.open(parent).use {
                    assertFalse(crashed.exists())
                    assertFalse(interrupted.exists())
                    assertArrayEquals(byteArrayOf(1,2),active.readBytes())
                    assertTrue(first.directory.exists())
                }
                assertArrayEquals(byteArrayOf(1,2),active.readBytes())
            } finally { first.close() }
        } finally { parent.deleteRecursively() }
    }

    @Test fun unexpectedOrphanEntriesFailClosedWithoutDeletingUnrelatedFiles() {
        val parent=Files.createTempDirectory("baked-directory-foreign").toFile()
        try {
            val root=parent.resolve(BakedCastDiskDirectory.ROOT).apply { mkdir() }
            val orphan=root.resolve("session-123").apply { mkdir() }
            val valid=orphan.resolve("segment-123.ts").apply { writeText("valid") }
            val unknown=orphan.resolve("not-owned.txt").apply { writeText("keep") }
            assertThrows(IOException::class.java) { BakedCastDiskDirectory.open(parent) }
            assertEquals("valid",valid.readText())
            assertEquals("keep",unknown.readText())
        } finally { parent.deleteRecursively() }
    }

    @Test fun noSymlinkTraversal() {
        val parent=Files.createTempDirectory("baked-directory-link").toFile()
        try {
            val outside=parent.resolve("unrelated").apply { mkdir() }
            val unrelated=outside.resolve("segment-123.ts").apply { writeText("keep") }
            val root=parent.resolve(BakedCastDiskDirectory.ROOT).apply { mkdir() }
            Files.createSymbolicLink(root.resolve("session-123").toPath(),outside.toPath())
            assertThrows(IOException::class.java) { BakedCastDiskDirectory.open(parent) }
            assertEquals("keep",unrelated.readText())
        } finally { parent.deleteRecursively() }
    }
}
