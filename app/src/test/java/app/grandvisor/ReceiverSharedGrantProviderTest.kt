package app.grandvisor

import app.grandvisor.cast.local.ReceiverSharedGrant
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReceiverSharedGrantProviderTest {
    private class Reply(url: URL, private val body: String) : HttpURLConnection(url) {
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
        override fun getContentLengthLong() = body.toByteArray().size.toLong()
    }

    @Test fun sharedResponseCoversOnlyExactAuthorisedChannelLicences() = runBlocking {
        val requests = mutableListOf<String>()
        val api = F1TvApi("test-agent", "0") { url ->
            when {
                url.path.endsWith("/config") -> Reply(url, "{}")
                url.path.endsWith("/USER/ENTITLEMENT") -> Reply(url, """{"resultObj":{"entitlementToken":"fixture"}}""")
                url.path.endsWith("/USER/LOCATION") -> Reply(url, """{"resultObj":{"userLocation":[{"entitlement":"PREMIUM","groupId":1}]}}""")
                url.path.endsWith("/CONTENT/PLAY") -> {
                    requests.add(url.query)
                    Reply(url, """{"resultObj":{"streamType":"DASH", "laURL":"https://example.test/licence-a",
                        "tme":{"feeds":[
                            {"metadata":{"channel_id":12},"url":"https://example.test/a.mpd"},
                            {"metadata":{"channel_id":13},"url":"https://example.test/b.mpd"},
                            {"metadata":{"channel_id":14},"url":"https://example.test/c.mpd", "laURL":"https://example.test/licence-b"}
                        ]}}}""")
                }
                else -> throw AssertionError("Unexpected test request")
            }
        }
        api.platform = "ANDROID"
        api.login("fixture")
        val offers = api.multiPlay(100L, 12).streamsByChannel.mapValues { it.value.licenseUrl }
        assertEquals(setOf(12, 13), ReceiverSharedGrant.channels(12, listOf(12), offers))
        assertEquals(setOf(12, 13), ReceiverSharedGrant.channels(12, listOf(12, 13), offers))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12, 14), offers))
        assertNull(ReceiverSharedGrant.channels(12, listOf(12, 99), offers))
        assertEquals(listOf("contentId=100&player=player_tm&channelId=12"), requests)
    }
}
