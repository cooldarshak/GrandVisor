package app.grandvisor

import java.io.Reader

/** Bounded even for one huge line; use only on the diagnostics worker. */
internal fun readBoundedAnrTrace(reader: Reader, limit: Int = 24 * 1024): String {
    require(limit in 1..64 * 1024)
    val output = StringBuilder(minOf(limit, 4096))
    val buffer = CharArray(1024)
    while (output.length < limit) {
        val count = reader.read(buffer, 0, minOf(buffer.size, limit - output.length))
        if (count <= 0) break
        output.append(buffer, 0, count)
    }
    return output.toString()
}
