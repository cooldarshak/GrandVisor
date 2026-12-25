package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class VideoCodecOwnersTest {
    @Test fun oldReleaseEventCannotReturnTheNewSameNameCodec() {
        val owners = VideoCodecOwners()
        val first = owners.start("hevc", 10)
        val second = owners.start("hevc", 30)
        assertSame(first, owners.retire("hevc", 20))
        assertNull(owners.retire("hevc", 29))
        assertSame(second, owners.outputCandidate(35))
        assertSame(second, owners.retire("hevc", 40))
    }

    @Test fun lateFrameOrReleaseCannotResurrectAReplacedDecoder() {
        val owners = VideoCodecOwners()
        assertNull(owners.outputCandidate(10))
        val old = owners.start("avc", 20)
        assertSame(old, owners.outputCandidate(30))
        val replacement = owners.start("hevc", 40)
        assertNull(owners.outputCandidate(35))
        assertSame(replacement, owners.outputCandidate(55))
        // A rejected period on a future timestamp does not advance the watermark.
        assertSame(replacement, owners.outputCandidate(80))
        replacement.rendered(2, 55)
        assertNull(owners.outputCandidate(54))
        assertSame(replacement, owners.outputCandidate(56))
        assertSame(replacement, owners.retire("hevc"))
        assertNull(owners.latest)
        assertEquals(1, owners.size)
        assertNull(owners.outputCandidate(60))
        assertSame(old, owners.retire("avc"))
        val next = owners.start("avc", 70)
        owners.start("avc", 71)
        assertTrue(owners.overlapping("avc"))
        assertSame(next, owners.retire("avc"))
        assertFalse(owners.overlapping("avc"))
    }

    @Test fun overlappingReplacementsDoNotRetireTheNewSurface() {
        val owners = VideoCodecOwners()
        val prior = owners.start("avc", 100L)
        prior.rendered(1, 100)
        val latest = owners.start("avc", 200L)
        latest.rendered(2, 200)
        latest.rendered(2, 200)
        assertEquals(1L, latest.outputRevision)
        assertSame(prior, owners.retire("avc"))
        assertNull(owners.retire("hevc"))
        assertSame(latest, owners.latest)
        latest.rendered(3, 201)
        assertEquals(2L, latest.outputRevision)
        assertEquals(1, owners.size)
        assertSame(latest, owners.retire("avc"))
        assertNull(owners.retire("avc"))
        assertEquals(0, owners.size)
    }
}
