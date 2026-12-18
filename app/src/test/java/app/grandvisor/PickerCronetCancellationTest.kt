package app.grandvisor

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cronet.CronetDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.chromium.net.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Real Media3 wait/close code and app coroutine ownership. Only the wire
 * callbacks are simulated. No assumption about negotiated QUIC support. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[34],manifest=Config.NONE,application=android.app.Application::class)
class PickerCronetCancellationTest {
    private val endpoint="https://media.example.invalid/replay"
    private inner class Reply:UrlResponseInfo() {
        override fun getUrl()=endpoint
        override fun getUrlChain()=listOf(endpoint)
        override fun getHttpStatusCode()=200
        override fun getHttpStatusText()="OK"
        override fun getAllHeaders()=mapOf("Content-Length" to listOf("2"))
        override fun getAllHeadersAsList()=listOf("Content-Length" to "2").toMap().entries.toList()
        override fun wasCached()=false
        override fun getNegotiatedProtocol()="h2"
        override fun getProxyServer()=""
        override fun getReceivedByteCount()=0L
    }

    private inner class Wire(val stallHeaders:Boolean):CronetEngine() {
        val blocked=CountDownLatch(1)
        val cancelled=AtomicBoolean()
        override fun newUrlRequestBuilder(target:String,cb:UrlRequest.Callback,executor:Executor):UrlRequest.Builder {
            val response=Reply()
            val request=object:UrlRequest(){
                override fun start() {
                    if (stallHeaders) blocked.countDown()
                    else executor.execute { cb.onResponseStarted(this,response) }
                }
                override fun read(buffer:ByteBuffer) { blocked.countDown() }
                override fun followRedirect()=error("no redirect")
                override fun cancel() { cancelled.set(true) }
                override fun isDone()=cancelled.get()
                override fun getStatus(listener:StatusListener) = Unit
            }
            return object:UrlRequest.Builder(){
                override fun setHttpMethod(method:String)=this
                override fun addHeader(key:String,value:String)=this
                override fun disableCache()=this
                override fun setPriority(priority:Int)=this
                override fun setUploadDataProvider(provider:UploadDataProvider,executor:Executor)=this
                override fun allowDirectExecutor()=this
                override fun build():UrlRequest=request
            }
        }
        override fun getVersionString()="test"
        override fun shutdown()=error("shared engine")
        override fun startNetLogToFile(fileName:String,logAll:Boolean)=error("no net log")
        override fun stopNetLog()=error("no net log")
        override fun getGlobalMetricsDeltas()=byteArrayOf()
        override fun openConnection(url:java.net.URL)=error("no network")
        override fun createURLStreamHandlerFactory()=error("no network")
    }

    @Test fun pendingHeadersCancelTheExactMedia3Request()=checkWait(true)
    @Test fun blockedBodyCancelsTheExactMedia3Request()=checkWait(false)

    private fun checkWait(headers:Boolean)=runBlocking {
        val wire=Wire(headers)
        val seen=AtomicBoolean()
        val source=CronetDataSource.Factory(PlanRCronetGuard(wire){seen.set(true)},Executor{it.run()})
            .setConnectionTimeoutMs(8000).setReadTimeoutMs(8000).createDataSource()
        val classified=AtomicBoolean()
        val reader=launch(Dispatchers.IO) {
            PickerReadCancellation.read {
                try {
                    source.open(DataSpec(android.net.Uri.parse(endpoint)))
                    source.read(ByteArray(2),0,2)
                } catch (_:IOException) {
                    classified.set(PickerReadCancellation.cancelled())
                } finally { source.close() }
            }
        }
        try {
            assertTrue(wire.blocked.await(4,TimeUnit.SECONDS))
            assertEquals(!headers,seen.get())
            reader.cancel()
            withTimeout(3000){reader.join()}
            assertTrue(classified.get())
            assertTrue(wire.cancelled.get())
        } finally { reader.cancel() }
    }
}
