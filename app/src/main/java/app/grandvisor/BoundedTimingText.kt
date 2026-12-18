package app.grandvisor

import java.io.IOException
import java.io.InterruptedIOException
import java.io.Reader

/** Generous, route-specific retention bounds; never truncate a timing record
 * and present it as a valid map or timing history. */
internal const val MAX_TIMING_METADATA_CHARS = 8 * 1024 * 1024
internal const val MAX_TIMING_STREAM_CHARS = 128 * 1024 * 1024
internal const val MAX_TIMING_RECORD_CHARS = 16 * 1024 * 1024
internal const val MAX_TIMING_RECORD_BYTES = 8 * 1024 * 1024

internal fun readTimingTextBounded(source: Reader, maxChars: Int,
                                   checkCancelled: () -> Unit = {
                                       if (Thread.currentThread().isInterrupted)
                                           throw InterruptedIOException("Timing metadata cancelled")
                                   }): String {
    require(maxChars >= 0)
    val result = StringBuilder(minOf(maxChars, 8192))
    val buffer = CharArray(8192)
    while (true) {
        checkCancelled()
        val count = source.read(buffer, 0, minOf(buffer.size.toLong(), maxChars.toLong() - result.length + 1L).toInt())
        if (count == -1) break
        if (count <= 0) throw IOException("Timing metadata made no progress")
        if (count > maxChars - result.length) throw IOException("Timing metadata exceeds its response bound")
        result.append(buffer, 0, count)
    }
    return result.toString()
}
