package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class FiniteHlsTimelineTest {
    private val media = """
        #EXTM3U
        #EXT-X-TARGETDURATION:6
        #EXT-X-MEDIA-SEQUENCE:1
        #EXT-X-PROGRAM-DATE-TIME:2026-11-29T16:00:00Z
        #EXT-X-MAP:URI="init.mp4"
        #EXTINF:5.760,
        1.m4s
        #EXTINF:5.760,
        2.m4s
        #EXT-X-ENDLIST
    """.trimIndent()

    private fun playlist(name: String, body: String = media): HlsMediaPlaylist =
        HlsPlaylistParser().parse(Uri.parse("https://example.test/$name.m3u8"), body.byteInputStream()) as HlsMediaPlaylist

    @Test fun sharesOnlyTheVerifiedTimelineAcrossDifferentRenditions() {
        val programme = playlist("programme")
        val onboard = playlist("onboard", media.replace("init.mp4", "other-init.mp4").replace("1.m4s", "onboard-1.m4s"))
        assertTrue(FiniteHlsTimeline.canShareIndexes(programme, listOf(programme, onboard)))
    }

    @Test fun refusesInexactTimelineWithSameCountAndDuration() {
        val programme = playlist("programme")
        val differentTiming = media.replace("#EXTINF:5.760,\n1", "#EXTINF:5.600,\n1")
            .replace("#EXTINF:5.760,\n2", "#EXTINF:5.920,\n2")
        val alternatives = listOf(
            differentTiming,
            media.replace("16:00:00", "16:00:01"),
            media.replace("SEQUENCE:1", "SEQUENCE:2"),
            media.replace("2.m4s", "#EXT-X-DISCONTINUITY\n2.m4s"),
            media.replace("2.m4s", "#EXT-X-GAP\n2.m4s"),
            media.replace("#EXT-X-ENDLIST", ""),
        )
        alternatives.forEach { alternate ->
            assertFalse(alternate, FiniteHlsTimeline.canShareIndexes(programme, listOf(programme, playlist("onboard", alternate))))
        }
    }
}
