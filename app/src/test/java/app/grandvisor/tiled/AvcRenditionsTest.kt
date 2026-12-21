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
    private fun media(name: String, second: Int = 0): HlsMediaPlaylist {
        val source = """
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
        return HlsPlaylistParser().parse(Uri.parse(root+name),source.byteInputStream()) as HlsMediaPlaylist
    }
    private fun lane(id: Int, codec: String = "avc1.4D402A", fps: Int = 50): AvcRenditions {
        val source = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=960x540,FRAME-RATE=50,CODECS="avc1.4d401f"
            small
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1280x720,FRAME-RATE=50,CODECS="avc1.4d4020"
            medium
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=1920x1080,FRAME-RATE=$fps,CODECS="$codec"
            large
        """.trimIndent()
        val master = HlsPlaylistParser().parse(Uri.parse(root+"master"),source.byteInputStream()) as HlsMultivariantPlaylist
        return AvcRenditions(id,master,media("medium"),Size(1280,720,4000000),VideoQuality.P720,20000) { elapsed }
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

    @Test fun capacityAndClockChangesCannotReuseAnInvalidVariant() {
        val lane = lane(12)
        assertThrows(IllegalArgumentException::class.java) {
            lane.select(VideoQuality.P1080,lane.original) { error("Must reject before read") }
        }
        val max = AvcRenditions.envelopes(listOf(lane)).first().single()
        assertThrows(IllegalArgumentException::class.java) {
            lane.select(VideoQuality.P1080,max) { media("large",1) }
        }
        assertEquals(1080,lane.select(VideoQuality.P1080,max) { media("large") }.size!!.second)
        for (profile in listOf("avc1.64002a", "avc1.42e02a")) {
            assertEquals(1080,lane(1,profile).select(VideoQuality.P1080,max) { media("large") }.size!!.second)
        }
        for (bad in listOf(lane(42,"avc1.6e002a"),lane(42,"hvc1.1.6.L93.B0"),lane(42,fps=25))) {
            assertEquals(720,bad.select(VideoQuality.P1080,max) { error("Unusable variant") }.size!!.second)
        }
    }
}
