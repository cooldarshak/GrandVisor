package app.grandvisor.cast

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/**
 * Only the clear retired-media store uses this private namespace. A session
 * holds an OS lock until its final reader is gone. Process death releases the
 * lock, allowing a later producer to scavenge that orphan, not a live session.
 * No timestamps or PID reuse assumptions, no recursive/symlink traversal.
 */
internal class BakedCastDiskDirectory private constructor(
    private val root: Path, private val path: Path,
    private val channel: FileChannel, private val ownerLock: FileLock,
) : AutoCloseable {
    val directory: File get() = path.toFile()
    private var closed = false

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        // A failing cleanup must still release the OS lock so a later
        // producer can recover the remaining files.
        try {
            withInventory(root) {
                removeSegments(path)
                ownerLock.release()
                channel.close()
                Files.deleteIfExists(path.resolve(OWNER))
                Files.deleteIfExists(path)
            }
        } finally {
            synchronized(processInventory) {
                try { if (ownerLock.isValid) ownerLock.release() }
                finally {
                    try { channel.close() }
                    finally { processOwners.remove(path) }
                }
            }
        }
    }

    companion object {
        internal const val ROOT = "pitwall-baked-v2"
        private const val OWNER = ".owner.lock"
        private const val MAX_SESSIONS = 16
        private const val MAX_SEGMENTS = 128
        private val sessionName = Regex("session-[0-9]+")
        private val segmentName = Regex("segment-[0-9]+\\.ts")
        private val processInventory = Any()
        // POSIX record locks can be released by closing another descriptor
        // for the same inode in this process. Never open our own active
        // marker during scavenging, even to attempt an overlapping lock.
        private val processOwners = HashSet<Path>()

        private fun <T> withInventory(root: Path, action: () -> T): T =
            synchronized(processInventory) {
                FileChannel.open(root.resolve(".inventory.lock"), CREATE, WRITE, NOFOLLOW_LINKS).use { file ->
                    file.lock().use { action() }
                }
            }

        /** Check inventory before unlinking anything. Unexpected entries fail
         * closed; only our flat, bounded clear-media namespace is eligible. */
        private fun removeSegments(path: Path) {
            val segments = ArrayList<Path>()
            Files.newDirectoryStream(path).use { entries ->
                for (entry in entries) {
                    val name = entry.fileName.toString()
                    if (name == OWNER && Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue
                    if (segments.size >= MAX_SEGMENTS || !segmentName.matches(name) ||
                        !Files.isRegularFile(entry, NOFOLLOW_LINKS))
                        throw IOException("Unexpected baked Cast disk inventory")
                    segments.add(entry)
                }
            }
            segments.forEach { Files.deleteIfExists(it) }
        }

        private fun scavenge(path: Path): Boolean {
            if (path in processOwners) return false
            // The root inventory lock excludes directory creation/deletion
            // races, including a crash between mkdir and creating .owner.
            FileChannel.open(path.resolve(OWNER), CREATE, WRITE, NOFOLLOW_LINKS).use { file ->
                val lock = try { file.tryLock() }
                catch (_: OverlappingFileLockException) { return false }
                if (lock == null) return false
                lock.use { removeSegments(path) }
            }
            Files.deleteIfExists(path.resolve(OWNER))
            Files.deleteIfExists(path)
            return true
        }

        fun open(parent: File?): BakedCastDiskDirectory {
            val requestedRoot = (parent ?: File(System.getProperty("java.io.tmpdir"))).toPath().resolve(ROOT)
            Files.createDirectories(requestedRoot)
            check(Files.isDirectory(requestedRoot, NOFOLLOW_LINKS)) { "Invalid baked Cast storage root" }
            val root = requestedRoot.toRealPath()
            return withInventory(root) {
                val sessions = ArrayList<Path>()
                Files.newDirectoryStream(root).use { entries ->
                    for (entry in entries) {
                        if (entry.fileName.toString() == ".inventory.lock" &&
                            Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue
                        if (sessions.size >= MAX_SESSIONS || !sessionName.matches(entry.fileName.toString()) ||
                            !Files.isDirectory(entry, NOFOLLOW_LINKS))
                            throw IOException("Unexpected baked Cast session inventory")
                        sessions.add(entry)
                    }
                }
                var active = 0
                for (session in sessions) if (!scavenge(session)) active++
                if (active >= MAX_SESSIONS) throw BakedDiskQuotaException()
                val directory = Files.createTempDirectory(root, "session-")
                var file: FileChannel? = null
                try {
                    val opened = FileChannel.open(directory.resolve(OWNER), CREATE, WRITE, NOFOLLOW_LINKS)
                    file = opened
                    BakedCastDiskDirectory(root, directory, opened, opened.lock()).also {
                        check(processOwners.add(directory))
                    }
                } catch (failure: Throwable) {
                    try { file?.close() }
                    finally {
                        Files.deleteIfExists(directory.resolve(OWNER))
                        Files.deleteIfExists(directory)
                    }
                    throw failure
                }
            }
        }
    }
}
