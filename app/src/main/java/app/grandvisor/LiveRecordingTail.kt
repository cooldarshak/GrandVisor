package app.grandvisor

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/** The live recording is newline-delimited UTF-8. Called only by its ordered
 * writer while no output stream is open, before a new prefix is published.
 * Preserve all complete lines; repair only a bounded trailing partial record.
 * The 32MiB scan ceiling covers the bounded ingress frame's UTF-8 expansion.
 * Failure leaves the file unchanged rather than silently discarding history. */
internal fun repairLiveRecordingTail(file: File, maxScanBytes: Long = 32L * 1024 * 1024): Long {
    require(maxScanBytes > 0L)
    if (!file.exists()) return 0L
    RandomAccessFile(file, "rw").use { input ->
        val length = input.length()
        if (length == 0L) return 0L
        input.seek(length - 1L)
        if (input.read() == '\n'.code) return 0L
        val first = (length - maxScanBytes).coerceAtLeast(0L)
        val block = ByteArray(8 * 1024)
        var end = length
        while (end > first) {
            val start = maxOf(first, end - block.size)
            val count = (end - start).toInt()
            input.seek(start)
            input.readFully(block, 0, count)
            for (i in count - 1 downTo 0) {
                if (block[i] == '\n'.code.toByte()) {
                    val keep = start + i + 1L
                    input.setLength(keep)
                    return length - keep
                }
            }
            end = start
        }
        if (first != 0L) throw IOException("Live recording tail exceeds bounded repair scan")
        // No complete line (not even the header) was ever published.
        input.setLength(0L)
        return length
    }
}
