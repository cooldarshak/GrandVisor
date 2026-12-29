package app.grandvisor

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.PreviewGridClock
import app.grandvisor.scene.VideoSourceRect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PreviewGridOfferTest {
    private val streams = (1..3).associateWith {
        PlayInfo("https://example.test/$it/index.m3u8?signature=private", null, "HLS", profileLabel = "channel-$it")
    }

    private fun response() = JSONObject().put("tme", JSONObject().put("feeds", JSONArray().apply {
        streams.forEach { (id, stream) ->
            put(JSONObject().put("metadata",JSONObject().put("channel_id", id)).put("url", stream.url))
        }
    }))

    private fun rootFeed(root: JSONObject) = root.getJSONObject("tme").getJSONArray("feeds").getJSONObject(0)

    private fun mapped(change: (JSONObject) -> Unit = {}): JSONObject {
        val grid = JSONObject("""{
          "width":640, "height":180, "synchronized":true, "coordinateSystem":"DISPLAY_PIXELS_TOP_LEFT",
          "regions":[
           {"channel_id":2,"x":0,"y":0,"width":320,"height":180},
           {"channel_id":3,"x":320,"y":0,"width":320,"height":180}
          ]}""")
        change(grid)
        return response().also { rootFeed(it).getJSONObject("metadata").put("previewGrid", grid) }
    }

    @Test fun singleAuthorizedResponseContainsIndependentCamerasOnly() {
        val offer = MultiPlay(streams.mapValues { it.value.url }, null, "HLS", streams)
        assertEquals(PreviewGridOffer.Verdict.UNVERIFIED, offer.previewGrid.verdict)
        offer.inspectPreviewGrid(response())
        assertEquals(PreviewGridOffer.Verdict.NO_SIGNAL, offer.previewGrid.verdict)
        assertNull(offer.previewGrid.mapped)
        assertEquals(3, offer.feeds.size)
        assertFalse("signature" in offer.previewGrid.details)
    }

    @Test fun tileDimensionsAloneDoNotSuggestAPreviewGrid() {
        val channels = (1..26).associateWith { id ->
            PlayInfo("https://example.test/$id/master.m3u8", null, "HLS", profileLabel = "channel-$id")
        }
        val feeds = JSONArray()
        channels.forEach { (id, stream) ->
            feeds.put(JSONObject().put("metadata", JSONObject().put("channel_id", id)).put("url", stream.url))
        }
        val root = JSONObject().put("tme", JSONObject().put("feeds", feeds)
            .put("advanced", JSONObject().put("tile_size", JSONObject().put("width", 320).put("height", 192))))
        val offer = PreviewGridOffer.inspect(root, channels)
        assertEquals(PreviewGridOffer.Verdict.NO_SIGNAL, offer.verdict)
        assertNull(offer.mapped)
        assertTrue(offer.details.contains("tileSize=true"))
        assertFalse(offer.details.contains("TME.REGION"))
        assertEquals("Checked 26 feeds. No shared grid found.", offer.unavailableMessage(false))
        assertEquals("Sender only. Checked 26 feeds. No shared grid found.", offer.unavailableMessage(true))
        assertFalse(PreviewGridOffer.UNKNOWN.unavailableMessage(false).contains("Checked"))
    }

    @Test fun tileDimensionsDoNotHideAMappedSource() {
        val root = mapped()
        root.getJSONObject("tme").put("advanced", JSONObject().put("tile_size", JSONObject()
            .put("width", 320).put("height", 192)))
        val offer = PreviewGridOffer.inspect(root, streams)
        assertEquals(PreviewGridOffer.Verdict.MAPPED_OFFER, offer.verdict)
        assertEquals(2, requireNotNull(offer.mapped).regions.size)
    }

    @Test fun signalNamesAreBoundedAndSecretsNeverBecomeGridInputsOrLogText() {
        val root = response().put("settings", JSONObject()
            .put("mosaicEXAMPLE", JSONObject().put("url","https://sensitive.example/secret"))
            .put("licenseToken",JSONObject().put("sprite",true)))
        root.getJSONObject("tme").put("previewOffer",JSONArray().put(JSONObject().put("type","thumbnail")))
        rootFeed(root).getJSONObject("metadata").put("regionMap", "fake-provider-data")
        val probe=PreviewGridOffer.inspect(root,streams)
        assertEquals(PreviewGridOffer.Verdict.SIGNAL_ONLY,probe.verdict)
        assertNull(probe.mapped)
        for (hint in listOf("SETTINGS.MOSAIC","TME.PREVIEW","META.REGION","TME.STILL"))
            assertTrue(probe.details, hint in probe.details)
        for (value in listOf("EXAMPLE","private","https","secret","sensitive","sprite","SETTINGS.STILL","fake-provider-data"))
            assertFalse(value, value in probe.details)
    }

    @Test fun croppedCoordinatesStayInsideMappedDisplayPlaneAndIgnorePadding() {
        val proof=PreviewGridOffer.inspect(mapped(),streams)
        assertEquals(PreviewGridOffer.Verdict.MAPPED_OFFER, proof.verdict)
        val mapping=requireNotNull(proof.mapped)
        assertEquals(1,mapping.channel)
        val origin=VideoSourceRect(1000,600,640,180)
        assertEquals(listOf(VideoSourceRect(1000,600,320,180),VideoSourceRect(1320,600,320,180)),
            mapping.crops(origin,1920,1080))
        assertNull(mapping.crops(origin.copy(width=960),1920,1080))
        assertNull(mapping.crops(origin.copy(x=Int.MAX_VALUE),1920,1080))
        assertNull(mapping.crops(origin,1920,720))
    }

    @Test fun installedGridUsesTheSameUniformCellOrExplicitCropAsTheMainRenderer() {
        val mapping = requireNotNull(PreviewGridOffer.inspect(mapped(),streams).mapped)
        fun atlas(rects: List<VideoSourceRect> = emptyList(), columns: Int = 2,
                  labels: List<String> = listOf("channel-2","channel-3","channel-1")) =
            InstalledAtlasDescriptor(Any(), labels, 1408, 384, 1408, 384, columns, 704, 192,
                640, 180, rects, 50.0)
        assertEquals(VideoSourceRect(320,192,320,180), mapping.crops(atlas())?.last())
        val cells = listOf(VideoSourceRect(0,0,640,180), VideoSourceRect(704,0,640,180),
            VideoSourceRect(32,200,640,180))
        assertEquals(VideoSourceRect(352,200,320,180),mapping.crops(atlas(cells))?.last())
        assertNull(mapping.crops(atlas(cells.take(2))))
        assertNull(mapping.crops(atlas(columns=0)))
        assertNull(mapping.crops(atlas(labels=listOf("channel-2","channel-3"))))
        assertNull(mapping.crops(atlas(labels=listOf("channel-1","channel-1"))))
    }

    @Test fun invalidOrAmbiguousMapsAreSignalsOnly() {
        val invalid = listOf(
            mapped { it.put("synchronized",false) },
            mapped { it.put("url","https://example.test/a-different-source.m3u8") },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("licenseUrl","different") },
            mapped { it.remove("coordinateSystem") },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("x", 315) },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("width", Int.MAX_VALUE) },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("channel_id", 4) },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("channel_id", 1) },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("channel_id", 2) },
            mapped { it.getJSONArray("regions").getJSONObject(1).put("height", 42.5) },
            mapped().also { rootFeed(it).put("url","https://example.test/other.m3u8") },
            mapped().also { rootFeed(it).getJSONObject("metadata").put("mosaic",JSONObject()) },
        )
        for (r in invalid) assertEquals(PreviewGridOffer.Verdict.SIGNAL_ONLY,PreviewGridOffer.inspect(r,streams).verdict)
    }

    @Test fun neverGuessHiddenRegionsOrAssumeAnotherOfferIsAuthorized() {
        val root = mapped()
        val changed=streams.toMutableMap().apply { this[1]=getValue(1).copy(url="https://example.test/unrelated.m3u8") }
        assertNull(PreviewGridOffer.inspect(root,changed).mapped)
        val ownerChanged=streams.toMutableMap().apply { this[1]=getValue(1).copy(profileLabel="channel-2") }
        assertNull(PreviewGridOffer.inspect(root,ownerChanged).mapped)
        val extra = JSONArray().apply { repeat(65) { put(JSONObject()) } }
        root.put("settings",extra)
        assertEquals(PreviewGridOffer.Verdict.UNVERIFIED, PreviewGridOffer.inspect(root,streams).verdict)
        assertNull(PreviewGridOffer.inspect(root,streams).mapped)
        assertEquals(PreviewGridOffer.Verdict.UNVERIFIED, PreviewGridOffer.inspect(JSONObject(),streams).verdict)
    }

    @Test fun twoAdvancingSubmissionsMustShareGenerationAndHaveDifferentSourcePictures() {
        val probe = PreviewGridClock(1_000_000L)
        probe.accept(1,500_000,500,1_000_000)
        probe.accept(1,2_000_000,1_000,2_100_000)
        probe.accept(1,2_000_000,2_000,2_200_000)
        probe.accept(1,3_000_000,1_000,3_100_000)
        probe.accept(2,4_000_000,2_000,4_100_000)
        probe.accept(2,5_000_000,5_000_000,5_100_000)
        assertNull(probe.elapsedMs)
        probe.accept(2,6_000_000,5_020_000,6_200_000)
        assertEquals(5.2, probe.elapsedMs!!, 0.001)
    }
}
