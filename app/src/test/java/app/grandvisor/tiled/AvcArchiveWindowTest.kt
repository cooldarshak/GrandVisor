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
    @Test fun transportClockChecksConsecutiveSegmentAnchorsAndCounterWrap() {
        val wrapUs = (1L shl 33) * 1_000_000L / 90_000L
        assertTrue(AvcArchiveWindow.continuesTransportClock(0L, 0L, 41_708L, 41_700L))
        assertFalse(AvcArchiveWindow.continuesTransportClock(0L, 0L, 41_708L, 41_750L))
        assertTrue(AvcArchiveWindow.continuesTransportClock(0L, 3_600_000L, 1_000_000L, 4_600_000L))
        assertTrue(AvcArchiveWindow.continuesTransportClock(0L, wrapUs - 500_000L, 1_000_000L, 500_001L))
        assertFalse(AvcArchiveWindow.continuesTransportClock(0L, 3_600_000L, 1_000_000L, 4_640_000L))
        assertFalse(AvcArchiveWindow.continuesTransportClock(1_000_000L, 3_600_000L, 0L, 4_600_000L))
    }

    private fun media(second: Int = 2, number: Int = 1, tag: String = "",
                      clock: Boolean = true, map: Boolean = true, end: Boolean = true,
                      durations: List<String> = listOf("2", "2", "2")): HlsMediaPlaylist {
        val source = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:7")
            appendLine("#EXT-X-TARGETDURATION:2")
            appendLine("#EXT-X-MEDIA-SEQUENCE:$number")
            if (map) appendLine("#EXT-X-MAP:URI=\"init.mp4\"")
            if (clock) appendLine("#EXT-X-PROGRAM-DATE-TIME:2025-01-01T00:00:0${second}Z")
            appendLine(tag)
            durations.forEachIndexed { index, duration -> appendLine("#EXTINF:$duration,\n$index.m4s") }
            if (end) appendLine("#EXT-X-ENDLIST")
        }
        return HlsPlaylistParser().parse(Uri.parse("https://fixture.invalid/m.m3u8?token=secret"),
            source.byteInputStream()) as HlsMediaPlaylist
    }

    @Test fun phaseSearchSkipsSeveralShortCutsBeforeLoadingTheFirstParent() {
        val cameras = listOf("2", "1.834", "1.962", "1.965").map {
            media(map = false, durations = listOf(it, "2", "2", "2"))
        }
        assertEquals(2_000_000L, AvcArchiveWindow.phasedStart(cameras, 1_780_000, 4_000_000, 350_000))
        assertNull(AvcArchiveWindow.phasedStart(cameras, 1_780_000, 2_000_000, 350_000))
        assertNull(AvcArchiveWindow.phasedStart(cameras, 6_100_000, 8_000_000, 350_000))
        assertNull(AvcArchiveWindow.phasedStart(cameras + media(map = false, clock = false), 0, 4_000_000, 350_000))
    }

    @Test fun phasedReplayStartWaitsForCompleteParentsOnBothSidesOfProgrammeOrigin() {
        val cameras = listOf(media(map = false), media(1, map = false), media(3, map = false))
        assertEquals(1_000_000L, AvcArchiveWindow.phasedStart(cameras, 0, 4_000_000, 350_000))
    }

    @Test fun retriesAtNextCommonTransportWindowOnlyWithRunwayAndCompatibleSuccessor() {
        val programme = media(map = false)
        val onboard = media(map = false, durations = listOf("0.5", "1.5", "2", "2"))
        val lanes = listOf(programme, onboard)
        assertEquals(Status.MISALIGNED, AvcArchiveWindow.locate(lanes, 1_000_000, true).status)
        assertNull(AvcArchiveWindow.nextCommonTransportWindow(lanes, 1_000_000, 3_999_999))
        val next = requireNotNull(AvcArchiveWindow.nextCommonTransportWindow(lanes, 1_000_000, 4_000_000))
        assertEquals(2_000_000L, next.startUs)
        assertEquals(4_000_000L, next.endUs)
        val earlyFinalCut = media(map = false, durations = listOf("0.5", "1.5", "2", "1"))
        assertNull(AvcArchiveWindow.nextCommonTransportWindow(listOf(programme, earlyFinalCut), 1_000_000, 4_000_000))
        assertNull(AvcArchiveWindow.nextCommonTransportWindow(listOf(media(), media()), 1_000_000, 4_000_000))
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
        val skew = AvcArchiveWindow.locate(listOf(first, media(1, map = false)), 0, allowTransportStream = true)
        assertEquals(Status.MISALIGNED, skew.status)
        assertEquals(-1_000_000L, skew.startDeltaUs)
        assertEquals(-1_000_000L, skew.endDeltaUs)
        assertEquals(Status.MISALIGNED,
            AvcArchiveWindow.locate(listOf(first, media()), 0, allowTransportStream = true).status)
    }
}
