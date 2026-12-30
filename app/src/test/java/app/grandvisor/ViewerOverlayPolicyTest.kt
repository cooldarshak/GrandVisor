package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ViewerOverlayPolicyTest {
    @Test fun adjacentChromeLayersRemainDistinctAtFloatingPointPrecision() {
        for (i in -1..10) assertTrue(viewerChromeZ(i) < viewerChromeZ(i + 1))
    }

    @Test fun sharedEdgeNeedsNoClipButInsetOverlapsDo() {
        assertFalse(viewerClipOverlaps(0f, 0f, 10f, 10f, 10f, 0f, 20f, 15f))
        assertFalse(viewerClipOverlaps(0f, 0f, 10f, 10f, -5f, -5f, 3f, 3f))
        assertTrue(viewerClipOverlaps(0f, 0f, 10f, 10f, 2f, 2f, 2f, 2f))
        assertTrue(viewerClipOverlaps(0f, 0f, 10f, 10f, -2f, -2f, 3f, 3f))
    }

    @Test fun simultaneousNoticesPreserveNewEventsAndStablePitOrder() {
        assertEquals("Pass · A\nPass · B", distinctDirectorNotice("Pass · A\nPass · B\n\nPass · A "))
        val visits = listOf(DirectorPitVisit("1", 2), DirectorPitVisit("44", 1), DirectorPitVisit("44", 1))
        val drivers = mapOf("44" to DriverInfo("44", "HAM", 0))
        assertEquals("HAM, 1", directorPitNames(visits, drivers))
        assertEquals("HAM, 1", directorPitNames(visits.reversed(), drivers))
    }
}
