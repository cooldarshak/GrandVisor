package app.grandvisor

import java.io.File

/** Non-invasive inventory of the process's visible dma-buf fdinfo records.
 * Never open, import, duplicate or map a buffer. File descriptors can disappear
 * during enumeration and vendor kernels can omit metadata. This is a partial
 * exported SIZE inventory, never gralloc residency or total graphics PSS. */
internal object DmaBufFdInventory {
    private const val LIMIT = 512
    private const val DETAIL_LIMIT = 32
    private const val READ_LIMIT = 4096
    internal data class Buffer(val inode: Long, val bytes: Long, val exporter: String)
    internal data class Snapshot(val status: String, val scanned: Int, val unreadable: Int,
                                 val known: List<Buffer>) {
        fun fields(): String {
            val total = known.sumOf { it.bytes }
            val detail = known.take(DETAIL_LIMIT).joinToString(",") { "${it.inode}:${it.bytes}:${it.exporter}" }
            return "dmaBufFdScope=VISIBLE_EXPORTED_SIZE_NOT_RESIDENCY dmaBufFdStatus=$status " +
                "dmaBufFdScanned=$scanned dmaBufFdUnreadable=$unreadable dmaBufFdUnique=${known.size} " +
                "dmaBufFdKnownBytes=$total dmaBufFdDetailTruncated=${known.size>DETAIL_LIMIT} " +
                "dmaBufFdDetail=${detail.ifEmpty { "NONE" }}"
        }
    }

    internal fun parse(text: String): Buffer? {
        if (text.length > READ_LIMIT) return null
        var inode: Long? = null
        var size: Long? = null
        var exporter: String? = null
        for (line in text.lineSequence()) {
            val key = line.substringBefore(':')
            val value = line.substringAfter(':', "").trim()
            when (key) {
                "ino" -> {
                    if (inode != null) return null
                    inode = value.toLongOrNull()?.takeIf { it > 0L } ?: return null
                }
                "size" -> {
                    if (size != null) return null
                    // Prevent overflow even at the bounded inventory limit.
                    size = value.toLongOrNull()?.takeIf { it in 1L..(1L shl 40) } ?: return null
                }
                "exp_name" -> {
                    if (exporter != null) return null
                    exporter = value.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) } ?: return null
                }
            }
        }
        return Buffer(inode ?: return null,size ?: return null,exporter ?: return null)
    }

    internal fun collect(count: Int, read: (Int) -> String?): Snapshot {
        if (count <= 0) return Snapshot("UNAVAILABLE",0,0,emptyList())
        val entries = linkedMapOf<Long,Buffer>()
        val conflicts = hashSetOf<Long>()
        var unreadable = 0
        val scanned = minOf(count,LIMIT)
        for (index in 0 until scanned) {
            val raw = read(index)
            if (raw == null || raw.length > READ_LIMIT) { unreadable++; continue }
            val record = parse(raw)
            if (record == null) {
                if (raw.lineSequence().any { it.startsWith("exp_name:") }) unreadable++
                continue
            }
            if (record.inode in conflicts) continue
            val prior = entries[record.inode]
            if (prior == null) entries[record.inode] = record
            else if (prior != record) {
                // Reused inode/FD race or inconsistent exporter metadata.
                entries.remove(record.inode); conflicts.add(record.inode); unreadable++
            }
        }
        val status = when {
            // An incomplete scan with zero valid records is not evidence
            // that no exported buffers were visible to the full process.
            unreadable > 0 || count > LIMIT -> "PARTIAL"
            entries.isEmpty() -> "NO_VISIBLE_IDENTIFIED_BUFFERS"
            else -> "VISIBLE_FD_SNAPSHOT"
        }
        return Snapshot(status,scanned,unreadable,entries.values.sortedBy { it.inode })
    }

    fun sample(directory: File = File("/proc/self/fdinfo")): Snapshot = runCatching {
        val files = directory.listFiles() ?: return Snapshot("UNAVAILABLE",0,0,emptyList())
        // Reuse one scratch array, not 512 separate 4KiB arrays per sample.
        // Bound actual reads even if there are thousands of open descriptors.
        val data = ByteArray(READ_LIMIT+1)
        collect(files.size) { index ->
            val f = files[index]
            if (f.name.toIntOrNull() == null) null
            else runCatching {
                f.inputStream().use { stream ->
                    var n = 0
                    while (n < data.size) {
                        val read = stream.read(data,n,data.size-n)
                        if (read <= 0) break
                        n += read
                    }
                    if (n > READ_LIMIT) null else String(data,0,n,Charsets.US_ASCII)
                }
            }.getOrNull()
        }
    }.getOrDefault(Snapshot("UNAVAILABLE",0,0,emptyList()))
}
