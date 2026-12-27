package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class SmartDirectorTest {
    private val drivers = setOf("4", "16")

    @Test fun wirelessDisplayDiscoveryKeepsTheLocallyOwnedProgrammeEligible() {
        val local = DirectorAndroidOutput.current(false, false, false)
        val mirroring = DirectorAndroidOutput.current(true, false, false)
        assertEquals(local, mirroring)
        assertTrue(mirroring.supportsClearComposition)
        assertTrue(mirroring.supportsIndependentProgramme(protectedProgramme = true))
        assertFalse(mirroring.supportsIndependentProgramme(protectedProgramme = false))
    }

    @Test fun activePresentationOnlyAllowsCameraWorkThatFitsItsProtection() {
        val clear = DirectorAndroidOutput.current(true, true, false)
        val secure = DirectorAndroidOutput.current(true, true, true)
        val retiring = DirectorAndroidOutput.current(false, true, true)
        assertTrue(clear.supportsClearComposition)
        assertTrue(clear.supportsIndependentProgramme(protectedProgramme = false))
        assertFalse(clear.supportsIndependentProgramme(protectedProgramme = true))
        assertFalse(secure.supportsClearComposition)
        assertTrue(secure.supportsIndependentProgramme(protectedProgramme = true))
        assertFalse(retiring.supportsClearComposition)
        assertFalse(retiring.supportsIndependentProgramme(protectedProgramme = true))
        assertFalse(retiring.supportsIndependentProgramme(protectedProgramme = false))
    }

    @Test fun eventExpiryAfterTheQueueIsArmedDoesNotCancelPublication() {
        var authorized = true
        var wanted = true
        val admission = DirectorCameraAdmission({ authorized }, { wanted })
        admission.requireCurrent(armed = false)
        wanted = false
        assertFalse(admission.canStart())
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            admission.requireCurrent(armed = false)
        }
        admission.requireCurrent(armed = true)
        authorized = false
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            admission.requireCurrent(armed = true)
        }
    }

    @Test fun aHigherRankedShotWithoutUsableCamerasDoesNotBlockTheNextShot() {
        val installed = DirectorShot(DirectorView.INCIDENT, listOf("16"), 12_000L)
        val pair = DirectorShot(DirectorView.PIT_EXIT, listOf("4", "11"), 11_200L)
        val unavailable = DirectorShot(DirectorView.OVERTAKES, listOf("63"), 11_400L)
        val battle = DirectorShot(DirectorView.CLOSE_BATTLES, listOf("55"), 11_600L)
        val offers = mapOf("4" to "Norris", "55" to "Sainz")
        assertEquals(listOf(battle to listOf("Sainz")), directorCameraCandidates(
            listOf(installed, unavailable, pair, battle), setOf("16"), 2, offer = offers::get,
        ))
        assertEquals(listOf(pair to listOf("Norris"), battle to listOf("Sainz")), directorCameraCandidates(
            listOf(installed, unavailable, pair, battle), setOf("16", "11"), 1, offer = offers::get,
        ))
    }

    @Test fun automaticCutNeedsStableLeadAndManualControlsRestartTheDwell() {
        val director = SmartDirector()
        val policy = DirectorCutPolicy(dwellMs = 1_500, minimumScoreGap = 25)
        val installed = setOf("16")
        val pit = DirectorMoment("4", 20_000, DirectorReason.PIT_STOP)
        val incident = DirectorMoment("16", 20_000, DirectorReason.INCIDENT)
        val pass = DirectorMoment("4", 21_400, DirectorReason.OVERTAKE)
        assertEquals(incident, director.suggest(1, 20_000, listOf(pit, incident), drivers, installed))
        assertFalse(director.automaticCutReady(incident, 20_000, policy))
        director.suggest(1, 21_500, listOf(pass), drivers, installed)
        assertFalse(director.automaticCutReady(incident, 21_500, policy))
        val refreshedIncident = incident.copy(utc = 29_000)
        director.suggest(1, 27_000, emptyList(), drivers, installed)
        director.suggest(1, 29_000, listOf(refreshedIncident), drivers, installed)
        director.deferAutomaticCut(29_000)
        director.suggest(1, 30_500, emptyList(), drivers, installed)
        assertTrue(director.automaticCutReady(refreshedIncident, 30_500, policy))
        director.pauseAutomaticCut()
        director.suggest(1, 31_000, emptyList(), drivers, installed)
        assertFalse(director.automaticCutReady(refreshedIncident, 31_000, policy))
    }

    @Test fun onlyExactQualifiedClearOutputExposesAutomaticMode() {
        val key = DirectorRouteKey("test-fingerprint", "hardware-decoder", "COMPOSED_TEXTURE_VIEW", "a".repeat(64))
        val rule = JSONObject().put("fingerprint", key.fingerprint).put("decoder", key.decoder)
            .put("output", key.output).put("workload", key.workload).put("evidenceSha256", "b".repeat(64))
            .put("dwellMs", 1_500).put("minimumScoreGap", 20)
        fun manifest(vararg rows: JSONObject) = JSONObject().put("schema", 1).put("qualifiedRoutes", JSONArray(rows.toList()))
        assertNull(directorRouteQualification(manifest(), key))
        assertNull(directorRouteQualification(manifest(rule, rule), key))
        assertNull(directorRouteQualification(manifest(rule), key.copy(output = "COMPOSED_SURFACE_VIEW")))
        assertNull(directorRouteQualification(manifest(rule), key.copy(workload = "c".repeat(64))))
        assertEquals(DirectorCutPolicy(1_500, 20), directorRouteQualification(manifest(rule), key))
        rule.put("pitEvidenceSha256", "c".repeat(64))
        assertEquals(DirectorCutPolicy(1_500, 20, pitOnboards = true), directorRouteQualification(manifest(rule), key))
        rule.put("preparedCutEvidenceSha256", "d".repeat(64))
        assertEquals(DirectorCutPolicy(1_500, 20, pitOnboards = true, preparedCuts = true),
            directorRouteQualification(manifest(rule), key))

        rule.put("protectedReplayEditEvidenceSha256", "e".repeat(64))
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), key)).protectedReplayEdits)
        val protected = key.copy(output = "COMPOSED_SURFACE_VIEW")
        rule.put("output", protected.output)
        assertTrue(checkNotNull(directorRouteQualification(manifest(rule), protected)).protectedReplayEdits)
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), protected)).protectedLiveEdits)
        rule.put("protectedReplayEditEvidenceSha256", "unverified")
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), protected)).protectedReplayEdits)
        rule.put("protectedLiveEditEvidenceSha256", "b".repeat(64))
        assertTrue(checkNotNull(directorRouteQualification(manifest(rule), protected)).protectedLiveEdits)
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), protected)).protectedReplayEdits)

        val displayProfile = "TEST/panel/1920x1080@60000"
        val wireless = protected.copy(protectedPresentationProfile = displayProfile)
        assertNull(directorRouteQualification(manifest(rule), wireless))
        rule.put("protectedPresentationProfile", displayProfile)
        rule.put("protectedReplayEditEvidenceSha256", "e".repeat(64))
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), wireless)).protectedReplayEdits)
        rule.put("protectedPresentationEditEvidenceSha256", "f".repeat(64))
        assertTrue(checkNotNull(directorRouteQualification(manifest(rule), wireless)).protectedReplayEdits)
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), wireless)).protectedLiveEdits)
        rule.put("protectedPresentationLiveEditEvidenceSha256", "a".repeat(64))
        assertTrue(checkNotNull(directorRouteQualification(manifest(rule), wireless)).protectedLiveEdits)
        rule.remove("protectedPresentationEditEvidenceSha256")
        assertFalse(checkNotNull(directorRouteQualification(manifest(rule), wireless)).protectedReplayEdits)
        assertNull(directorRouteQualification(manifest(rule), wireless.copy(protectedPresentationProfile = "other-display")))
        assertNull(directorRouteQualification(manifest(rule), protected))
    }

    @Test fun choosesConfirmedOvertakeAndExcludesUnknownFutureAndStaleCameras() {
        val director = SmartDirector()
        val overtake = DirectorMoment("16", 19_500, DirectorReason.OVERTAKE)
        val candidates = listOf(
            DirectorMoment("4", 20_100, DirectorReason.INCIDENT),
            DirectorMoment("4", 11_999, DirectorReason.INCIDENT),
            DirectorMoment("44", 20_000, DirectorReason.INCIDENT),
            overtake,
            DirectorMoment("4", 19_950, DirectorReason.BATTLE),
        )

        assertEquals(overtake, director.suggest(1, 20_000, candidates, drivers))
        assertNull(director.suggest(2, 20_000, emptyList(), drivers))
    }

    @Test fun dropsInstalledAndUnavailableSuggestionsAndClearsAcrossBackwardSeek() {
        val director = SmartDirector()
        val moment = DirectorMoment("16", 20_000, DirectorReason.PIT_STOP)

        assertEquals(moment, director.suggest(1, 20_000, listOf(moment), drivers))
        assertNull(director.suggest(1, 20_100, emptyList(), setOf("4")))
        assertNull(director.suggest(1, 20_200, emptyList(), drivers))
        assertEquals(moment, director.suggest(1, 20_300, listOf(moment), drivers))
        assertNull(director.suggest(1, 19_950, emptyList(), drivers))
    }

    @Test fun dismissalEnforcesCooldownAndRepeatedBattleKeepsTheOriginalTimestamp() {
        val director = SmartDirector()
        val battle = DirectorMoment("4", 20_000, DirectorReason.BATTLE)
        assertEquals(battle, director.suggest(1, 20_000, listOf(battle), drivers))
        assertEquals(battle, director.suggest(1, 20_100, listOf(battle.copy(utc = 20_100)), drivers))

        director.react(20_100)
        val incident = DirectorMoment("16", 31_900, DirectorReason.INCIDENT)
        for (utc in 21_000L..31_000L step 1_000L) {
            assertNull(director.suggest(1, utc, emptyList(), drivers))
        }
        assertNull(director.suggest(1, 32_000, listOf(incident), drivers))
        assertEquals(incident, director.suggest(1, 32_100, emptyList(), drivers))
    }

    @Test fun classifiesPitStopAndFastestLapOnlyAtTheirObservedSnapshot() {
        val fastest = SectorCell("1:34.123", Pace.PURPLE)
        fun snapshot(inPit: Boolean, lap: SectorCell?) = DriverLaps.Snapshot(
            1, emptyList(), emptyList(), lap, null, inPit, null, null,
        )
        val history = DriverLaps(longArrayOf(1_000, 2_000, 3_000), listOf(
            snapshot(false, null), snapshot(true, null), snapshot(false, fastest),
        ), LongArray(0))

        assertEquals(listOf(DirectorMoment("4", 2_000, DirectorReason.PIT_STOP)),
            directorTimingMoments(history, "4", 1_000, 2_000))
        assertEquals(emptyList<DirectorMoment>(), directorTimingMoments(history, "4", 2_000, 2_100))
        assertEquals(listOf(DirectorMoment("4", 3_000, DirectorReason.FASTEST_LAP)),
            directorTimingMoments(history, "4", 2_900, 3_000))
        assertEquals(listOf(DirectorMoment("4", 2_000, DirectorReason.PIT_STOP),
            DirectorMoment("4", 3_000, DirectorReason.FASTEST_LAP)),
            directorTimingMoments(history, "4", 1_000, 3_000))
        assertEquals(emptyList<DirectorMoment>(), directorTimingMoments(history, "4", 3_000, 2_000))
    }
}
