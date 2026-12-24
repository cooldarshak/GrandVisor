package app.grandvisor.cast.local

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReceiverRelayTimelineDataSourceTest {
    @Test fun anOpenManifestReadKeepsItsTransportAndTheNextReadUsesPlaybackTransport() {
        val factory = ReceiverRelayTimelineDataSource(DataSource.Factory { ByteArrayDataSource(byteArrayOf(1)) })
        val source = factory.createDataSource()
        val request = DataSpec(Uri.parse("https://example.test/manifest.mpd"))
        val started = mutableListOf<Int>()
        source.addTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) { started.add(started.size + 1) }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        })
        val bytes = ByteArray(1)
        assertEquals(1L, source.open(request))
        factory.transport = DataSource.Factory { ByteArrayDataSource(byteArrayOf(2)) }
        assertEquals(1, source.read(bytes, 0, bytes.size))
        assertEquals(1.toByte(), bytes.single())
        source.close()
        assertEquals(1L, source.open(request))
        assertEquals(1, source.read(bytes, 0, bytes.size))
        assertEquals(2.toByte(), bytes.single())
        source.close()
        assertEquals(listOf(1, 2), started)
    }
}
