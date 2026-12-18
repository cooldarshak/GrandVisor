package app.grandvisor

import java.io.FilterInputStream
import java.io.InputStream

/** Bound both encoded and decoded input before handing it to the layout parser. */
internal fun readLayoutBackup(input: InputStream, maxBytes: Int = 4_000_000,
                              maxChars: Int = 1_000_000, checkActive: () -> Unit = {}): String {
    require(maxBytes > 0 && maxChars > 0)
    val bounded = object : FilterInputStream(input) {
        private var count = 0
        override fun read(): Int {
            checkActive()
            val value = super.read()
            if (value >= 0) require(++count <= maxBytes) { "Layout backup is too large" }
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            checkActive()
            if (length == 0) return 0
            val read = super.read(buffer, offset, minOf(length, maxBytes - count + 1))
            if (read > 0) {
                count += read
                require(count <= maxBytes) { "Layout backup is too large" }
            }
            return read
        }
    }
    return bounded.reader(Charsets.UTF_8).use { reader ->
        val result = StringBuilder()
        val chars = CharArray(4096)
        while (true) {
            checkActive()
            val count = reader.read(chars)
            if (count < 0) break
            require(count < maxChars - result.length) { "Layout backup is too large" }
            result.append(chars, 0, count)
        }
        result.toString()
    }
}
