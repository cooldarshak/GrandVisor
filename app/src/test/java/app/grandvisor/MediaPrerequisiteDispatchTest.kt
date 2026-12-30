package app.grandvisor

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class MediaPrerequisiteDispatchTest {
    @Test fun metadataTagSurvivesSynchronousAdmissionAndClearsOnFailure() {
        assertFalse(MediaRequestRole.prerequisiteOpen())
        try {
            MediaRequestRole.withPrerequisite {
                MediaRequestRole.withRole(PlanVRequestRole.MANDATORY) {
                    assertTrue(MediaRequestRole.prerequisiteOpen())
                    MediaRequestRole.withPrerequisite { assertTrue(MediaRequestRole.prerequisiteOpen()) }
                    assertTrue(MediaRequestRole.prerequisiteOpen())
                    throw IOException("cancel")
                }
            }
        } catch (_: IOException) {}
        assertFalse(MediaRequestRole.prerequisiteOpen())
        assertEquals(PlanVRequestRole.UNCLASSIFIED, MediaRequestRole.current())
    }

    @Test fun mandatoryMetadataCanPassFiveWaitingHeadersOnlyOnTheSameH2Origin() {
        val running = CountDownLatch(5)
        val release = CountDownLatch(1)
        val metadata = CountDownLatch(1)
        val releaseMetadata = CountDownLatch(1)
        val finished = CountDownLatch(6)
        val ordinary = OkHttpClient.Builder().addInterceptor { chain ->
            val selected = chain.request().url.encodedPath == "/master"
            val started = if (selected) metadata else running
            started.countDown()
            if (!(if (selected) releaseMetadata else release).await(8, TimeUnit.SECONDS))
                throw IOException("test timed out")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).message("ok")
                .code(200).body(ByteArray(0).toResponseBody()).build()
        }.build()
        val dispatch = MediaPrerequisiteDispatch(ordinary)
        val callback = object : Callback {
            override fun onFailure(call: Call, e: IOException) { finished.countDown() }
            override fun onResponse(call: Call, response: Response) { response.close(); finished.countDown() }
        }
        fun request(url: String) = Request.Builder().url(url).build()
        val target = request("https://fixture.invalid/master")
        try {
            assertSame(ordinary, dispatch.select(target) { true })
            repeat(5) { ordinary.newCall(request("https://fixture.invalid/video/$it")).enqueue(callback) }
            assertTrue(running.await(3, TimeUnit.SECONDS))
            assertSame(ordinary, dispatch.select(target) { false })
            assertSame(ordinary, dispatch.select(request("https://fixture.invalid:4431/master")) { true })
            assertSame(ordinary, dispatch.select(request("https://another.invalid/master")) { true })
            assertSame(ordinary, dispatch.select(request("http://fixture.invalid/master")) { true })
            val claim = requireNotNull(dispatch.acquire(target) { true })
            assertNull(dispatch.acquire(target) { true })
            claim.submitted()
            val next = requireNotNull(dispatch.acquire(target) { true })
            claim.submitted() // stale release cannot free the next admission
            assertNull(dispatch.acquire(target) { true })
            val selected = next.client
            assertNotSame(ordinary, selected)
            assertSame(ordinary.connectionPool, selected.connectionPool)
            assertSame(ordinary.dispatcher.executorService, selected.dispatcher.executorService)
            assertEquals(1, selected.dispatcher.maxRequests)
            selected.newCall(target).enqueue(callback)
            next.submitted()
            assertTrue(metadata.await(3, TimeUnit.SECONDS))
            assertEquals(5, ordinary.dispatcher.runningCallsCount())
            assertSame(ordinary, dispatch.select(target) { true })
        } finally {
            release.countDown()
            releaseMetadata.countDown()
            ordinary.dispatcher.executorService.shutdown()
        }
        assertTrue(finished.await(3, TimeUnit.SECONDS))
    }
}
