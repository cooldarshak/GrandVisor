package app.grandvisor

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

class LiveTimingNegotiationTest {
    private val request = Request.Builder().url("https://example.invalid/negotiate").build()

    @Test fun finiteNegotiationPolicyLeavesEstablishedWebSocketReadAndPingPolicyUnchanged() {
        val socket = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(15, TimeUnit.SECONDS).build()
        val negotiate = LiveTimingNegotiation.client(socket)
        assertEquals(0, socket.readTimeoutMillis)
        assertEquals(15_000, socket.pingIntervalMillis)
        assertEquals(15_000, negotiate.readTimeoutMillis)
        assertEquals(15_000, negotiate.connectTimeoutMillis)
        assertEquals(20_000, negotiate.callTimeoutMillis)
        assertSame(socket.connectionPool, negotiate.connectionPool)
    }

    @Test fun supersededCallCancelsEvenBeforeItsBlockedCallbackAndClosesLateResponse() = runBlocking {
        val call = FakeCall(request)
        var published = false
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            LiveTimingNegotiation.execute({ call }, request)
            published = true
        }
        owner.cancelAndJoin()
        assertTrue(call.isCanceled())
        val late = Body("""{"connectionToken":"test"}""", -1)
        call.respond(late)
        assertTrue(late.closed)
        assertFalse(published)
    }

    @Test fun decodedUnknownLengthOversizeIsRejectedAndResponseClosed() = runBlocking {
        val call = FakeCall(request)
        var failure: Throwable? = null
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            failure = runCatching { LiveTimingNegotiation.execute({ call }, request) }.exceptionOrNull()
        }
        val body = Body("x".repeat(128 * 1024 + 1), -1)
        call.respond(body)
        owner.join()
        assertTrue(body.closed)
        assertTrue(failure is IOException)
        assertTrue(failure?.message.orEmpty().contains("size limit"))
    }

    @Test fun validConnectionMetadataAndCookiesAreReturnedOnlyAfterCompleteBoundedRead() = runBlocking {
        val call = FakeCall(request)
        var result: Pair<String, String?>? = null
        val owner = launch(start = CoroutineStart.UNDISPATCHED) {
            result = LiveTimingNegotiation.execute({ call }, request)
        }
        val body = Body("""{"connectionToken":"test"}""", -1)
        call.respond(body, "session=a; Secure", "route=b; HttpOnly")
        owner.join()
        assertTrue(body.closed)
        assertEquals("test" to "session=a; route=b", result)
    }

    private class Body(text: String, private val declared: Long) : ResponseBody() {
        var closed = false
            private set
        private val delegate = object : ForwardingSource(Buffer().writeUtf8(text)) {
            override fun close() {
                closed = true
                super.close()
            }
        }.buffer()
        override fun contentType(): MediaType? = null
        override fun contentLength() = declared
        override fun source(): BufferedSource = delegate
    }

    private class FakeCall(private val original: Request) : Call {
        private var callback: Callback? = null
        private var cancelled = false
        override fun request() = original
        override fun execute(): Response = error("Negotiation must not execute a blocking call")
        override fun enqueue(responseCallback: Callback) { callback = responseCallback }
        override fun cancel() { cancelled = true }
        override fun isExecuted() = callback != null
        override fun isCanceled() = cancelled
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = FakeCall(original)
        fun respond(body: ResponseBody, vararg cookies: String) {
            val response = Response.Builder().request(original).code(200)
                .protocol(Protocol.HTTP_1_1).message("OK").body(body)
                .apply { cookies.forEach { addHeader("Set-Cookie", it) } }.build()
            requireNotNull(callback).onResponse(this, response)
        }
    }
}
