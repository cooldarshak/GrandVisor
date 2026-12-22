package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.tiled.FiniteArchiveMetadataReuse.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PickerSupplyTest {
    @Test fun eachPrerequisiteMustAlreadyExistUnderTheExactOwnerAndRange() {
        var now = 10L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
        val scope = cache.scope("ua", "session", "entitlement")
        val url = "https://fixture.invalid/master"
        fun parse(location: String, body: String) =
            HlsPlaylistParser().parse(Uri.parse(location), body.trimIndent().byteInputStream())
        val master = parse(url, """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=960x540,CODECS="hvc1.1.6.L93.B0"
            variant
        """) as HlsMultivariantPlaylist
        val variant = master.variants.single().url.toString()
        val playlist = parse(variant, """
            #EXTM3U
            #EXT-X-TARGETDURATION:2
            #EXT-X-MAP:URI="init"
            #EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z
            #EXTINF:2,
            #EXT-X-BYTERANGE:3@4
            segment
            #EXT-X-ENDLIST
        """) as HlsMediaPlaylist
        fun state(net: String = "wifi", time: Long = System.nanoTime(), height: Int = 540) =
            scope.pickerSupply(mapOf("camera" to (url to height)), net, time, playlist.startTimeUs, 2_000_000, null)?.single()
        assertEquals(Supply.MASTER, state())
        assertTrue(scope.rememberPlaylist(PlaylistKey(url,null), master, 1000, rawScope="wifi"))
        assertEquals(Supply.UNKNOWN, state(height = 1080))
        assertEquals(Supply.PLAYLIST, state())
        assertTrue(scope.rememberPlaylist(PlaylistKey(variant,master), playlist, 1000, rawScope="wifi"))
        assertEquals(Supply.INIT, state())
        val init = InitKey("https://fixture.invalid/init", 0, -1)
        assertTrue(scope.rememberInit(init, byteArrayOf(1), 1000, networkScope="wifi"))
        val key = FragmentKey("https://fixture.invalid/segment", 4, 3,
            requireNotNull(scope.scopedInitDigest(init, "wifi")), 0, 2_000_000, 0)
        fun store(offset: Long) = scope.rememberReplayFragment(key.copy(offset = offset),
            byteArrayOf(1,2,3), 100, 1000, scope.fragmentTicket()!!, "wifi", false)
        assertTrue(store(5))
        assertEquals(Supply.VIDEO, state())
        val before = System.nanoTime()
        assertTrue(store(4))
        assertEquals(Supply.VIDEO, state(time = before))
        assertEquals(Supply.RESIDENT, state())
        assertEquals(Supply.MASTER, state("mobile"))
        now += 101L
        assertEquals(Supply.VIDEO, state())
        cache.clear()
        assertNull(state())
    }
}
