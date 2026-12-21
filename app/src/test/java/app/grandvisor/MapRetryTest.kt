package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MapRetryTest {
    @Test
    fun theMapTriesAgainSoonThenSettlesToOnceAMinute() {
        assertEquals(listOf(3_000L, 10_000L, 30_000L, 60_000L, 60_000L, 60_000L), (0..5).map { AppState.mapRetryDelayMs(it) })
    }
 
    @Test
    fun tvMapControlsRemainAvailableInDockedLayout() {
        assertEquals(true, shouldShowMapControls(isTv = true, arranging = false, floating = false, docked = true))
        assertEquals(false, shouldShowMapControls(isTv = false, arranging = false, floating = false, docked = true))
        assertEquals(true, shouldShowMapControls(isTv = false, arranging = false, floating = true, docked = false))
        assertEquals(true, shouldShowMapControls(isTv = false, arranging = true, floating = false, docked = false))
    }

    @Test
    fun archiveUsesCatalogSessionStartWhenTvHasNoProgramClock() {
        assertEquals(1_000L, archiveLookupTime(watchedUtc = 1_000L, sessionStartUtcMs = 2_000L))
        assertEquals(2_000L, archiveLookupTime(watchedUtc = null, sessionStartUtcMs = 2_000L))
        assertEquals(null, archiveLookupTime(watchedUtc = null, sessionStartUtcMs = null))
    }

    @Test fun staleCatalogueKeysResolveOnlyTheCircuitAtTheScheduledSessionTime() {
        val archive = LiveTimingArchive("fixture", "test")
        val index = org.json.JSONObject("""{"Meetings":[
            {"Key":1231,"Name":"Australian Grand Prix","Circuit":{"Key":7},"Sessions":[
              {"Key":9487,"Name":"Qualifying","Path":"2024/Australia/Qualifying/","Type":"Qualifying",
               "StartDate":"2024-03-23T05:00:00","GmtOffset":"00:00:00"},
              {"Key":9489,"Name":"Race","Path":"2024/Australia/Race/","Type":"Race",
               "StartDate":"2024-03-24T04:00:00","GmtOffset":"00:00:00"}]}
        ]}""")
        val scheduled = java.time.Instant.parse("2024-03-24T04:00:00Z").toEpochMilli()
        val ref = SessionRef(2024, 9999, 9488, 7, "Australia", "Australian GP", scheduled)
        assertEquals("2024/Australia/Race/" to "Race",
            archive.findSession(ref, scheduled + 52 * 60_000, index, probeUnlisted = false))
        assertTrue(runCatching {
            archive.findSession(ref.copy(circuitKey = 99), scheduled, index, probeUnlisted = false)
        }.exceptionOrNull() is java.io.IOException)
    }

    @Test
    fun tvDecoderCapabilityQueryTargetsHevcRatherThanAvc() {
        assertTrue(supportsF1VideoMimeType(arrayOf("video/hevc")))
        assertTrue(supportsF1VideoMimeType(arrayOf("VIDEO/HEVC")))
        assertFalse(supportsF1VideoMimeType(arrayOf("video/avc")))
    }

    @Test
    fun clearAvcReplayUsesItsOwnNonSecureDecoderPoolRegardlessOfDrmPreference() {
        val avc = TvDecoderPool.select(clearAvc = true, softwareDrm = false)
        assertEquals(avc, TvDecoderPool.select(clearAvc = true, softwareDrm = true))
        assertTrue(supportsF1VideoMimeType(arrayOf("VIDEO/AVC"), avc.mime))
        assertFalse(supportsF1VideoMimeType(arrayOf("video/hevc"), avc.mime))
        assertTrue(avc.accepts(supportsSecure = false, requiresSecure = false))
        assertFalse(avc.accepts(supportsSecure = true, requiresSecure = true))
        assertEquals(TvDecoderPool.HEVC, TvDecoderPool.select(clearAvc = false, softwareDrm = true))
        val secureHevc = TvDecoderPool.select(clearAvc = false, softwareDrm = false)
        assertEquals(TvDecoderPool.SECURE_HEVC, secureHevc)
        assertFalse(secureHevc.accepts(supportsSecure = false, requiresSecure = false))
        assertTrue(secureHevc.accepts(supportsSecure = true, requiresSecure = true))
    }

    @Test
    fun tvDecoderBudgetReservesOneCodecAndHandlesUnknownCapabilitiesSafely() {
        assertEquals(1, reportedVideoDecoderBudget(null, isTv = true))
        assertEquals(1, reportedVideoDecoderBudget(-1, isTv = true))
        assertEquals(1, reportedVideoDecoderBudget(1, isTv = true))
        assertEquals(1, reportedVideoDecoderBudget(2, isTv = true))
        assertEquals(2, reportedVideoDecoderBudget(3, isTv = true))
        assertEquals(3, reportedVideoDecoderBudget(4, isTv = true))
        assertEquals(4, reportedVideoDecoderBudget(16, isTv = true))
        assertEquals(4, reportedVideoDecoderBudget(1, isTv = false))
    }

    @Test
    fun catalogReplayMetadataAvoidsWaitingForADeviceSpecificPlayerClock() {
        assertEquals(false, catalogTimingSource(knownLive = false, knownArchive = true, completedLive = false))
        assertEquals(false, catalogTimingSource(knownLive = false, knownArchive = false, completedLive = true))
        assertEquals(true, catalogTimingSource(knownLive = true, knownArchive = false, completedLive = false))
        assertEquals(null, catalogTimingSource(knownLive = false, knownArchive = false, completedLive = false))
    }

    @Test
    fun liveSessionMetadataWinsAndPlaceholderTimelineNeverLooksLikeReplay() {
        assertEquals(true, liveTimingSourceFor(knownLive = true, hasTimeline = false, placeholder = true, playerReportsLive = false))
        assertEquals(null, liveTimingSourceFor(knownLive = false, hasTimeline = false, placeholder = false, playerReportsLive = false))
        assertEquals(null, liveTimingSourceFor(knownLive = false, hasTimeline = true, placeholder = true, playerReportsLive = false))
        assertEquals(true, liveTimingSourceFor(knownLive = false, hasTimeline = true, placeholder = false, playerReportsLive = true))
        assertEquals(false, liveTimingSourceFor(knownLive = false, hasTimeline = true, placeholder = false, playerReportsLive = false))
    }

}
