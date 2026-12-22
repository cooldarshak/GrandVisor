package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import app.grandvisor.VideoQuality
import app.grandvisor.tiled.AvcManifestBootstrap.Source
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AvcManifestBootstrapTest {
    private val sources = (8 downTo 1).map { id ->
        Source(id, "https://fixture.invalid/$id/master?token=hidden",
            if (id % 2 == 0) VideoQuality.P1080 else VideoQuality.P540)
    }

    private fun master(rate: String = ",FRAME-RATE=50") = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=960x540$rate,CODECS="avc1.4d401f"
        small
        #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080$rate,CODECS="avc1.64002A,mp4a.40.2"
        large
        #EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1920x1080$rate,CODECS="hvc1.1.6.L93.B0"
        hevc
    """.trimIndent()

    private val media = """
        #EXTM3U
        #EXT-X-VERSION:7
        #EXT-X-TARGETDURATION:3
        #EXT-X-MAP:URI="init.mp4"
        #EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z
        #EXTINF:2,
        0.m4s
        #EXTINF:2.0,
        1.m4s
        #EXT-X-ENDLIST
    """.trimIndent()

    private val reads = ConcurrentLinkedQueue<Uri>()
    private val outstanding = AtomicInteger()
    private val peak = AtomicInteger()

    private fun reader(cacheControl: String? = null, change: (String, String) -> String = { _, text -> text }) =
        CmafHttpReader(DataSource.Factory {
            object : DataSource {
                lateinit var address: Uri
                lateinit var bytes: ByteArray
                var cursor = 0
                override fun open(dataSpec: DataSpec): Long {
                    address = dataSpec.uri
                    reads.add(address)
                    val text = when (address.lastPathSegment) {
                        "master" -> master()
                        "large", "small", "small25" -> media
                        else -> error("Unexpected request")
                    }
                    bytes = change(requireNotNull(address.path), text).encodeToByteArray()
                    val count = outstanding.incrementAndGet()
                    peak.updateAndGet { maxOf(it, count) }
                    return bytes.size.toLong()
                }
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (cursor == bytes.size) return C.RESULT_END_OF_INPUT
                    val n = minOf(length, bytes.size - cursor)
                    bytes.copyInto(buffer, offset, cursor, cursor + n)
                    cursor += n
                    return n
                }
                override fun getUri() = address
                override fun getResponseHeaders(): Map<String, List<String>> =
                    cacheControl?.let { mapOf("Cache-Control" to listOf(it)) }.orEmpty()
                override fun addTransferListener(transferListener: TransferListener) = Unit
                override fun close() { outstanding.decrementAndGet() }
            }
        })

    @Test fun eightCamerasKeepOrderAndIndependentQualityWithoutAnyMediaRequests() {
        val lanes = runBlocking { AvcManifestBootstrap.load(sources, reader()) { true } }
        assertEquals(16, reads.size)
        assertTrue(peak.get() in 1..4)
        assertEquals(0, outstanding.get())
        lanes.forEachIndexed { i, lane ->
            val camera = sources[i].camera
            val large = camera % 2 == 0
            assertEquals(if (large) 1080 else 540, lane.size.height)
            assertEquals(if (large) 8000000 else 2000000, lane.size.rate)
            assertEquals(20000L, lane.cadenceUs)
            assertEquals("/$camera/" + if (large) "large" else "small", Uri.parse(lane.playlist.baseUri).path)
        }
        assertFalse(sources.toString().contains("hidden"))
    }

    @Test fun reportsMissingInitializationBeforeRequestingAnyVideoSegments() {
        val legacy = reader { _, text ->
            text.lineSequence().filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n") + "\n"
        }
        assertThrows(AvcManifestBootstrap.MissingVideoInitialization::class.java) {
            runBlocking { AvcManifestBootstrap.load(sources.take(2), legacy) { true } }
        }
        assertTrue(reads.all { it.lastPathSegment in setOf("master", "large", "small") })
        assertEquals(0, outstanding.get())
    }

    @Test fun transportOptInAllowsUniformClearPlaylistsAndRejectsMixedContainers() {
        val removeMap = { source: String ->
            source.lineSequence().filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n") + "\n"
        }
        val legacy = reader { _, text -> removeMap(text) }
        val lanes = runBlocking {
            AvcManifestBootstrap.load(sources.take(2), legacy, allowTransportStream = true) { true }
        }
        assertTrue(lanes.all { AvcManifestBootstrap.usesTransportStream(it.playlist) })
        val mixed = reader { path, text -> if (path.startsWith("/8/")) removeMap(text) else text }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { AvcManifestBootstrap.load(sources.take(2), mixed, allowTransportStream = true) { true } }
        }
        assertTrue(reads.all { it.lastPathSegment in setOf("master", "large", "small") })
        assertEquals(0, outstanding.get())
    }

    @Test fun legacyWindowsUseProgrammeTimeEvenWhenPlaylistOriginsDiffer() {
        val legacy = reader { path, text ->
            if (path.endsWith("/master")) text else {
                val mapless = text.lineSequence().filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n") + "\n"
                if (path.startsWith("/7/")) mapless.replace("00:00:00Z", "00:00:02Z") else mapless
            }
        }
        val lanes = runBlocking {
            AvcManifestBootstrap.load(sources.take(2), legacy, allowTransportStream = true) { true }
        }.map { it.playlist }
        assertEquals(AvcArchiveWindow.Status.OUTSIDE, AvcArchiveWindow.locate(lanes, 0, true).status)
        val common = AvcArchiveWindow.locate(lanes, 2_000_000L, true)
        assertEquals(AvcArchiveWindow.Status.ALIGNED, common.status)
        assertEquals(listOf("1.m4s", "0.m4s"), common.lanes.map { it.segment.url })
    }

    @Test fun bindActualProgrammeAcrossRenditionClockAndDurationChanges() {
        val input = sources.take(4)
        val legacy = reader { path, text ->
            val plain = text.lineSequence().filterNot { it.startsWith("#EXT-X-MAP:") }.joinToString("\n") + "\n"
            if (path == "/8/small") plain.replace("00:00:00Z", "00:00:00.931Z")
                .replace("#EXTINF:2.0,", "#EXTINF:1.98,") else plain
        }
        fun load(request: List<Source>) = runBlocking {
            AvcManifestBootstrap.load(request, legacy, allowTransportStream = true) { true }
        }
        val candidates = load(input)
        val playing = load(input.map { it.copy(quality = VideoQuality.P540) }).first().playlist
        val bound = AvcManifestBootstrap.bindProgramme(candidates, playing, input.first()) { true }
        assertEquals("ACTIVE_TRANSPORT", bound.reason)
        val tracker = AvcManifestBootstrap.bindProgramme(candidates, playing, input.first(),
            decodedSize = 1920 to 1080) { true }
        assertEquals("PRIMARY_CLOCK", tracker.reason)
        assertSame(candidates, tracker.lanes)
        val lanes = requireNotNull(bound.lanes)
        assertSame(playing, lanes.first().playlist)
        assertEquals(540, lanes.first().size.height)
        assertEquals(3_980_000L, lanes.first().playlist.durationUs)
        assertEquals(candidates.drop(1), lanes.drop(1))
        val window = AvcArchiveWindow.locate(lanes.map { it.playlist }, 500_000L, true)
        assertEquals(AvcArchiveWindow.Status.MISALIGNED, window.status)
        assertEquals(-931_000L, window.startDeltaUs)
        assertNull(AvcManifestBootstrap.bindProgramme(candidates.reversed(), playing, input.last()) { true }.lanes)
        assertEquals("EXACT", AvcManifestBootstrap.bindProgramme(candidates,
            candidates.first().playlist, input.first()) { true }.reason)
        assertThrows(IllegalStateException::class.java) {
            AvcManifestBootstrap.bindProgramme(candidates, playing, input.first()) { false }
        }
    }

    @Test fun reopeningSameFeedsReusesOnlyFreshNetworkAndAccountScopedPlaylists() {
        val reuse = FiniteArchiveMetadataReuse()
        val input = sources.take(2)
        val reader = reader(cacheControl = "max-age=30")
        val network = Any()
        val original = reuse.scope("agent", "account", "subscription")
        fun open(scope: FiniteArchiveMetadataReuse.Scope, identity: Any) = runBlocking {
            AvcManifestBootstrap.load(input, reader, finiteReuse = scope, networkScope = { identity }) { true }
        }
        open(original, network)
        assertEquals(4, reads.size)
        open(original, network)
        assertEquals(4, reads.size)
        open(original, Any())
        assertEquals(8, reads.size)
        open(reuse.scope("agent", "other-account", "subscription"), network)
        assertEquals(12, reads.size)
    }

    @Test fun pickerWarmsExplicitRenditionButLeavesAutoForTheFinalViewport() {
        val scope = FiniteArchiveMetadataReuse().scope("agent", "account", "subscription")
        val network = Any()
        val reader = reader(cacheControl = "max-age=30")
        val manual = sources.first()
        val auto = sources[1].copy(quality = VideoQuality.AUTO, viewportWidth = 400, viewportHeight = 225)
        val request = { network }
        runBlocking {
            AvcManifestBootstrap.warm(manual, reader, scope, request) { true }
            AvcManifestBootstrap.warm(auto, reader, scope, request) { true }
            assertEquals(listOf("/8/master", "/8/large", "/7/master"), reads.map { it.path })
            AvcManifestBootstrap.load(listOf(manual, auto), reader,
                finiteReuse = scope, networkScope = request) { true }
        }
        assertEquals(listOf("/8/master", "/8/large", "/7/master", "/7/small"), reads.map { it.path })
    }

    @Test fun pickerWarmsAutoOnlyWhenTheOfferDeterminesItsRendition() {
        val scope = FiniteArchiveMetadataReuse().scope("agent", "account", "subscription")
        val network = Any()
        val single = master().lineSequence().take(3).joinToString("\n")
        val reader = reader(cacheControl = "max-age=30") { path, text ->
            if (path.endsWith("/master")) single else text
        }
        val source = sources.first().copy(quality = VideoQuality.AUTO)
        runBlocking {
            assertNull(AvcManifestBootstrap.warm(source, reader, scope, { network }, cadenceUs = 40_000) { true })
            assertEquals(listOf("/8/master"), reads.map { it.path })
            val warm = requireNotNull(AvcManifestBootstrap.warm(source, reader, scope, { network }, cadenceUs = 20_000) { true })
            assertEquals(540, warm.size.height)
        }
        assertEquals(listOf("/8/master", "/8/small"), reads.map { it.path })
        assertEquals(0, outstanding.get())
    }

    @Test fun noStorePlaylistsAreReadAgain() {
        val scope = FiniteArchiveMetadataReuse().scope("agent", "account", "subscription")
        val network = Any()
        val reader = reader(cacheControl = "no-store, max-age=30")
        repeat(2) {
            runBlocking {
                AvcManifestBootstrap.load(sources.take(2), reader, finiteReuse = scope,
                    networkScope = { network }) { true }
            }
        }
        assertEquals(8, reads.size)
    }

    @Test fun autoFollowsRenderedTileWithoutLimitingManualQuality() {
        val input = listOf(
            sources[0].copy(quality = VideoQuality.AUTO, viewportWidth = 400, viewportHeight = 225),
            sources[1].copy(quality = VideoQuality.AUTO, viewportWidth = 1500, viewportHeight = 900),
            sources[2].copy(quality = VideoQuality.P1080, viewportWidth = 400, viewportHeight = 225))
        val lanes = runBlocking { AvcManifestBootstrap.load(input, reader()) { true } }
        assertEquals(listOf(540, 1080, 1080), lanes.map { it.size.height })
    }

    @Test fun undeclaredRateStaysUnknownAndConflictingRatesDecline() {
        val input = sources.take(2)
        val mixed = reader { path, text -> when (path) {
            "/8/master" -> master(",FRAME-RATE=25")
            "/7/master" -> master("")
            else -> text
        } }
        val lanes = runBlocking { AvcManifestBootstrap.load(input, mixed) { true } }
        assertEquals(listOf(40000L, 0L), lanes.map { it.cadenceUs })
        val conflict = reader { path, text -> if (path == "/8/master") master(",FRAME-RATE=25") else text }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { AvcManifestBootstrap.load(input, conflict) { true } }
        }
    }

    @Test fun resolvesConflictingLaddersAtTheProgrammeRateWithinEachQualityLimit() {
        val input = sources.take(2)
        val matching = reader { path, text -> when (path) {
            "/8/master" -> master(",FRAME-RATE=25")
            "/7/master" -> master() + "\n" +
                "#EXT-X-STREAM-INF:BANDWIDTH=1600000,RESOLUTION=854x480,FRAME-RATE=25,CODECS=\"avc1.4d401f\"\nsmall25"
            else -> text
        } }
        val lanes = runBlocking { AvcManifestBootstrap.load(input, matching) { true } }
        assertEquals(listOf(40_000L, 40_000L), lanes.map { it.cadenceUs })
        assertEquals(listOf(1080, 480), lanes.map { it.size.height })
        assertEquals(1, reads.count { it.path == "/7/small25" })
        assertEquals(0, outstanding.get())
    }

    @Test fun fullSingleDecoderSelectionLoadsAllManifestsInOrder() {
        val limit = app.grandvisor.AppState.MAX_SINGLE_DECODER_FEEDS
        val input = List(limit) { i -> Source(i, "https://fixture.invalid/$i/master", VideoQuality.P540) }
        val lanes = runBlocking { AvcManifestBootstrap.load(input, reader()) { true } }
        assertEquals(input.map { "/${it.camera}/small" }, lanes.map { Uri.parse(it.playlist.baseUri).path })
        assertEquals(0, outstanding.get())
    }

    @Test fun archiveRenditionsUseSourceCadence() {
        for ((fps, period) in listOf(23.976f to 41_708L, 24f to 41_667L, 29.97f to 33_367L,
            30f to 33_333L, 48f to 20_833L, 59.94f to 16_683L, 60f to 16_667L)) {
            val fixture = reader { path, text ->
                if (path.endsWith("/master")) master(",FRAME-RATE=$fps") else text
            }
            val lanes = runBlocking { AvcManifestBootstrap.load(sources.take(2), fixture) { true } }
            assertEquals(listOf(period, period), lanes.map { it.cadenceUs })
        }
    }

    @Test fun distinguishesUnsupportedRatesFromMissingVideoAndPrefersCompatibleAlternatives() {
        val input = sources.take(2)
        for (hasAvc in listOf(true, false)) {
            val fixture = reader { _, _ ->
                val video = master(",FRAME-RATE=240")
                if (hasAvc) video else video.replace("avc1", "hvc1")
            }
            val failure = assertThrows(AvcManifestBootstrap.NoRendition::class.java) {
                runBlocking { AvcManifestBootstrap.load(input, fixture) { true } }
            }
            assertEquals(if (hasAvc) listOf(240f) else emptyList<Float>(), failure.unsupportedRates)
            assertEquals(3, failure.offers)
            assertFalse(failure.toString().contains("token"))
        }
        val mixed = reader { path, text ->
            if (path.endsWith("/master")) master().replace("1080,FRAME-RATE=50", "1080,FRAME-RATE=240") else text
        }
        val lanes = runBlocking { AvcManifestBootstrap.load(input, mixed) { true } }
        assertEquals(listOf(540, 540), lanes.map { it.size.height })
    }

    @Test fun rejectsUnsafeOrIncompleteReplayEvenIfFirstSegmentMatches() {
        val bad = listOf(
            media.replace("#EXT-X-ENDLIST", ""),
            media.replace("00:00:00Z", "00:00:01Z"),
            media.replace("2.0,", "1.5,"),
            media.replace("1.m4s", "http://fixture.invalid/1.m4s"),
            media.replace("1.m4s", "#EXT-X-GAP\n1.m4s"),
            media.replace("#EXTINF:2.0", "#EXT-X-DISCONTINUITY\n#EXTINF:2.0"),
            media.replace("#EXTINF:2.0", "#EXT-X-KEY:METHOD=AES-128,URI=\"secret\"\n#EXTINF:2.0")
        )
        for (candidate in bad) {
            val input = reader { path, text -> if (path == "/7/small") candidate else text }
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { AvcManifestBootstrap.load(sources.take(2), input) { true } }
            }
            assertEquals(0, outstanding.get())
        }
    }

    @Test fun invalidOwnersOrStaleSelectionSendNoRequests() {
        val first = sources.first()
        for (invalid in listOf(listOf(first), sources + first, listOf(first, first.copy(camera = 0)),
            listOf(first, sources[1].copy(camera = first.camera)),
            listOf(first, sources[1].copy(url = "https://token@fixture.invalid/master")),
            listOf(first, sources[1].copy(url = "http://fixture.invalid/master")))) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { AvcManifestBootstrap.load(invalid, reader()) { true } }
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { AvcManifestBootstrap.load(sources, reader()) { false } }
        }
        assertTrue(reads.isEmpty())
    }
}
