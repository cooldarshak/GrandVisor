package app.grandvisor.tiled

import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import app.grandvisor.ManifestProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class F1DashFeedCaptureTest {
    @Test fun finiteProtectedHlsSuccessorNeedsTheSameProgrammeAndBothExactStarts() {
        val boundary = 1_920_000L
        val starts = listOf(boundary, boundary)
        val retained = F1HlsFeedCapture.FiniteProtectedReplay("programme",
            android.net.Uri.parse("https://example.test/programme.m3u8"), 90_000_000L, 3, "init-id", -42_000L)
        assertTrue(retained.accepts(retained.copy(), starts, boundary))
        assertFalse(retained.accepts(null, starts, boundary))
        assertFalse(retained.accepts(retained, listOf(boundary, boundary + 1), boundary))
        assertFalse(retained.accepts(retained, listOf(boundary), boundary))
        assertFalse(retained.accepts(retained.copy(originUs = 91_000_000L), starts, boundary))
        assertFalse(retained.accepts(retained.copy(discontinuity = 4), starts, boundary))
        assertFalse(retained.accepts(retained.copy(initializationId = "other-init"), starts, boundary))
        assertFalse(retained.accepts(retained.copy(mediaOffsetUs = -41_999L), starts, boundary))
        assertFalse(retained.accepts(retained.copy(programme = "different"), starts, boundary))
    }

    private fun capture(body: String) = F1DashFeedCapture(
        "GrandVisor-test", "test-auth", "test-entitlement",
        dataSourceFactory = DataSource.Factory { ByteArrayDataSource(body.toByteArray()) }
    )
    private fun feeds(suffix: String = "") = listOf("channel-1004", "channel-1033").map {
        F1DashFeedCapture.Feed(it, "https://example.test/$it$suffix?token=NEVER_LOG")
    }

    @Test fun oneProgrammeManifestRequiresAnExactReservedSelection() = runBlocking {
        val group = "reserved-programme"
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val manifest = "#EXTM3U\n#EXT-X-VERSION:7\n".toByteArray()
        val capture = F1DashFeedCapture("test", "auth", "entitled",
            dataSourceFactory = DataSource.Factory {
                val source = ByteArrayDataSource(manifest)
                object : DataSource by source {
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        requests.add(requireNotNull(spec.uri.lastPathSegment))
                        return source.open(spec)
                    }
                }
            })
        val (programme, other) = feeds()
        try {
            assertTrue(runCatching { capture.captureAtPosition(group, listOf(programme), 0) }
                .exceptionOrNull() is IllegalArgumentException)
            ProtectedHevcLiveComposition.selectFeeds(group, listOf(programme.label),
                fullPictures = true, reserveProgrammeSlot = true)
            assertTrue(runCatching { capture.captureAtPosition(group, listOf(other), 0) }
                .exceptionOrNull() is IllegalArgumentException)
            assertTrue(requests.isEmpty())
            val result = capture.captureAtPosition(group, listOf(programme), 0)
            assertEquals(mapOf(programme.label to ManifestProtocol.HLS), result.actualManifests)
            assertEquals(listOf(programme.label), requests.toList())
            assertNull(ProtectedHevcLiveComposition.latestOutputVersion(group))
        } finally {
            capture.reset()
            ProtectedHevcLiveComposition.clearSelection(group, discardInitialization = true)
        }
    }

    @Test fun extensionlessHlsResponseFailsPermanentlyWithoutDecoderHandoff() = runBlocking {
        val capture = capture("#EXTM3U\n#EXT-X-VERSION:7\n")
        val snapshot = capture.captureAtPosition("test-hls", feeds(), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("actual manifest is HLS"))
        assertFalse(snapshot.detail.orEmpty().contains("NEVER_LOG"))
        assertTrue(snapshot.actualManifests.values.contains(ManifestProtocol.HLS))
    }

    @Test fun mpdUrlReturningHlsIsNotPassedToTheDashParser() = runBlocking {
        val snapshot = capture("#EXTM3U\n#EXT-X-VERSION:7\n").captureAtPosition("test-mpd-hls", feeds(".mpd"), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("actual manifest is HLS"))
    }

    @Test fun dashWithoutHevcFailsBeforeAnyInitializationOrDecoderRelease() = runBlocking {
        val body = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="avc1.640028">
            <Representation id="avc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>"""
        val snapshot = capture(body).captureAtPosition("test-no-hevc", feeds(".mpd"), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty(), snapshot.detail.orEmpty().contains("no supported HEVC"))
    }

    @Test fun preparedDashIgnoresHigherUnusableRepresentationsBeforeCommonAndIndependentSelection() = runBlocking {
        val body = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="noInit" width="1280" height="720" bandwidth="3000000"/>
            <Representation id="noInitDuplicate" width="960" height="540" bandwidth="2000000"/>
            <Representation id="oversized" width="1280" height="720" bandwidth="4000000">
            <SegmentList duration="2"><Initialization sourceURL="oversized.mp4" range="0-2097152"/>
            <SegmentURL media="seg.m4s"/></SegmentList></Representation>
            <Representation id="short" width="960" height="540" bandwidth="3000000">
            <SegmentList duration="2"><Initialization sourceURL="short.mp4" range="0-6"/>
            <SegmentURL media="seg.m4s"/></SegmentList></Representation>
            <Representation id="usable" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>""".toByteArray()
        for (mixed in listOf(false, true)) {
            val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val factory = DataSource.Factory {
                val delegate = ByteArrayDataSource(body)
                object : DataSource by delegate {
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        requested.add(requireNotNull(spec.uri.lastPathSegment))
                        return delegate.open(spec)
                    }
                }
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            val selected = feeds(".mpd").mapIndexed { i, feed ->
                feed.copy(preferredHeight = if (mixed && i == 1) 540 else 720)
            }
            try {
                capture.preparePublishedFeed(selected[1], replay = true)?.close()
                val snapshot = capture.captureAtPosition("fallback", selected, 0)
                assertEquals(listOf(960 to 540), capture.offeredSourceDimensions[selected[1].label])
                assertFalse("short.mp4" in requested || "oversized.mp4" in requested)
                assertTrue("usable init was never reached: $requested", "init.mp4" in requested)
                // This deliberately invalid init must still fail the protection gate.
                assertEquals(0, snapshot.capturedFeeds)
                assertNotNull(snapshot.failure)
            } finally { capture.reset() }
        }
    }

    @Test fun reorderedEqualOffersKeepInitializationAndBetterOffersStillWin() = runBlocking {
        fun variant(id: String, rate: Int) = """
            <Representation id="$id" width="960" height="540" bandwidth="$rate">
            <SegmentTemplate initialization="$id.mp4" media="$id-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation>"""
        val first = variant("first", 1000000)
        val peer = variant("peer", 1000000)
        val better = variant("better", 1500000)
        // Enough structure for the initialization cache. There is no video
        // track or valid fragment, so this fixture can never publish output.
        val init = java.nio.ByteBuffer.allocate(16).putInt(16).put("moov".toByteArray())
            .putInt(8).put("trak".toByteArray()).array()
        for (mixed in listOf(false, true)) {
            val selected = feeds(".mpd").mapIndexed { i, feed ->
                feed.copy(preferredHeight = if (mixed && i == 1) 540 else 720)
            }
            val requested = java.util.concurrent.ConcurrentLinkedQueue<String>()
            var variants = first + peer
            val factory = DataSource.Factory {
                val manifest = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"
                    mediaPresentationDuration="PT60S" minBufferTime="PT1S">
                    <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
                    $variants</AdaptationSet></Period></MPD>""".toByteArray()
                object : DataSource by ByteArrayDataSource(manifest) {
                    private lateinit var source: ByteArrayDataSource
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        val path = requireNotNull(spec.uri.lastPathSegment)
                        if (path.endsWith(".mp4")) requested.add(path)
                        source = ByteArrayDataSource(if (path.endsWith(".mp4")) init else manifest)
                        return source.open(spec)
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int) = source.read(buffer, offset, length)
                    override fun getUri() = source.uri
                    override fun close() { if (::source.isInitialized) source.close() }
                }
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            try {
                suspend fun checkReads(offers: String, expected: List<String>) {
                    variants = offers
                    requested.clear()
                    val snapshot = capture.captureAtPosition("reorder", selected, 0)
                    assertEquals(expected, requested.toList())
                    assertEquals(0, snapshot.capturedFeeds)
                    assertNull(ProtectedHevcLiveComposition.latestOutputVersion("reorder"))
                }
                checkReads(first + peer, List(2) { "first.mp4" })
                checkReads(peer + first, emptyList())
                checkReads(peer + first + better, List(2) { "better.mp4" })
                checkReads(peer, List(2) { "peer.mp4" })
            } finally { capture.reset() }
        }
    }

    @Test fun fifthDashInitializationReadsWhileTwoInspectionsRemainBlocked() = runBlocking<Unit> {
        val requests = Semaphore(4)
        val reads = DashInitializationReads(5, requests)
        val release = CompletableDeferred<Unit>()
        val opened = CompletableDeferred<Unit>()
        val bodies = List(5) { byteArrayOf((it + 1).toByte()) }
        val order = mutableListOf<Int>()
        val inspecting = mutableListOf<Int>()
        try {
            val tasks = bodies.indices.map { lane ->
                async(start = CoroutineStart.UNDISPATCHED) {
                    reads.load(lane, read = {
                        order.add(lane)
                        if (order.size == bodies.size) opened.complete(Unit)
                        bodies[lane]
                    }) { bytes ->
                        inspecting.add(lane)
                        release.await()
                        bytes.single().toInt()
                    }
                }
            }
            try {
                withTimeout(2000) { opened.await() }
                assertEquals(bodies.indices.toList(), order)
                assertEquals(listOf(0,1), inspecting)
                assertEquals(4, requests.availablePermits)
                tasks.last().cancelAndJoin()
                assertSame(bodies.last(), reads.bytes(4))
            } finally { release.complete(Unit) }
            assertEquals(listOf(1,2,3,4), tasks.dropLast(1).awaitAll())
            assertFalse(4 in inspecting)
        } finally { reads.close() }
        assertTrue(bodies.all { it.single() == 0.toByte() })
        assertEquals(4, requests.availablePermits)
    }

    @Test fun invalidDashInitializationReleasesItsNetworkSlotAndRetainsWipeOwnership() = runBlocking<Unit> {
        val requests = Semaphore(1)
        val reads = DashInitializationReads(1, requests)
        val body = byteArrayOf(42)
        try {
            val failure = runCatching {
                reads.load<Unit>(0, read = { body }) {
                    assertEquals(1, requests.availablePermits)
                    throw IOException("invalid initialization")
                }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertSame(body, reads.bytes(0))
        } finally { reads.close() }
        assertEquals(0, body.single().toInt())
    }

    @Test fun independentDashInitializationOverlapsOtherManifestsAndRejectsInvalidInit() = runBlocking {
        val body = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="hevc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>""".toByteArray()
        for (live in listOf(false,true)) {
            val incomingInit = java.util.concurrent.CountDownLatch(1)
            val overlap = java.util.concurrent.CountDownLatch(1)
            val incomingManifest = java.util.concurrent.atomic.AtomicInteger()
            val media = java.util.concurrent.atomic.AtomicInteger()
            val factory = DataSource.Factory {
                val delegate = ByteArrayDataSource(body)
                object : DataSource by delegate {
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        when (spec.uri.lastPathSegment) {
                            "channel-1033.mpd" -> incomingManifest.incrementAndGet()
                            "channel-1004.mpd" -> {
                                check(incomingInit.await(5, java.util.concurrent.TimeUnit.SECONDS))
                                overlap.countDown()
                            }
                            "init.mp4" -> {
                                incomingInit.countDown()
                                check(overlap.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            }
                            else -> media.incrementAndGet()
                        }
                        return delegate.open(spec)
                    }
                }
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            val selected = feeds(".mpd").mapIndexed { i, feed ->
                if (i == 1) feed.copy(preferredHeight = 540) else feed
            }
            try {
                val snapshot = if (live) capture.captureNext("independent", selected)
                    else capture.captureAtPosition("independent", selected, 0)
                assertEquals(1, incomingManifest.get())
                assertEquals(0L, overlap.count)
                assertNotNull(snapshot.failure)
                assertEquals(0, snapshot.capturedFeeds)
                assertEquals(0, media.get())
            } finally { capture.reset() }
        }
    }

    @Test fun nativeCastPrerequisitesReachTheProgrammeAndIncomingCameraInTheFirstWave() = runBlocking<Unit> {
        val dash = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="hevc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>""".toByteArray()
        val hls = ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=960x540," +
            "CODECS=\"hvc1.1.6.L93.B0\"\nvideo.m3u8\n").toByteArray()
        val emptyHls = "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-ENDLIST\n".toByteArray()
        for (manifest in listOf("master.m3u8","manifest.mpd")) {
            for ((mode, mixed) in listOf("replay" to false, "positioned live" to true, "live edge" to true)) {
                val priority = setOf(0,1,2)
                val firstWave = java.util.concurrent.CountDownLatch(priority.size)
                val missed = java.util.concurrent.atomic.AtomicBoolean()
                val opened = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
                val selected = (0 until 5).map { lane ->
                    F1DashFeedCapture.Feed("lane-$lane","https://example.test/$lane/$manifest",
                        preferredHeight = 540.takeIf { mixed && lane == 2 })
                }
                val factory = DataSource.Factory {
                    ByteArrayDataSource { uri ->
                        val parts = uri.pathSegments
                        when (parts.last()) {
                            manifest -> {
                                val lane = parts.first().toInt()
                                if (opened.add(lane) && lane in priority) firstWave.countDown()
                                if (!firstWave.await(4, java.util.concurrent.TimeUnit.SECONDS)) {
                                    missed.set(true)
                                    throw IOException("Required lane was outside the first wave")
                                }
                                if (manifest.endsWith(".mpd")) dash else hls
                            }
                            "video.m3u8" -> emptyHls
                            else -> byteArrayOf(1, 2, 3, 4)
                        }
                    }
                }
                val capture = F1ArchiveFeedCapture("test","auth","entitled",dataSourceFactory = factory)
                try {
                    val group = "paired-prerequisites"
                    val snapshot = when (mode) {
                        "replay" -> capture.captureAtPosition(group, selected, 0L, prerequisiteLanes = priority)
                        "positioned live" -> capture.captureLiveAtPosition(group, selected, 0L, 0L, prerequisiteLanes = priority)
                        else -> capture.captureNext(group, selected, prerequisiteLanes = priority)
                    }
                    assertFalse("$manifest ($mode): ${snapshot.detail}",missed.get())
                    assertEquals("$manifest ($mode)",0L,firstWave.count)
                    assertEquals(0,snapshot.capturedFeeds)
                } finally {
                    capture.reset()
                }
            }
        }
    }

    @Test fun htmlResponseIsAnActionablePermanentFailure() = runBlocking {
        val snapshot = capture("<html>Access denied</html>").captureAtPosition("test-html", feeds(), 0)
        assertEquals(false, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("not a DASH manifest"))
    }

    @Test fun localProtectedEditsPrioritizeTheRetainedProgrammeAndActualIncomingLanes() = runBlocking<Unit> {
        val labels = (0..6).map { "lane-$it" }
        val installed = listOf("lane-0", "lane-1", "lane-2", "replaced-a", "replaced-b", "lane-5", "lane-6")
        val priority = app.grandvisor.CameraDemand.rollingEditPrerequisites(installed, labels, "lane-2")
        assertEquals(setOf(2, 3, 4), priority)
        assertTrue(app.grandvisor.CameraDemand.rollingEditPrerequisites(labels, labels, "lane-2").isEmpty())
        assertTrue(app.grandvisor.CameraDemand.rollingEditPrerequisites(installed, labels, "lane-3").isEmpty())

        val mpd = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT60S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="hevc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s" duration="2"/>
            </Representation></AdaptationSet></Period></MPD>""".encodeToByteArray()
        val hls = ("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000000,RESOLUTION=960x540," +
            "CODECS=\"hvc1.1.6.L93.B0\"\nvideo.m3u8\n").encodeToByteArray()
        val clock = app.grandvisor.cast.CastLiveProgrammeClock(1_700_000_000_000L, 0, 0)
        for (manifest in listOf("manifest.mpd", "master.m3u8")) for (mode in listOf("replay", "positioned live", "live edge")) {
            val firstWave = java.util.concurrent.CountDownLatch(priority.size)
            val opened = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
            val missed = java.util.concurrent.atomic.AtomicBoolean()
            val selected = labels.mapIndexed { lane, label ->
                F1DashFeedCapture.Feed(label, "https://example.test/$lane/$manifest",
                    preferredHeight = 540.takeIf { mode != "replay" && lane == 3 })
            }
            val factory = DataSource.Factory {
                ByteArrayDataSource { uri -> when (uri.lastPathSegment) {
                    manifest -> {
                        val lane = uri.pathSegments.first().toInt()
                        if (opened.add(lane) && lane in priority) firstWave.countDown()
                        if (!firstWave.await(4, java.util.concurrent.TimeUnit.SECONDS)) {
                            missed.set(true)
                            throw IOException("The actual camera lanes missed the first wave")
                        }
                        if (manifest.endsWith(".mpd")) mpd else hls
                    }
                    "video.m3u8" -> "#EXTM3U\n#EXT-X-TARGETDURATION:2\n#EXT-X-ENDLIST\n".encodeToByteArray()
                    else -> ByteArray(0)
                } }
            }
            val capture = F1ArchiveFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            try {
                val group = "local-prerequisites"
                val snapshot = when (mode) {
                    "replay" -> capture.captureAtPosition(group, selected, 0L, prerequisiteLanes = priority)
                    "positioned live" -> capture.captureLiveProgramme(group, selected, clock, 0L, prerequisiteLanes = priority)
                    else -> capture.captureNext(group, selected, prerequisiteLanes = priority)
                }
                assertFalse("$manifest mode $mode: ${snapshot.detail}", missed.get())
                assertEquals(0L, firstWave.count)
                assertEquals(0, snapshot.capturedFeeds)
            } finally { capture.reset() }
        }
    }

    @Test fun exactPublishedDynamicMediaCanOpenWhileInitIsPendingButCannotPublish() = runBlocking {
        assertMediaOverlapsInit(replay = false)
    }

    @Test fun finiteReplayAdoptsProbeAndOpensExplicitFragmentWhileInitIsPendingButCannotPublish() = runBlocking {
        assertMediaOverlapsInit(replay = true)
    }

    @Test fun finiteSuccessorOpensTheExactPublishedSegmentBeforeInitValidation() = runBlocking {
        assertMediaOverlapsInit(replay = true, successor = true)
    }

    @Test fun liveSuccessorOpensTheExactPublishedSegmentBeforeInitValidation() = runBlocking {
        assertMediaOverlapsInit(replay = false, successor = true)
    }

    @Test fun liveSuccessorLeavesMediaUnreadWhenTheOriginShiftsOrTheTailIsUnpublished() = runBlocking {
        for ((ageSeconds, originShiftMs) in listOf(60L to 1L, 3L to 0L, -30L to 0L)) {
            val start = java.time.Instant.now().minusSeconds(ageSeconds)
            val manifest = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic"
                availabilityStartTime="$start" minimumUpdatePeriod="PT1S" minBufferTime="PT1S">
                <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
                <Representation id="hevc" width="960" height="540" bandwidth="1000000">
                <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s">
                <SegmentTimeline><S t="0" d="2" r="5"/></SegmentTimeline>
                </SegmentTemplate></Representation></AdaptationSet></Period></MPD>""".toByteArray()
            val media = java.util.concurrent.atomic.AtomicInteger()
            val factory = DataSource.Factory {
                val source = ByteArrayDataSource(manifest)
                object : DataSource by source {
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        if (spec.uri.lastPathSegment.orEmpty().endsWith(".m4s")) media.incrementAndGet()
                        return source.open(spec)
                    }
                }
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            try {
                val snapshot = capture.capturePublishedSuccessor("live-boundary", feeds(".mpd"), 10_000,
                    10_000_000L, start.toEpochMilli() + originShiftMs)
                if (originShiftMs != 0L) assertTrue(snapshot.detail.orEmpty().contains("lost its live origin"))
                assertEquals(0, snapshot.capturedFeeds)
                assertEquals(0, media.get())
                assertNull(capture.publishedLiveSuccessorOriginMs)
            } finally { capture.reset() }
        }
    }

    @Test fun finiteSuccessorRejectsMissingExactBoundaryAndNonExplicitIndexBeforeMedia() = runBlocking {
        fun manifest(explicit: Boolean, peerStart: Int) = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"
            mediaPresentationDuration="PT12S" minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="hevc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s"${if (explicit) "" else " duration=\"2\""}>
            ${if (explicit) "<SegmentTimeline><S t=\"$peerStart\" d=\"2\" r=\"4\"/></SegmentTimeline>" else ""}
            </SegmentTemplate></Representation></AdaptationSet></Period></MPD>""".toByteArray()
        val invalid = java.nio.ByteBuffer.allocate(16).putInt(8).put("moof".toByteArray())
            .putInt(8).put("mdat".toByteArray()).array()
        for ((explicit, peerStart, boundaryUs) in listOf(
            Triple(true, 0, 4_000_001L), Triple(true, 1, 4_000_000L), Triple(false, 0, 4_000_000L),
        )) {
            val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val factory = DataSource.Factory {
                object : DataSource by ByteArrayDataSource(invalid) {
                    private lateinit var active: ByteArrayDataSource
                    override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                        val path = requireNotNull(spec.uri.lastPathSegment)
                        requests.add(path)
                        val response = when (path) {
                            "channel-1004.mpd" -> manifest(explicit, 0)
                            "channel-1033.mpd" -> manifest(explicit, peerStart)
                            else -> invalid
                        }
                        active = ByteArrayDataSource(response)
                        return active.open(spec)
                    }
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                        active.read(buffer, offset, length)
                    override fun getUri() = active.uri
                    override fun close() { if (::active.isInitialized) active.close() }
                }
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            try {
                val snapshot = capture.captureFiniteSuccessor("finite-boundary", feeds(".mpd"), 4_000, boundaryUs)
                assertEquals(0, snapshot.capturedFeeds)
                assertNotNull(snapshot.failure)
                assertTrue(requests.count { it.endsWith(".mpd") } in (if (explicit) 2..2 else 1..2))
                assertFalse(requests.any { it.endsWith(".m4s") })
                assertFalse(capture.finiteReplaySuccessorReady)
            } finally { capture.reset() }
        }
    }

    @Test fun joinedManifestReadsLeaveCapacityForAnIndependentLane() = runBlocking<Unit> {
        for (replay in listOf(false, true)) for (mixed in listOf(false, true)) {
            val independent = CompletableDeferred<Unit>()
            val pendingOffers = CompletableDeferred<RollingFeedPreparation?>()
            val requested = (1..5).map { lane ->
                F1DashFeedCapture.Feed("channel-$lane", "https://example.test/f$lane.mpd",
                    if (mixed && lane == 5) 720 else 540)
            }
            val factory = DataSource.Factory {
                independent.complete(Unit)
                ByteArrayDataSource(byteArrayOf(0))
            }
            val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory)
            val opened: PublishedFeedRead = { feed, _ ->
                if (feed == requested.last()) null else pendingOffers.await()
            }
            val job = async {
                if (replay) capture.captureAtPosition("join-replay", requested, 1000,
                    prerequisiteLanes = setOf(0, 1, 2), openedOffer = opened)
                else capture.captureNext("join-live", requested,
                    prerequisiteLanes = setOf(0, 1, 2), openedOffer = opened)
            }
            try {
                val didOpen = kotlinx.coroutines.withTimeoutOrNull(3000L) { independent.await(); true }
                if (didOpen != true) {
                    val status = if (job.isCompleted) job.await().detail else "capture still waiting"
                    fail("Independent manifest did not open (replay=$replay, mixed=$mixed): $status")
                }
                assertFalse(pendingOffers.isCompleted)
            } finally {
                job.cancelAndJoin()
                capture.reset()
            }
        }
    }

    @Test fun laneOwnedDashOffersAreConsumedBeforeInitAndMediaValidation() = runBlocking<Unit> {
        assertMediaOverlapsInit(replay = true, laneOwned = true)
    }

    private suspend fun assertMediaOverlapsInit(replay: Boolean, successor: Boolean = false, laneOwned: Boolean = false) {
        val start = java.time.Instant.now().minusSeconds(60)
        val presentation = if (replay) "type=\"static\" mediaPresentationDuration=\"PT12S\""
            else "type=\"dynamic\" availabilityStartTime=\"$start\" minimumUpdatePeriod=\"PT1S\""
        val manifest = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" $presentation minBufferTime="PT1S">
            <Period start="PT0S"><AdaptationSet mimeType="video/mp4" codecs="hvc1.1.6.L93.B0">
            <Representation id="hevc" width="960" height="540" bandwidth="1000000">
            <SegmentTemplate initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4s">
            <SegmentTimeline><S t="0" d="2" r="5"/></SegmentTimeline>
            </SegmentTemplate></Representation></AdaptationSet></Period></MPD>""".toByteArray()
        val initOpened = java.util.concurrent.CountDownLatch(1)
        val mediaOpened = java.util.concurrent.CountDownLatch(1)
        val manifestReads = java.util.concurrent.atomic.AtomicInteger()
        val body = java.nio.ByteBuffer.allocate(16).putInt(8).put("moof".toByteArray())
            .putInt(8).put("mdat".toByteArray()).array()
        val factory = DataSource.Factory {
            object : DataSource by ByteArrayDataSource(manifest) {
                private lateinit var active: ByteArrayDataSource
                override fun open(spec: androidx.media3.datasource.DataSpec): Long {
                    val bytes = when (requireNotNull(spec.uri.lastPathSegment)) {
                        "init.mp4" -> {
                            initOpened.countDown()
                            check(mediaOpened.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            body // Framed CMAF media deliberately cannot qualify as init.
                        }
                        "seg-6.m4s" -> {
                            check(initOpened.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            mediaOpened.countDown()
                            body
                        }
                        else -> {
                            manifestReads.incrementAndGet()
                            manifest
                        }
                    }
                    active = ByteArrayDataSource(bytes)
                    return active.open(spec)
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    active.read(buffer, offset, length)
                override fun getUri() = active.uri
                override fun getResponseHeaders() = mapOf("Cache-Control" to listOf("max-age=30"))
                override fun close() { if (::active.isInitialized) active.close() }
            }
        }
        val authority = RollingFeedAuthority("test", "auth", "entitled", factory) {
            app.grandvisor.DefaultNetworkEpochReducer.Snapshot(1, true, 1)
        }
        val capture = F1DashFeedCapture("test", "auth", "entitled", dataSourceFactory = factory,
            rollingAuthority = authority)
        val published = mutableListOf<RollingFeedPreparation>()
        val group = if (replay) "finite-explicit" else "dynamic"
        try {
            // More lanes than init workers. Media must not need an init
            // worker to finish before every rendition can align.
            val selected = (1..5).map { F1DashFeedCapture.Feed("channel-$it", "https://example.test/f$it.mpd") }
            if (replay && !successor)
                selected.forEach { published += requireNotNull(capture.preparePublishedFeed(it, replay = true)) }
            val opened: PublishedFeedRead? = if (laneOwned) {
                val byFeed = selected.zip(published).toMap()
                val claim: PublishedFeedRead = { feed, protocol ->
                    assertEquals(ManifestProtocol.DASH, protocol)
                    byFeed.getValue(feed)
                }
                claim
            } else null
            val snapshot = when {
                successor && replay -> capture.captureFiniteSuccessor(group, selected, 10_000, 10_000_000L)
                successor -> capture.capturePublishedSuccessor(group, selected, 10_000, 10_000_000L, start.toEpochMilli())
                laneOwned -> capture.captureAtPosition(group, selected, 10_000, openedOffer = opened)
                replay -> capture.captureAtPosition(group, selected, 10_000, published)
                else -> capture.captureNext(group, selected)
            }
            assertEquals(selected.size, manifestReads.get())
            assertEquals(0L, mediaOpened.count)
            assertNotNull(snapshot.detail, snapshot.failure)
            assertEquals(0, snapshot.capturedFeeds)
            assertNull(ProtectedHevcLiveComposition.latestOutputVersion(group))
        } finally {
            published.forEach { it.close() }
            capture.reset()
        }
    }

    @Test fun networkReadCanRetryWithoutLeakingItsSignedUrl() = runBlocking {
        val capture = F1DashFeedCapture("GrandVisor-test", "test-auth", "test-entitlement",
            dataSourceFactory = DataSource.Factory { throw IOException("https://example.test/?token=NEVER_LOG") })
        val snapshot = capture.captureAtPosition("test-network", feeds(), 0)
        assertEquals(true, snapshot.failure?.retryable)
        assertTrue(snapshot.detail.orEmpty().contains("network read failed"))
        assertFalse(snapshot.detail.orEmpty().contains("NEVER_LOG"))
    }
}
