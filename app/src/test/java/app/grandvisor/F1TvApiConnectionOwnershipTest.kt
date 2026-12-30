package app.grandvisor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class F1TvApiConnectionOwnershipTest {
    private class FakeConnection(
        url: URL,
        private val body: InputStream,
        private val declaredLength: Long = -1L,
        private val onDisconnect: () -> Unit = {},
    ) : HttpURLConnection(url) {
        val disconnected = CountDownLatch(1)
        val disconnectCount = AtomicInteger()
        override fun disconnect() { disconnectCount.incrementAndGet(); disconnected.countDown(); onDisconnect() }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = 200
        override fun getInputStream(): InputStream = body
        override fun getContentLengthLong() = declaredLength
    }

    @Test fun oneDepartingSubscriberLeavesExactAccountRequestForAnother() = runBlocking {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val api = F1TvApi("test", "0") { url ->
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            FakeConnection(url, """{"resultObj":{"containers":[{"metadata":{"title":"Race",
              "additionalStreams":[null,{"channelId":"bad"},{"channelId":"21","default":true}]}}]}}""".byteInputStream())
        }
        try {
            val first = async(start=CoroutineStart.UNDISPATCHED) { api.contentVideo(12L) }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val second = async(start=CoroutineStart.UNDISPATCHED) { api.contentVideo(12L) }
            first.cancelAndJoin()
            release.countDown()
            assertEquals(21,second.await().channels.single().channelId)
            assertEquals(1,calls.get())
            api.retireVideoRequests()
            assertTrue(runCatching { api.contentVideo(12L) }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
            assertEquals(1,calls.get())
        } finally { release.countDown() }
    }

    @Test fun cancellingOwningCoroutineDisconnectsTheBlockingRequest() = runBlocking {
        val enteredRead = CountDownLatch(1)
        val released = CountDownLatch(1)
        val connection = AtomicReference<FakeConnection>()
        val blockedBody = object : InputStream() {
            override fun read(): Int {
                enteredRead.countDown()
                released.await()
                return -1
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                enteredRead.countDown()
                released.await()
                return -1
            }
        }
        val api = F1TvApi("test-agent", "0", { url ->
            FakeConnection(url, blockedBody, onDisconnect = { released.countDown() }).also { connection.set(it) }
        })
        val request = async(Dispatchers.IO) { api.prepare() }
        try {
            assertTrue(enteredRead.await(2, TimeUnit.SECONDS))
            withTimeout(2_000) { request.cancelAndJoin() }
            assertEquals(0L, released.count)
            assertEquals(1, connection.get()!!.disconnectCount.get())
        } finally {
            // Let runBlocking drain its child even if cancellation failed to disconnect.
            released.countDown()
        }
    }

    @Test fun declaredOversizeBodyIsRejectedBeforeReadingAndConnectionCloses() = runBlocking {
        val reads = AtomicInteger()
        val connection = AtomicReference<FakeConnection>()
        val body = object : InputStream() {
            override fun read(): Int { reads.incrementAndGet(); return 0 }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reads.incrementAndGet()
                return length
            }
        }
        val api = F1TvApi("test-agent", "0", { url ->
            FakeConnection(url, body, F1TvApi.MAX_RESPONSE_BYTES.toLong() + 1L).also { connection.set(it) }
        })
        val failure = runCatching { api.prepare() }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertEquals(0, reads.get())
        assertTrue(connection.get()!!.disconnected.await(1, TimeUnit.SECONDS))
        assertEquals(1, connection.get()!!.disconnectCount.get())
    }

    @Test fun unknownLengthBodyStillStopsAtExactResponseCap() = runBlocking {
        val reads = AtomicInteger()
        val connection = AtomicReference<FakeConnection>()
        val body = object : InputStream() {
            private var remaining = F1TvApi.MAX_RESPONSE_BYTES + 1
            override fun read(): Int {
                reads.incrementAndGet()
                if (remaining-- <= 0) return -1
                return 0
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                reads.incrementAndGet()
                if (remaining <= 0) return -1
                val count = minOf(length, remaining)
                buffer.fill(0, offset, offset + count)
                remaining -= count
                return count
            }
        }
        val api = F1TvApi("test-agent", "0", { url ->
            FakeConnection(url, body).also { connection.set(it) }
        })
        val failure = runCatching { api.prepare() }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertTrue(reads.get() > 0)
        assertTrue(connection.get()!!.disconnected.await(1, TimeUnit.SECONDS))
        assertEquals(1, connection.get()!!.disconnectCount.get())
    }
}
