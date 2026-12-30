package app.grandvisor

import androidx.media3.datasource.HttpDataSource
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicLong

/** Correlate wrappers of the same failed read without retaining its request,
 * headers, exception message, authorization or any media bytes. */
internal object CameraFailureEvidence {
    private val next = AtomicLong()
    private val failures = java.util.WeakHashMap<Throwable,Long>()

    fun describe(failure: Throwable): String {
        val chain = generateSequence(failure) { it.cause }.take(12).toList()
        val root = chain.last()
        val id = synchronized(failures) { failures.getOrPut(root) { next.incrementAndGet() } }
        val status = chain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode ?: -1
        val bytes = chain.filterIsInstance<InterruptedIOException>().firstOrNull()?.bytesTransferred ?: -1
        val phase = when (chain.filterIsInstance<HttpDataSource.HttpDataSourceException>().firstOrNull()?.type) {
            HttpDataSource.HttpDataSourceException.TYPE_OPEN -> "OPEN"
            HttpDataSource.HttpDataSourceException.TYPE_READ -> "READ"
            HttpDataSource.HttpDataSourceException.TYPE_CLOSE -> "CLOSE"
            else -> "UNKNOWN"
        }
        return "failureId=$id phase=$phase http=$status interruptedBytes=$bytes cause=${root.javaClass.simpleName}"
    }
}
