package app.grandvisor.cast.local

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import app.grandvisor.DiagnosticLogs
import app.grandvisor.MediaMemoryAccounting
import app.grandvisor.tiled.CmafStreamingFraming
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** One exact clear relay response. The preflight and player share its
 * committed bytes. Media3 still owns extraction and decoder admission. */
@OptIn(UnstableApi::class)
internal class ReceiverProgressiveRead(
    val uri: Uri,
    private val factory: DataSource.Factory,
    private val byteLimit: Int,
    scope: CoroutineScope,
    private val loadId: String? = null,
) : AutoCloseable {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var buffer: ByteArray? = null
    private var available = 0
    private var finished = false
    private var closed = false
    private var failure: IOException? = null
    private var reportedEarly = false
    private var firstFramedMediaEnd: Int? = null
    private var earlyFramedBytes: Int? = null
    private val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
        var endError: IOException? = null
        var verifiedEnd = false
        try {
            runInterruptible { produce() }
            verifiedEnd = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            endError = error as? IOException ?: IOException("Relay video read failed", error)
        } finally {
            lock.withLock {
                failure = endError ?: if (verifiedEnd) null else IOException("Relay video read did not finish")
                finished = true
                if (closed) release()
                changed.signalAll()
            }
        }
    }

    suspend fun stage() {
        job.start()
        job.join()
    }

    suspend fun awaitRetirement() = job.join()

    fun readyBytes(): Int = lock.withLock { if (closed || failure != null) 0 else available }

    fun framedBytesBeforeTail(): Int? = lock.withLock { earlyFramedBytes }

    fun complete(): Boolean = lock.withLock { !closed && finished && failure == null && available > 0 }

    private fun produce() {
        val source = factory.createDataSource()
        try {
            val length = source.open(DataSpec.Builder().setUri(uri).build())
            if (source.uri != uri || length !in 1L..byteLimit.toLong())
                throw IOException("Relay video response does not match its prepared resource")
            val bytes = lock.withLock {
                if (closed) throw InterruptedIOException("Relay video read retired")
                ByteArray(length.toInt()).also {
                    buffer = it
                    MediaMemoryAccounting.process.record(it, MediaMemoryAccounting.Kind.RELAY_EXCLUSIVE, length)
                }
            }
            var written = 0
            // Evidence only. Media3 remains the sample and protection validator.
            var framing: CmafStreamingFraming? = CmafStreamingFraming(bytes.size)
            while (written < bytes.size) {
                if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Relay video read interrupted")
                val received = source.read(bytes, written, bytes.size - written)
                if (received <= 0) throw EOFException("Incomplete relay video response")
                if (received > bytes.size - written) throw IOException("Relay video exceeded its read window")
                val framedEnd = framing?.let { parser ->
                    try { parser.accept(bytes, written, received); parser.firstFramedMediaEnd }
                    catch (_: IllegalArgumentException) { framing = null; null }
                }
                if (framedEnd != null) framing = null
                written += received
                lock.withLock {
                    if (closed) throw InterruptedIOException("Relay video read retired")
                    available = written
                    if (framedEnd != null) firstFramedMediaEnd = framedEnd
                    changed.signalAll()
                }
            }
            if (source.read(ByteArray(1), 0, 1) != C.RESULT_END_OF_INPUT)
                throw IOException("Relay video exceeded its declared length")
        } finally {
            source.close()
        }
    }

    fun playerSource(): DataSource = object : BaseDataSource(false) {
        private var position = 0
        private var opened = false

        override fun open(dataSpec: DataSpec): Long {
            check(!opened && dataSpec.uri == this@ReceiverProgressiveRead.uri)
            transferInitializing(dataSpec)
            val size = lock.withLock {
                if (closed) throw IOException("Relay video read retired")
                failure?.let { throw it }
                checkNotNull(buffer).size.toLong()
            }
            opened = true
            transferStarted(dataSpec)
            return size
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            var early = false
            var framedBytes: Int? = null
            val count = lock.withLock {
                try {
                    while (!closed && !finished && position == available) changed.await()
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Relay video playback read interrupted").apply { initCause(error) }
                }
                if (closed) throw IOException("Relay video read retired")
                failure?.let { throw it }
                if (position == available) return C.RESULT_END_OF_INPUT
                val bytes = checkNotNull(buffer)
                val copied = minOf(length, available - position)
                bytes.copyInto(target, offset, position, position + copied)
                position += copied
                early = available < bytes.size && !reportedEarly
                if (early) reportedEarly = true
                if (available < bytes.size && earlyFramedBytes == null) {
                    framedBytes = firstFramedMediaEnd?.takeIf { position >= it }
                    earlyFramedBytes = framedBytes
                }
                copied
            }
            if (early && DiagnosticLogs.recording)
                android.util.Log.i("PitwallReceiver", "CAST_REPLAY_PROGRESSIVE_BYTES bytes=$count beforeRelayEof=true")
            if (DiagnosticLogs.recording) framedBytes?.let {
                android.util.Log.i("PitwallReceiver", "CAST_REPLAY_PROGRESSIVE_UNIT bytes=$it beforeRelayEof=true scope=FRAMING load=${loadId ?: "UNBOUND"}")
            }
            bytesTransferred(count)
            return count
        }

        override fun getUri(): Uri = this@ReceiverProgressiveRead.uri

        override fun close() {
            this@ReceiverProgressiveRead.close()
            if (opened) {
                opened = false
                transferEnded()
            }
        }
    }

    override fun close() {
        lock.withLock {
            closed = true
            if (finished) release()
            changed.signalAll()
        }
        job.cancel()
    }

    private fun release() {
        buffer?.let {
            it.fill(0)
            MediaMemoryAccounting.process.record(it, MediaMemoryAccounting.Kind.RELAY_EXCLUSIVE, 0)
        }
        buffer = null
    }
}
