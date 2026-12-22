package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class VideoCodecOwnersTest {
    @Test fun overlappingReplacementsDoNotRetireTheNewSurface() {
        val owners = VideoCodecOwners()
        val prior = owners.start("avc", 100L)
        prior.rendered(1)
        val latest = owners.start("avc", 200L)
        latest.rendered(2)
        latest.rendered(2)
        assertEquals(1L, latest.outputRevision)
        assertSame(prior, owners.retire("avc"))
        assertNull(owners.retire("hevc"))
        assertSame(latest, owners.latest)
        latest.rendered(3)
        assertEquals(2L, latest.outputRevision)
        assertEquals(1, owners.size)
        assertSame(latest, owners.retire("avc"))
        assertNull(owners.retire("avc"))
        assertEquals(0, owners.size)
    }
}
