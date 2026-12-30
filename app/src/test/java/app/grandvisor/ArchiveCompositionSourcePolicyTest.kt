package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ArchiveCompositionSourcePolicyTest {
    @Test fun copiedOfferCannotCarryAnEarlierManifestHintOrSignedCandidate() {
        val hls="https://f1.test/alt.m3u8?ticket=first"
        val original=stream("main","mpd",hls)
        assertEquals(hls,ArchiveCompositionSourcePolicy.select(listOf(original)).feeds.single().manifestUrl)
        assertEquals(ManifestProtocol.DASH,original.protocolHint)
        val changed=original.copy(authorizedHlsCandidateUrl=null)
        assertFalse(ArchiveCompositionSourcePolicy.mayContainClearArchive(listOf(changed)))
        val fresh=changed.copy(url="https://f1.test/main.m3u8?ticket=fresh")
        assertEquals(ManifestProtocol.HLS,fresh.protocolHint)
        assertEquals(fresh.url,ArchiveCompositionSourcePolicy.select(listOf(fresh)).feeds.single().manifestUrl)
        assertFalse(fresh.toString().contains("ticket"))
    }

    private fun stream(name: String, protocol: String, hls: String? = null, group: String = "content-2026") =
        PlayInfo("https://f1.test/${name}.${protocol}", "https://f1.test/license", "DASH_WV",
            profileLabel = name, profileGroup = group, authorizedHlsCandidateUrl = hls)

    @Test fun explicitClearHevcSurvivesTheSiblingBudget() {
        fun offer(id:String,type:String="HLS",license:String?=null)=
            PlaybackOffer("https://test.com/$id.m3u8",type,license,"url")
        val offers=listOf(offer("main"),offer("a"),offer("b"),offer("secure","HLS_HEVC","license"),offer("c","hls-hvc1"))
        val primary=offers.first()
        val source=PlayInfo(primary.url,null,"HLS",profileLabel="main",profileGroup="race",
            hlsAlternatives=PlaybackOffers.alternatives(offers,primary,"main","race"))
        assertEquals(listOf(offers.last().url,offers[1].url),
            ArchiveCompositionSourcePolicy.select(listOf(source),localReplay=true).feeds.single().alternativeManifestUrls)
    }

    @Test fun alternativesBelongToOneOrdinaryChannelAndOnlyLocalReplay() {
        val channel = org.json.JSONObject("""{"channelId":1,"url":"https://test.com/main.m3u8","variants":[
            {"channelId":2,"url":"https://test.com/other.m3u8"},
            {"url":"https://test.com/secure.m3u8","laURL":"https://test.com/license"},
            {"url":"https://user@test.com/unsafe.m3u8"},
            {"url":"https://test.com/alternative.m3u8?secret"}]}""")
        val offers = PlaybackOffers.read(channel,"HLS",null)
        val primary = offers.first()
        val source = PlayInfo(primary.url, null, "HLS", profileLabel="main", profileGroup="race",
            hlsAlternatives=PlaybackOffers.alternatives(offers,primary,"main","race"))
        fun feed(info:PlayInfo) = ArchiveCompositionSourcePolicy.select(listOf(info),localReplay=true).feeds.single()
        assertEquals(listOf("https://test.com/alternative.m3u8?secret"),feed(source).alternativeManifestUrls)
        val original = source.copy(hlsAlternatives = null)
        assertFalse(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(listOf(source), feed(original)))
        assertFalse(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(listOf(original), feed(source)))
        assertTrue(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(listOf(source), feed(source)))
        assertFalse(feed(source).toString().contains("secret"))
        assertFalse(source.copy(licenseUrl="secret").toString().contains("secret"))
        assertFalse(source.toString().contains("test.com"))
        assertTrue(ArchiveCompositionSourcePolicy.select(listOf(source)).feeds.single().alternativeManifestUrls.isEmpty())
        for (other in listOf(source.copy(profileGroup="next"),source.copy(profileLabel="other"),
                source.copy(url=primary.url+"?renewed"),source.copy(licenseUrl="protected"))) {
            assertTrue(feed(other).alternativeManifestUrls.isEmpty())
        }
    }

    @Test fun diagnosticSampleAdmissionCannotChangeProtectedPlayback() {
        val licensed = stream("main","m3u8")
        val clearCandidate = licensed.copy(licenseUrl=null)
        fun eligible(vararg offers: PlayInfo) =
            ArchiveCompositionSourcePolicy.canPreparePlayerProbe(false,offers.toList())
        assertFalse(eligible())
        assertFalse(eligible(licensed))
        assertFalse(eligible(clearCandidate,stream("other","m3u8")))
        assertFalse(eligible(stream("main","mpd").copy(licenseUrl=null)))
        assertFalse(ArchiveCompositionSourcePolicy.canPreparePlayerProbe(true,listOf(clearCandidate)))
        assertTrue(eligible(clearCandidate))
        assertTrue(ArchiveCompositionSourcePolicy.select(listOf(licensed)).mayContainClearArchive)
    }

    @Test fun dashSelectedButAuthorizedHlsAlternativeIsProbedFirst() {
        val sources = listOf(stream("main", "mpd", "https://f1.test/main.m3u8"),
            stream("onboard", "mpd", "https://f1.test/onboard.m3u8"))
        val selected = ArchiveCompositionSourcePolicy.select(sources)
        assertTrue(selected.mayContainClearArchive)
        assertEquals("https://f1.test/main.m3u8", selected.feeds[0].manifestUrl)
        assertEquals("https://f1.test/onboard.m3u8", selected.feeds[1].manifestUrl)
    }

    @Test fun licenseUrlDoesNotForceProtectedWhenSelectedUrlIsHls() {
        val choice = ArchiveCompositionSourcePolicy.select(listOf(
            stream("main", "m3u8"), stream("onboard", "m3u8")))
        assertTrue(choice.mayContainClearArchive)
    }

    @Test fun dashOnlyOffersRemainProtectedAndDoNotInventHls() {
        val choice = ArchiveCompositionSourcePolicy.select(listOf(
            stream("main", "mpd"), stream("onboard", "mpd")))
        assertFalse(choice.mayContainClearArchive)
        assertEquals("https://f1.test/main.mpd", choice.feeds[0].manifestUrl)
    }

    @Test fun partialAlternativesNeverMixHlsAndDashInOnePreflight() {
        val sources = listOf(stream("main", "mpd", "https://f1.test/main.m3u8"), stream("onboard", "mpd"))
        val choice = ArchiveCompositionSourcePolicy.select(sources)
        assertFalse(choice.mayContainClearArchive)
        assertFalse(ArchiveCompositionSourcePolicy.mayContainClearArchive(sources))
        assertTrue(ArchiveCompositionSourcePolicy.mayContainClearArchive(sources.take(1)))
        assertTrue(choice.feeds.all { it.manifestUrl.endsWith(".mpd") })
    }

    @Test fun avcCompatibilityRequiresTheExactOrdinaryOfferAndClearHlsSelection() {
        val main = stream("international", "m3u8").copy(licenseUrl = null)
        val onboard = (1..3).map { stream("onboard-$it", "m3u8").copy(licenseUrl = null) }
        val inspected = app.grandvisor.tiled.F1DashFeedCapture.Feed(main.profileLabel, main.url)
        assertTrue(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(listOf(main) + onboard.take(1), inspected))
        assertTrue(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(listOf(main) + onboard, inspected))
        assertFalse(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(onboard, inspected))
        assertFalse(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(
            listOf(main.copy(url = "${main.url}?refreshed")) + onboard, inspected))
        assertFalse(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(
            listOf(main.copy(url = "https://f1.test/international.mpd", authorizedHlsCandidateUrl = main.url)), inspected))
        assertFalse(ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(
            listOf(main, stream("licensed", "m3u8")), inspected))
    }

    @Test fun confirmedOrdinaryAvcOverridesSingleButOtherOffersKeepTheUserPreference() {
        val main = stream("international", "m3u8").copy(licenseUrl = null)
        val onboard = stream("onboard", "m3u8").copy(licenseUrl = null)
        val proof = app.grandvisor.tiled.F1DashFeedCapture.Feed(main.profileLabel, main.url)
        fun mode(sources: List<PlayInfo>, preference: DecoderMode): DecoderMode {
            val ordinaryAvc = ArchiveCompositionSourcePolicy.matchesOrdinaryAvcOffer(sources, proof)
            return ArchiveCompositionSourcePolicy.decoderPreference(preference, ordinaryAvc)
        }

        assertEquals(DecoderMode.MULTIPLE, mode(listOf(main), DecoderMode.SINGLE))
        assertEquals(DecoderMode.MULTIPLE, mode(listOf(main, onboard), DecoderMode.SINGLE))
        assertEquals(DecoderMode.MULTIPLE, mode(listOf(main, onboard), DecoderMode.MULTIPLE))
        assertEquals(DecoderMode.SINGLE, mode(listOf(main.copy(url = "https://f1.test/hevc.m3u8"),
            onboard), DecoderMode.SINGLE))
        assertEquals(DecoderMode.SINGLE, mode(listOf(main.copy(licenseUrl = "https://f1.test/license"),
            onboard), DecoderMode.SINGLE))
    }

    @Test fun rollingHintRequiresFreshExactOwnersAndManualRenditions() {
        val hint = ArchiveRollingRouteHint<Any>(20L)
        val first = Any()
        val second = Any()
        val owners = listOf(first, second)
        val heights = listOf(1080, 540)
        hint.remember(7L, owners, heights, 100L)
        assertTrue(hint.matches(7L, owners, heights, 119L))
        assertFalse(hint.matches(7L, owners, heights, 120L))
        hint.remember(7L, owners, heights, 120L)
        assertFalse(hint.matches(7L, listOf(first, Any()), heights, 121L))
        hint.remember(7L, owners, heights, 120L)
        assertFalse(hint.matches(7L, owners, listOf(720, 540), 121L))
        hint.remember(7L, owners, listOf(0, 540), 120L)
        assertFalse(hint.matches(7L, owners, listOf(0, 540), 121L))
        hint.remember(7L, owners, heights, 120L)
        assertFalse(hint.matches(8L, owners, heights, 121L))
        hint.remember(7L, owners, heights, 120L)
        hint.clear()
        assertFalse(hint.matches(7L, owners, heights, 121L))
    }

    @Test fun rejectsMixingChannelsFromDifferentSessions() {
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveCompositionSourcePolicy.select(listOf(
                stream("main", "mpd", group = "session-A"), stream("onboard", "mpd", group = "session-B")))
        }
    }
}
