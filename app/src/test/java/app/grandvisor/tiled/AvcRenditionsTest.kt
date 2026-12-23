package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.VideoQuality
import app.grandvisor.tiled.AvcRenditions.Size
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AvcRenditionsTest {
    private var elapsed = 0L
    private val root = "https://fixture.invalid/"
    private fun mediaText(second: Int = 0) = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-TARGETDURATION:2
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:0${second}Z
            #EXTINF:2,
            0.m4s
            #EXTINF:2,
            1.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
    private fun media(name: String, second: Int = 0, edit: (String) -> String = { it }): HlsMediaPlaylist {
        return HlsPlaylistParser().parse(Uri.parse(root+name),edit(mediaText(second)).byteInputStream()) as HlsMediaPlaylist
    }
    private fun lane(id: Int, codec: String = "avc1.4D402A", fps: Int = 50, group: String = "",
                     cache: FiniteArchiveMetadataReuse.Scope? = null, network: () -> Any? = { null }): AvcRenditions {
        val source = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=960x540,FRAME-RATE=50,CODECS="avc1.4d401f"
            small
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1280x720,FRAME-RATE=50,CODECS="avc1.4d4020"
            medium
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,FRAME-RATE=$fps,CODECS="$codec"$group
            large
        """.trimIndent()
        val master = HlsPlaylistParser().parse(Uri.parse(root+"master"),source.byteInputStream()) as HlsMultivariantPlaylist
        return AvcRenditions(id,master,media("medium"),Size(1280,720,4000000),VideoQuality.P720,20000,
            cache, network) { elapsed }
    }

    @Test fun qualityChangesPreserveCameraAndTimelineAtTheNextSegment() {
        val lanes = listOf(lane(8),lane(15))
        val limits = AvcRenditions.envelopes(lanes)
        assertEquals(listOf(1080,1080), limits.first().map { it.height })
        assertEquals(listOf(720,720), limits.last().map { it.height })
        var reads = 0
        fun select(a: VideoQuality, b: VideoQuality) = listOf(a,b).mapIndexed { i, quality ->
            lanes[i].select(quality,limits.first()[i], { 100L }) { uri ->
                reads++
                media(requireNotNull(uri.lastPathSegment))
            }
        }
        val initial = select(VideoQuality.P720,VideoQuality.P720)
        val mixed = select(VideoQuality.P1080,VideoQuality.P540)
        assertEquals(listOf(8,15),mixed.map { it.camera })
        assertEquals(listOf(1080,540), mixed.map { it.size!!.second })
        assertEquals(AvcArchiveWindow.Status.ALIGNED,AvcArchiveWindow.locate(mixed.map { it.playlist },2000000).status)
        assertEquals(mixed,select(VideoQuality.P1080,VideoQuality.P540))
        assertEquals(initial,select(VideoQuality.P720,VideoQuality.P720))
        assertEquals(2,reads)
        assertEquals(listOf(1080,1080),select(VideoQuality.P1080,VideoQuality.P1080).map { it.size!!.second })
    }

    @Test fun expirationDoesNotSlideAndNoStoreCannotResurrectAPlaylist() {
        val lane = lane(1)
        val limit = AvcRenditions.envelopes(listOf(lane)).first().single()
        fun read(deadline: Long) = lane.select(VideoQuality.P1080, limit, { deadline }) { media("large") }
        val initial = read(100L)
        elapsed = 99
        assertSame(initial, read(500L))
        elapsed = 100
        val refreshed = read(0L)
        assertNotSame(initial, refreshed)
        assertNotSame(refreshed, read(0L))
    }

    @Test fun mixedEnvelopeKeepsHigherUpgradeCapacityOnTheLargerWindow() {
        val candidates = AvcRenditions.envelopes(listOf(lane(8), lane(15)), priority = listOf(1, 0))
            .map { envelope -> envelope.map { it.height } }.toList()
        assertEquals(listOf(listOf(1080, 1080), listOf(720, 1080), listOf(720, 720)), candidates)
    }

    @Test fun activeAutoFollowsTheViewportWithoutOverridingManualQuality() {
        val lane = lane(8)
        val limit = AvcRenditions.envelopes(listOf(lane)).first().single()
        val reader = CmafHttpReader(androidx.media3.datasource.DataSource.Factory {
            androidx.media3.datasource.ByteArrayDataSource(mediaText().encodeToByteArray())
        })
        fun apply(quality: VideoQuality, width: Int, height: Int): AvcHlsSegments.Choice {
            val plan = lane.plan(quality, limit, reader, { true }, width, height) { true }
            val change = checkNotNull(plan.change)
            return change.prepare { true }.also { change.commit() }
        }
        assertTrue(lane.sameAutoTarget(limit, 480, 270, 640, 360))
        assertFalse(lane.sameAutoTarget(limit, 480, 270, 1920, 1080))
        assertEquals(540, apply(VideoQuality.AUTO, 480, 270).size?.second)
        assertEquals(1080, apply(VideoQuality.AUTO, 1920, 1080).size?.second)
        assertEquals(720, apply(VideoQuality.P720, 1920, 1080).size?.second)
    }

    @Test fun repeatedQualityChangesReuseOnlyFreshScopedPlaylists() {
        for ((directive, expectedReads) in listOf("max-age=30" to 2, "no-store" to 3)) {
            val cache = FiniteArchiveMetadataReuse().scope("agent", "account", "plan")
            val network = Any()
            val lane = lane(8, cache = cache, network = { network })
            val limit = AvcRenditions.envelopes(listOf(lane)).first().single()
            var reads = 0
            val reader = CmafHttpReader(androidx.media3.datasource.DataSource.Factory {
                val source = androidx.media3.datasource.ByteArrayDataSource(mediaText().encodeToByteArray())
                object : androidx.media3.datasource.DataSource by source {
                    override fun open(dataSpec: androidx.media3.datasource.DataSpec): Long {
                        reads++
                        return source.open(dataSpec)
                    }
                    override fun getResponseHeaders() = mapOf("Cache-Control" to listOf(directive))
                }
            })
            for ((quality, height) in listOf(VideoQuality.P1080 to 1080, VideoQuality.P540 to 540, VideoQuality.P1080 to 1080)) {
                val change = checkNotNull(lane.plan(quality, limit, reader, { true }) { true }.change)
                assertEquals(height, change.prepare { true }.size?.second)
                assertTrue(change.current())
                change.commit()
            }
            assertEquals(expectedReads, reads)
        }
    }

    @Test fun capacityAndClockChangesCannotReuseAnInvalidVariant() {
        val lane = lane(12)
        val initial = lane.select(VideoQuality.P720, lane.original) { failRead() }
        assertSame(initial, lane.select(VideoQuality.P1080, lane.original) { failRead() })
        assertSame(initial, lane.select(VideoQuality.P270, lane.original) { failRead() })
        val max = AvcRenditions.envelopes(listOf(lane)).first().single()
        assertSame(initial, lane.select(VideoQuality.P1080, max) { media("large", 1) })
        assertSame(initial, lane.select(VideoQuality.P1080, max) { failRead() })
        elapsed += 5_000
        assertEquals(1080,lane.select(VideoQuality.P1080,max) { media("large") }.size!!.second)
        for (profile in listOf("avc1.64002a", "avc1.42e02a")) {
            assertEquals(1080,lane(1,profile).select(VideoQuality.P1080,max) { media("large") }.size!!.second)
        }
        for (bad in listOf(lane(42,"avc1.6e002a"),lane(42,"hvc1.1.6.L93.B0"),lane(42,fps=25),
            lane(42, "avc1.64002a,hvc1.1.6.L93.B0"), lane(42, group = ",AUDIO=\"commentary\""))) {
            assertEquals(720,bad.select(VideoQuality.P1080,max) { failRead() }.size!!.second)
        }
    }

    private fun failRead(): Nothing = throw AssertionError("Unexpected optional request")

    @Test fun bandwidthLimitSelectsBestFittingRungBeforeRequestingBytes() {
        val lane = lane(12)
        val full = Size(1920, 1080, 8_000_000)
        lane.select(VideoQuality.P540, full, { 20_000L }) { media("small") }
        val result = lane.select(VideoQuality.P1080, full.copy(rate = 7_999_999)) { failRead() }
        assertEquals(1280 to 720, result.size)
    }

    @Test fun failedOptionalUpgradeKeepsFreshSelectionAndRetriesAfterCooldown() {
        val lane = lane(12)
        val limit = Size(1920, 1080, 8_000_000)
        val small = lane.select(VideoQuality.P540, limit, { 15_000L }) { media("small") }
        assertSame(small, lane.select(VideoQuality.P1080, limit) { throw java.net.SocketTimeoutException() })
        elapsed = 4_999
        assertSame(small, lane.select(VideoQuality.P1080, limit) { failRead() })
        elapsed++
        val upgraded = lane.select(VideoQuality.P1080, limit) { media("large") }
        assertEquals(1920 to 1080, upgraded.size)
    }

    @Test fun staleOrNoStorePlaylistDoesNotBecomeAnIncumbentOnFailure() {
        for (expiry in listOf(0L, 100L)) {
            elapsed = 0
            val lane = lane(12)
            val limit = Size(1920, 1080, 8_000_000)
            lane.select(VideoQuality.P540, limit, { expiry }) { media("small") }
            elapsed = 100
            val result = lane.select(VideoQuality.P1080, limit) { throw java.io.IOException() }
            assertEquals(1280 to 720, result.size)
        }
    }

    @Test fun unsafeOrRetimedSegmentsNeverReplaceTheIncumbent() {
        val invalid = listOf(
            media("other"),
            media("large") { it.replaceFirst("EXTINF:2", "EXTINF:1").replace("EXTINF:2", "EXTINF:3") },
            media("large") { it.replace("1.m4s", "#EXT-X-GAP\n1.m4s") },
            media("large") { it.replace("init.mp4", "http://fixture.invalid/init.mp4") },
            media("large") { it.replace("1.m4s", "#EXT-X-KEY:METHOD=AES-128,URI=\"key\"\n1.m4s") }
        )
        for (bad in invalid) {
            val lane = lane(12)
            val limit = Size(1920, 1080, 8_000_000)
            val small = lane.select(VideoQuality.P540, limit, { 15_000L }) { media("small") }
            assertSame(small, lane.select(VideoQuality.P1080, limit) { bad })
        }
    }

    @Test fun permanentReadFailureDoesNotScheduleRepeatedRequests() {
        val lane = lane(12)
        val limit = Size(1920, 1080, 8_000_000)
        val original = lane.select(VideoQuality.P1080, limit) { throw PermanentCaptureException("refused") }
        elapsed = 60_000
        assertSame(original, lane.select(VideoQuality.P1080, limit) { failRead() })
    }

    @Test fun cancellationAndOwnerLossCannotReturnAnIncumbent() {
        val lane = lane(12)
        val limit = Size(1920, 1080, 8_000_000)
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            lane.select(VideoQuality.P1080, limit) { throw java.util.concurrent.CancellationException() }
        }
        assertThrows(java.io.InterruptedIOException::class.java) {
            lane.select(VideoQuality.P1080, limit) { throw java.io.InterruptedIOException() }
        }
        var active = true
        assertThrows(IllegalStateException::class.java) {
            lane.select(VideoQuality.P1080, limit, active = { active }) {
                active = false
                media("large")
            }
        }
    }
}
