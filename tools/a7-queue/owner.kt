package app.grandvisor.tiled

// The isolated harness receives the real Rust proof via a file, never JNI.
object NativeHotPath { fun available() = false }
class HevcArchiveVodSession(val codedWidth: Int, val codedHeight: Int) {
    val frameRate = 50.0
    fun initialization(): ByteArray = error("No network in queue fixture")
}
class ArchiveFragmentLease : AutoCloseable {
    val size: Int get() = error("Archive input unavailable in the queue fixture")
    val storageIdentity: Any get() = error("No archive storage in the queue fixture")
    override fun close() = Unit
}
class ArchiveGop(val startUs: Long, val endUs: Long, val size: Int) {
    fun read(lease: ArchiveFragmentLease, dst: ByteArray, pos: Int, a: Int, b: Int): Unit =
        error("No network in queue fixture")
}
object HevcClearCmafGridComposer {
    fun extractParameterSets(init: ByteArray, width: Int): List<ByteArray> = error("Unused")
}
object ArchiveCameraChange {
    const val PINNED_IDR_LEAD_US = 225000L
    const val UNREAD_MARGIN_US = 60000L
    fun unread(cut: Long, read: Long) = read < 0 || cut - read > UNREAD_MARGIN_US
}
