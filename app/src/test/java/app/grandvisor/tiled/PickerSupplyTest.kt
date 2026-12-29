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
    @Test fun sharedOnboardUsesExactRungAndKeepsOnlyFreshBytesAcrossAnInterveningEdit() {
        var now = 10L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { now }
        val scope = cache.scope("ua","account","entitlement")
        val url = "https://fixture.invalid/master"
        fun parse(location:String, text:String) =
            HlsPlaylistParser().parse(Uri.parse(location),text.trimIndent().byteInputStream())
        val master = parse(url, """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,RESOLUTION=1920x1080,CODECS="hvc1.1.6.L93.B0"
            high
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=960x540,CODECS="hvc1.1.6.L93.B0"
            normal
            #EXT-X-STREAM-INF:BANDWIDTH=300000,RESOLUTION=480x270,CODECS="hvc1.1.6.L93.B0"
            small
        """) as HlsMultivariantPlaylist
        val variant = master.variants.single { it.format.height == 540 }.url.toString()
        val playlist = parse(variant, """
            #EXTM3U
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init"
            #EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:00Z
            #EXTINF:5.760,
            #EXT-X-BYTERANGE:3@4
            segment
            #EXT-X-ENDLIST
        """) as HlsMediaPlaylist
        val init = InitKey("https://fixture.invalid/init",0,-1)
        assertTrue(scope.rememberPlaylist(PlaylistKey(url,null),master,20_000,rawScope="wifi"))
        assertTrue(scope.rememberPlaylist(PlaylistKey(variant,master),playlist,20_000,rawScope="wifi"))
        assertTrue(scope.rememberInit(init,byteArrayOf(1),20_000,networkScope="wifi"))
        val ticket = scope.fragmentTicket()!!
        val key = FragmentKey("https://fixture.invalid/segment",4,3,
            requireNotNull(scope.scopedInitDigest(init,"wifi")),0,5_760_000,0)
        fun supply(small:Boolean=true, net:String="wifi", start:Long=playlist.startTimeUs,
                   before:Long=System.nanoTime(), hold:Long=0, ceiling:Int=1080) =
            scope.preparedCamera("camera",url,ceiling,small,net,start,5_760_000,before,hold)
        assertEquals(Supply.VIDEO,supply()?.state)
        val before = System.nanoTime()
        fun store(input:FragmentKey) = scope.rememberReplayFragment(input,byteArrayOf(1,2,3),
            5_500,3,ticket,"wifi",true,early=EarlyInput(ticket,3))
        assertTrue(store(key))
        assertEquals(Supply.VIDEO,supply(before=before)?.state)
        assertNull(supply(net="cellular"))
        assertEquals(Supply.PLAYLIST,supply(small=false)?.state)
        assertEquals(Supply.UNKNOWN,supply(start=playlist.startTimeUs+5_760_000)?.state)
        assertEquals(540,supply()?.height)
        assertEquals(540,supply(ceiling=540)?.height)
        assertEquals(1080,supply(small=false)?.height)
        assertEquals(270,supply(ceiling=270)?.height)
        assertEquals(Supply.PLAYLIST,supply(ceiling=270)?.state)
        assertEquals(Supply.RESIDENT,supply(hold=6_000L)?.state)
        now += 4_900L
        assertFalse(store(key.copy(uri = "https://fixture.invalid/other")))
        assertEquals(Supply.RESIDENT,supply()?.state)
        now += 601L
        assertEquals(Supply.VIDEO,supply()?.state)
        cache.clear()
        assertNull(supply())
    }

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
