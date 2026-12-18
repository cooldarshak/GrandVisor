package app.grandvisor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class PickerReadCancellationTest {
    private val client=OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build()
    private fun call(port:Int=1) = client.newCall(Request.Builder().url("http://127.0.0.1:$port/fixture").build())
    private fun attach(call:Call, role:PlanVRequestRole=PlanVRequestRole.SPECULATIVE) =
        MediaRequestRole.withRole(role) { PickerReadCancellation.attach(call) }

    @Test fun cancelledMediaOpenClosesItsBodyOnEitherSideOfResponseDelivery() {
        for (cancelBeforeResponse in listOf(true, false)) {
            val fixture = DeferredResponse()
            if (cancelBeforeResponse) {
                fixture.call.cancel()
                fixture.call.endOpen()
                fixture.deliver()
                assertEquals(1, fixture.failures)
                assertNull(fixture.accepted)
            } else {
                fixture.deliver()
                fixture.call.cancel()
                fixture.call.endOpen()
                assertNotNull(fixture.accepted)
            }
            assertTrue(fixture.closed.get())
        }
    }

    @Test fun completedMediaOpenLeavesBodyOwnedByDataSource() {
        val fixture = DeferredResponse()
        fixture.deliver()
        fixture.call.endOpen()
        fixture.call.cancel()
        assertFalse(fixture.closed.get())
        checkNotNull(fixture.accepted).close()
        assertTrue(fixture.closed.get())
    }

    private class DeferredResponse {
        private val request = Request.Builder().url("https://fixture.test/replay").build()
        private var cancelled = false
        private lateinit var callback: Callback
        private val stub = object : Call by OkHttpClient().newCall(request) {
            override fun enqueue(responseCallback: Callback) { callback = responseCallback }
            override fun cancel() { cancelled = true }
            override fun isCanceled() = cancelled
        }
        val call = MediaResponseCall(stub)
        val closed = AtomicBoolean()
        var failures = 0
        var accepted: Response? = null

        init {
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { failures++ }
                override fun onResponse(call: Call, response: Response) { accepted = response }
            })
        }

        fun deliver() {
            val stream = object : ForwardingSource(Buffer().writeUtf8("response")) {
                override fun close() {
                    closed.set(true)
                    super.close()
                }
            }.buffer()
            val body = object : ResponseBody() {
                override fun contentLength() = 8L
                override fun contentType() = null
                override fun source() = stream
            }
            callback.onResponse(stub, Response.Builder().request(request).protocol(Protocol.HTTP_2)
                .code(200).message("OK").body(body).build())
        }
    }

    @Test fun completedAndUnrelatedRequestsAreNeverCancelled() = runBlocking {
        val completed=call()
        val outside=call()
        PickerReadCancellation.read { attach(completed) }
        attach(outside)
        assertFalse(completed.isCanceled())
        assertFalse(outside.isCanceled())
        assertFalse(PickerReadCancellation.cancelled())
    }

    @Test fun cancelledPickerWakesBlockedBodyAndLeavesMandatoryCallAlone() = runBlocking {
        ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use { server ->
            val release=CountDownLatch(1)
            val body=CountDownLatch(1)
            val classified=AtomicBoolean()
            val sender=thread(isDaemon=true) {
                try {
                    server.accept().use { peer ->
                        peer.soTimeout=4_000
                        val input=peer.getInputStream().bufferedReader()
                        while (!input.readLine().isNullOrEmpty()) Unit
                        val out=peer.getOutputStream()
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nx".toByteArray())
                        out.flush()
                        release.await(6,TimeUnit.SECONDS)
                    }
                } catch (_:IOException) { /* Test cleanup closed the listener. */ }
            }
            val speculative=call(server.localPort)
            val main=call()
            val job=launch(Dispatchers.IO) {
                PickerReadCancellation.read {
                    attach(main,PlanVRequestRole.MANDATORY)
                    attach(speculative).execute().use { response ->
                        val stream=checkNotNull(response.body).byteStream()
                        assertEquals('x'.code,stream.read())
                        body.countDown()
                        try { stream.read() } catch (_:IOException) {
                            classified.set(PickerReadCancellation.cancelled())
                        }
                    }
                }
            }
            try {
                assertTrue(body.await(4,TimeUnit.SECONDS))
                job.cancel()
                withTimeout(3_000L) { job.join() }
                assertTrue(speculative.isCanceled())
                assertTrue(classified.get())
                assertFalse(main.isCanceled())
            } finally {
                release.countDown()
                job.cancel()
                sender.join(1500)
            }
        }
    }

    @Test fun readerUnwindsBeforeCancellationWorkerAndStillRetiresTheCall() = runBlocking {
        val delayed=java.util.concurrent.LinkedBlockingQueue<Runnable>()
        val dispatcher=object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context:kotlin.coroutines.CoroutineContext,block:Runnable) {
                delayed.add(block)
            }
        }
        val entered=CountDownLatch(1)
        val stopped=CountDownLatch(1)
        val optional=call()
        val programme=call()
        val classified=AtomicBoolean()
        val job=launch(Dispatchers.IO) {
            PickerReadCancellation.read(dispatcher) {
                attach(optional)
                attach(programme,PlanVRequestRole.MANDATORY)
                entered.countDown()
                try {
                    CountDownLatch(1).await(5,TimeUnit.SECONDS)
                } catch (_:InterruptedException) {
                    classified.set(PickerReadCancellation.cancelled())
                } finally {
                    stopped.countDown()
                }
            }
        }
        try {
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            job.cancel()
            assertTrue(stopped.await(3,TimeUnit.SECONDS))
            withTimeout(3_000L) {
                while(!optional.isCanceled()) kotlinx.coroutines.delay(1)
            }
            assertTrue(classified.get())
            assertFalse(programme.isCanceled())
        } finally {
            job.cancel()
            checkNotNull(delayed.poll(3,TimeUnit.SECONDS)).run()
            withTimeout(3_000L) { job.join() }
        }
    }

    @Test fun cancellationBeforeNewCallRejectsLateOwner() = runBlocking {
        val started=CountDownLatch(1)
        val late=call()
        val job=launch(Dispatchers.IO) {
            PickerReadCancellation.read {
                started.countDown()
                val end=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
                while (!PickerReadCancellation.cancelled() && System.nanoTime()<end) {
                    java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
                    Thread.interrupted()
                }
                attach(late)
            }
        }
        assertTrue(started.await(3,TimeUnit.SECONDS))
        job.cancel()
        withTimeout(3_000L) { job.join() }
        assertTrue(late.isCanceled())
    }
}
