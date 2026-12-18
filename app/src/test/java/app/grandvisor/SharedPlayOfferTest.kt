package app.grandvisor

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SharedPlayOfferTest {
    private class Reply(url:URL,private val status:Int,body:String):HttpURLConnection(url){
        private val bytes=body.toByteArray()
        override fun connect()=Unit
        override fun disconnect()=Unit
        override fun usingProxy()=false
        override fun getResponseCode()=status
        override fun getInputStream()=ByteArrayInputStream(bytes)
        override fun getErrorStream()=ByteArrayInputStream(bytes)
        override fun getContentLengthLong()=bytes.size.toLong()
    }
    private data class Fixture(val owner:F1TvApi,val requests:MutableList<String>)
    private suspend fun fixture(reply:(URL)->HttpURLConnection):Fixture{
        val requests=mutableListOf<String>()
        val owner=F1TvApi("test-agent","0"){url->
            when {
                url.path.endsWith("/config")->Reply(url,200,"{}")
                url.path.endsWith("/USER/ENTITLEMENT")->Reply(url,200,"""{"resultObj":{"entitlementToken":"fixture"}}""")
                url.path.endsWith("/USER/LOCATION")->Reply(url,200,"""{"resultObj":{"userLocation":[{"entitlement":"PREMIUM","groupId":1}]}}""")
                url.path.endsWith("/CONTENT/PLAY")-> { requests.add(url.query);reply(url) }
                else->throw AssertionError("Unexpected test request")
            }
        }
        owner.platform="ANDROID"
        owner.login("fixture")
        return Fixture(owner,requests)
    }

    @Test fun successfulOrdinaryResponseCarriesOnlyItsExactRequestedChannel()=runBlocking {
        val (api,requests)=fixture{url->Reply(url,200,"""{"resultObj":{"url":"https://example.test/feed.m3u8?token=fixture","streamType":"HLS"}}""")}
        val error=runCatching{api.multiPlay(100L,12)}.exceptionOrNull()
        assertTrue(error is SharedPlayOrdinaryOffer)
        val ordinary=error as SharedPlayOrdinaryOffer
        assertEquals(12,ordinary.channelId)
        assertEquals("channel-12",ordinary.offer.profileLabel)
        assertEquals("player_tm",ordinary.offer.playerType)
        assertFalse(ordinary.message.orEmpty().contains("fixture"))
        assertEquals(listOf("contentId=100&player=player_tm&channelId=12"),requests)
    }

    @Test fun normalMultiviewResultRemainsTheSharedSession()=runBlocking {
        val (api,requests)=fixture{url->Reply(url,200,"""{"resultObj":{"streamType":"DASH","tme":{"feeds":[{"metadata":{"channel_id":12},"url":"https://example.test/a.mpd"},{"metadata":{"channel_id":13},"url":"https://example.test/b.mpd"}]}}}""")}
        val shared=api.multiPlay(100L,12)
        assertEquals(setOf(12,13),shared.feeds.keys)
        assertEquals("player_tm",shared.streamsByChannel[13]?.playerType)
        assertEquals(1,requests.size)
    }

    @Test fun sharedTransportHttpAndMalformedResponsesNeverBecomeRefusals()=runBlocking {
        val responses=listOf<(URL)->HttpURLConnection>(
            {throw UnknownHostException("fixture dns")}, {throw ConnectException("fixture connect")},
            {throw SocketTimeoutException("fixture timeout")}, {throw IOException("fixture read")},
            {Reply(it,401,"{}")}, {Reply(it,403,"{}")}, {Reply(it,429,"{}")}, {Reply(it,503,"{}")},
            {Reply(it,200,"not-json")},{Reply(it,200,"""{"resultObj":{"metadata":{"url":"https://example.test/x.mpd"}}}""")},
            {Reply(it,200,"""{"resultObj":{"tme":null,"url":"https://example.test/x.mpd"}}""")},
            {Reply(it,200,"""{"resultObj":{"tme":{"feeds":[]},"url":"https://example.test/x.mpd"}}""")},
            {Reply(it,200,"""{"resultObj":{"errorCode":"ENTITLEMENT","url":"https://example.test/x.mpd"}}""")},
        )
        for(reply in responses){
            val (api,requests)=fixture(reply)
            val failure=runCatching{api.multiPlay(100L,12)}.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(failure is SharedPlayOrdinaryOffer)
            assertEquals(1,requests.size)
        }
    }

    @Test fun ordinaryArchiveCanRetryAnExplicitMissingSharedOfferButNotAuthorizationOrTransientErrors() = runBlocking {
        for (status in listOf(401, 403, 404, 429, 503)) {
            val (api, requests) = fixture { Reply(it, status, "{}") }
            val failure = runCatching { api.multiPlay(1000003917L, 1025) }.exceptionOrNull()
            assertTrue(failure is F1TvHttpException)
            assertEquals(status == 404, permitsOrdinaryReplayOffer(failure as F1TvHttpException))
            assertEquals(1, requests.size)
        }
        val (api, requests) = fixture { url ->
            val isShared = url.query.contains("player=player_tm")
            Reply(url, 200, if (isShared) """{"resultObj":{"tme":{"feeds":[]}}}"""
                else """{"resultObj":{"url":"https://fixture.test/imola.m3u8","streamType":"HLS"}}""")
        }
        val sharedFailure = runCatching { api.multiPlay(1000003917L, 1025) }.exceptionOrNull()
        assertTrue(sharedFailure is SharedReplayFeedUnavailable)
        assertTrue(permitsOrdinaryReplayOffer(sharedFailure as SharedReplayFeedUnavailable))
        assertEquals("channel-1025", api.contentPlay(1000003917L, 1025, fallback = true).profileLabel)
        assertEquals(listOf("contentId=1000003917&player=player_tm&channelId=1025",
            "contentId=1000003917&player=player_bm&channelId=1025"), requests)
    }

    @Test fun imolaStandaloneRefusalIsSpecificAndLeavesTheOtherAuthorizedFeedAvailable() = runBlocking {
        val (api,requests) = fixture { url ->
            if (url.query.endsWith("channelId=1025"))
                Reply(url,500,"""{"errorDescription":"ACN_1006","message":"secret fixture body","resultObj":{}}""")
            else Reply(url,200,"""{"resultObj":{"url":"https://example.test/hamilton.m3u8","streamType":"HLS"}}""")
        }
        val error = runCatching { api.contentPlay(1000003917L,1025,fallback=true) }.exceptionOrNull() as F1TvHttpException
        assertEquals(500,error.status)
        assertEquals("ACN_1006",error.providerCode)
        assertFalse(error.message.orEmpty().contains("secret fixture body"))
        assertFalse(permitsOrdinaryReplayOffer(error))
        assertEquals("channel-1006",api.contentPlay(1000003917L,1006).profileLabel)
        assertEquals(listOf("contentId=1000003917&player=player_bm&channelId=1025",
            "contentId=1000003917&player=player_bm&channelId=1006"),requests)
    }

    @Test fun legacyDefaultOfferRequiresAnExplicitMatchAndUsesTheOrdinaryPlayEndpoint() = runBlocking {
        for ((channelField, accepted) in listOf(
            ",\"channelId\":1025" to true, ",\"channelId\":1006" to false, "" to false,
        )) {
            val (api, requests) = fixture { url ->
                if (url.query.contains("channelId="))
                    Reply(url, 500, """{"errorDescription":"ACN_1006","resultObj":{}}""")
                else Reply(url, 200, """{"resultObj":{"url":"https://fixture.test/archive.m3u8","streamType":"HLS"$channelField}}""")
            }
            val refused = runCatching { api.contentPlay(1000003917L, 1025) }.exceptionOrNull() as F1TvHttpException
            assertTrue(permitsArchiveDefaultOffer(refused))
            val offer = api.archiveDefaultPlay(1000003917L, 1025)
            assertEquals(if (accepted) "channel-1025" else null, offer?.profileLabel)
            assertEquals(listOf("contentId=1000003917&player=player_bm&channelId=1025",
                "contentId=1000003917&player=player_bm"), requests)
        }
    }

    @Test fun archiveDefaultOfferDoesNotRetryAccessDenialsOrGenericServerFailures() {
        for (status in listOf(401, 403, 429, 500, 503))
            assertFalse(permitsArchiveDefaultOffer(F1TvHttpException(status, "CONTENT/PLAY")))
        assertFalse(permitsArchiveDefaultOffer(F1TvHttpException(403, "CONTENT/PLAY", "ACN_1006")))
        assertFalse(permitsArchiveDefaultOffer(F1TvHttpException(500, "OTHER", "ACN_1006")))
    }

    @Test fun aDifferentReportedChannelCannotBePassedOffAsTheRequestedCamera() = runBlocking {
        val (api, _) = fixture { url ->
            Reply(url, 200, """{"resultObj":{"url":"https://fixture.test/archive.m3u8","streamType":"HLS","channelId":1006}}""")
        }
        assertEquals("F1 returned a different channel from the one requested",
            runCatching { api.contentPlay(1000003917L, 1025) }.exceptionOrNull()?.message)
    }

    @Test fun legacyArchiveMissingSharedOfferAllowsTheSameChannelStandalone() = runBlocking {
        val replay = 1000003917L
        val channel = 1006
        val (api, requests) = fixture { url ->
            if (url.query.contains("player=player_tm"))
                Reply(url, 404, """{"errorDescription":"ACN_1005","resultObj":{}}""")
            else Reply(url, 200, """{"resultObj":{"url":"https://fixture.test/imola.m3u8","streamType":"HLS"}}""")
        }
        val error = runCatching { api.multiPlay(replay, channel) }.exceptionOrNull() as F1TvHttpException
        assertTrue(permitsOrdinaryReplayOffer(error))
        assertEquals("channel-$channel", api.contentPlay(replay, channel, fallback = true).profileLabel)
        assertEquals(listOf("contentId=$replay&player=player_tm&channelId=$channel",
            "contentId=$replay&player=player_bm&channelId=$channel"), requests)
        assertFalse(permitsOrdinaryReplayOffer(F1TvHttpException(404, "CONTENT/PLAY", "ACN_1006")))
        assertFalse(permitsOrdinaryReplayOffer(F1TvHttpException(404, "OTHER", "ACN_1005")))
        for (status in listOf(401, 403, 429, 500)) {
            assertFalse(permitsOrdinaryReplayOffer(F1TvHttpException(status, "CONTENT/PLAY", "ACN_1005")))
        }
    }

    @Test fun ordinaryPredicateRequiresRecognizableSecureOfferAndNoMultiviewField(){
        fun eligible(body:String)=PlaybackOffers.explicitOrdinarySharedResponse(JSONObject(body),"",null,true)
        assertTrue(eligible("""{"url":"https://example.test/feed.mpd"}"""))
        assertTrue(eligible("""{"url":"https://example.test/extensionless","streamType":"DASH_WV"}"""))
        assertFalse(eligible("""{"url":"https://example.test/unknown"}"""))
        assertFalse(eligible("""{"url":"http://example.test/feed.mpd"}"""))
        assertFalse(eligible("""{"url":"https://user@example.test/feed.mpd"}"""))
        assertFalse(eligible("""{"url":"https:///feed.mpd"}"""))
        assertFalse(eligible("""{"url":"https://example.test/feed.mpd","tme":"broken"}"""))
    }
}
