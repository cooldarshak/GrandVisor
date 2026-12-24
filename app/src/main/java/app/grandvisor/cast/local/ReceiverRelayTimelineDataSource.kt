package app.grandvisor.cast.local

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/** A DASH source can retain its manifest DataSource across refreshes. Select
 * the scoped transport on open so adoption also applies to later refreshes. */
@OptIn(UnstableApi::class)
internal class ReceiverRelayTimelineDataSource(@Volatile var transport: DataSource.Factory) : DataSource.Factory {
    override fun createDataSource(): DataSource = object : DataSource {
        private val listeners = mutableListOf<TransferListener>()
        private var active: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            if (transferListener !in listeners) {
                listeners.add(transferListener)
                active?.addTransferListener(transferListener)
            }
        }

        override fun open(dataSpec: DataSpec): Long {
            check(active == null)
            val source = transport.createDataSource()
            active = source
            return try {
                listeners.forEach(source::addTransferListener)
                source.open(dataSpec)
            } catch (failure: Exception) {
                try { close() } catch (cleanup: Exception) { if (cleanup !== failure) failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = checkNotNull(active).read(buffer, offset, length)
        override fun getUri(): Uri? = active?.uri
        override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()
        override fun close() { active.also { active = null }?.close() }
    }
}
