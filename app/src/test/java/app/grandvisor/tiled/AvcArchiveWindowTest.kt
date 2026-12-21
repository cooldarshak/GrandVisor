package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import app.grandvisor.tiled.AvcArchiveWindow.Status
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AvcArchiveWindowTest {
    private fun media(second: Int = 2, number: Int = 1, tag: String = "",
                      clock: Boolean = true, map: Boolean = true, end: Boolean = true): HlsMediaPlaylist {
        val source = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:$number")
            if (map) appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
            if (clock) appendLine("#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:0${second}Z")
            appendLine(tag)
            repeat(3) { appendLine("#EXTINF:2,\n$it.m4s") }
            if (end) appendLine("#EXT-X-ENDLIST")
        }
        return HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/m.m3u8?token=secret"),
            source.byteInputStream()) as HlsMediaPlaylist
    }

    @Test fun programmeTimeAlignsDifferentSequencesAndIndexes() {
        val lists = listOf(media(), media(0, 10))
        val first = AvcArchiveWindow.locate(lists, 1_999_999)
        assertEquals(Status.ALIGNED, first.status)
        assertEquals(listOf("0.m4s", "1.m4s"), first.lanes.map { it.segment.url })
        assertFalse("secret" in first.summary())
        val next = AvcArchiveWindow.locate(lists, 2_000_000)
        assertEquals(listOf("1.m4s", "2.m4s"), next.lanes.map { it.segment.url })
        assertEquals(2_000_000L, next.startUs)
        assertEquals(4_000_000L, next.endUs)
        assertEquals(Status.OUTSIDE, AvcArchiveWindow.locate(lists, next.endUs).status)
        assertEquals(Status.INVALID, AvcArchiveWindow.locate(lists, Long.MAX_VALUE).status)
    }

    @Test fun rejectsUnprovenOrProtectedArchiveIntervalsBeforeReading() {
        val first = media()
        for ((other, expected) in listOf(
            null to Status.MISSING, media(clock=false) to Status.NO_CLOCK,
            media(map=false) to Status.NO_MAP, media(end=false) to Status.GROWING,
            media(1) to Status.MISALIGNED, media(tag="#EXT-X-GAP") to Status.GAP,
            media(tag="#EXT-X-DISCONTINUITY") to Status.DISCONTINUITY,
            media(tag="#EXT-X-KEY:METHOD=AES-128,URI=\"key\"") to Status.PROTECTED
        )) {
            val result = AvcArchiveWindow.locate(listOf(first, other), 0)
            assertEquals(expected, result.status)
            assertTrue(result.lanes.isEmpty())
        }
    }

    @Test fun transportWindowRequiresOptInAndExactProgrammeAlignment() {
        val first = media(map = false)
        val sameProgramme = media(0, 10, map = false)
        assertEquals(Status.NO_MAP, AvcArchiveWindow.locate(listOf(first, sameProgramme), 0).status)
        val aligned = AvcArchiveWindow.locate(listOf(first, sameProgramme), 0, allowTransportStream = true)
        assertEquals(Status.ALIGNED, aligned.status)
        assertTrue(aligned.transportStream)
        assertEquals(listOf("0.m4s", "1.m4s"), aligned.lanes.map { it.segment.url })
        assertEquals(Status.MISALIGNED,
            AvcArchiveWindow.locate(listOf(first, media(1, map = false)), 0, allowTransportStream = true).status)
        assertEquals(Status.MISALIGNED,
            AvcArchiveWindow.locate(listOf(first, media()), 0, allowTransportStream = true).status)
    }
}
