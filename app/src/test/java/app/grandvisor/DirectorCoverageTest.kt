package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorCoverageTest {
    private val outline = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
    private val racers = mapOf("4" to DriverInfo("4", "NOR", 0), "16" to DriverInfo("16", "LEC", 0))
    private fun row(rank: Int, inPit: Boolean = false, stopped: Boolean = false) =
        DriverLaps.Snapshot(rank, emptyList(), emptyList(), SectorCell("1:34.123", Pace.GREEN),
            null, inPit, null, null, stopped = stopped)

    private fun laps(vararg rows: Pair<Long, DriverLaps.Snapshot>) =
        DriverLaps(rows.map { it.first }.toLongArray(), rows.map { it.second }, LongArray(0),
            longArrayOf(1_000), intArrayOf(5))

    private fun position(x: Float) = DriverTrack(longArrayOf(1_000, 6_000),
        floatArrayOf(x, x), floatArrayOf(0f, 0f), 2)

    private fun timing(laps: Map<String, DriverLaps>, flags: TrackFlags = TrackFlags.NONE,
                       tracks: Map<String, DriverTrack> = emptyMap(), type: String = "Race",
                       states: Map<String, StateLog> = emptyMap(), clock: SessionClock = SessionClock.NONE,
                       live: Boolean = false) =
        SessionTiming(type, racers, tracks, states, outline, true, emptyList(), 1_000L, laps = laps,
            flags = flags, clock = clock, live = live, marshalSectors = listOf(Corner(1, 0f, 0f)))

    @Test fun previewingTwoUpcomingVisitsCannotConsumeTheVisiblePitEvents() {
        val sample = timing(mapOf(
            "4" to laps(1_000L to row(1), 3_000L to row(1,inPit=true)),
            "16" to laps(1_000L to row(2), 3_200L to row(2,inPit=true))
        ),live=true)
        val forecast = CameraPrediction(OvertakeOptions(predictor=false,confirmed=false))
        val switches = setOf(DirectorView.PIT_STOPS)
        val result = forecast.sample(sample,2_000L,3_500L,1,switches,false)
        assertEquals(listOf("4","16"),result?.drivers)
        assertEquals(3_000L,result?.utc)
        assertTrue(directorPitFrame(sample.laps,2_000L).visits.isEmpty())
        assertEquals(listOf("4"),directorPitFrame(sample.laps,3_100L).visits.map { it.driver })
        assertEquals(2,directorPitFrame(sample.laps,3_500L).visits.size)
        assertNull(forecast.sample(sample,2_100L,3_550L,1,emptySet(),false))
        assertNull(forecast.sample(sample,2_000L,2_500L,2,switches,false))
    }

    @Test fun pitExitHoldStartsAtMatchingVideoAndCannotBeRenewedByRepeatedFrames() {
        val presentation = DirectorShotPresentation()
        assertFalse(presentation.keepAfterEvent(9_000))
        presentation.installed(9_000)
        assertTrue(presentation.keepAfterEvent(9_499))
        assertFalse(presentation.keepAfterEvent(9_500))

        assertTrue(presentation.submitted(9_200))
        assertFalse(presentation.submitted(10_000))
        assertTrue(presentation.keepAfterEvent(13_199))
        assertFalse(presentation.keepAfterEvent(13_200))
        assertTrue(DirectorView.OVERTAKES.allowsDirectorViewingHold)
        assertFalse(DirectorView.RESTART.allowsDirectorViewingHold)
    }

    @Test fun rejectedRetirementIsThrottledWithoutBlockingAnIndependentClose() {
        val retry = DirectorRetirementRetry()
        assertTrue(retry.allow(3, setOf(1, 2), 10_000))
        assertFalse(retry.allow(3, setOf(2, 1), 10_100))
        assertTrue(retry.allow(3, setOf(3), 10_100))
        assertFalse(retry.allow(3, setOf(1, 2), 10_749))
        assertTrue(retry.allow(3, setOf(1, 2), 10_750))
        assertTrue(retry.allow(4, setOf(1, 2), 10_800))
    }

    @Test fun routeBecomingEligibleWakesOnlyTheBlockedRetirement() {
        val retry = DirectorRetirementRetry()
        assertTrue(retry.allow(1, setOf(1), 1_000))
        assertTrue(retry.allow(1, setOf(2), 1_000))
        assertTrue(retry.blocked(1, setOf(1), "MANUAL_LAYOUT"))
        assertFalse(retry.blocked(1, setOf(1), "MANUAL_LAYOUT"))
        assertTrue(retry.allow(1, setOf(1), 1_100))
        assertFalse(retry.allow(1, setOf(2), 1_100))
    }

    @Test fun expiredBatchMemberRequeuesSurvivorsBeforeArmOnly() {
        val incident = DirectorShot(DirectorView.INCIDENT, listOf("4"), 2_000)
        val battle = DirectorShot(DirectorView.BATTLE_PAIR, listOf("16", "7"), 2_000)
        val request = DirectorCoverageBatch(1, 2_500, listOf(incident, battle))
        assertNull(request.replan(2, listOf(incident)))
        request.armed = true
        assertNull(request.replan(1, listOf(incident)))
        request.armed = false
        assertEquals(DirectorCoverageBatch.Replan(listOf(battle), listOf(incident)), request.replan(1, listOf(incident)))
        assertNull(request.replan(1, listOf(incident)))
    }

    @Test fun tenFeedDirectorCeilingRequiresCapacityAndIncumbentReserve() {
        assertEquals(10, directorClearSceneCeiling(null, 24, true))
        assertEquals(8, directorClearSceneCeiling(null, 24, false))
        assertEquals(7, directorClearSceneCeiling(7, 24, true))
        assertEquals(9, directorClearSceneCeiling(12, 9, true))
    }

    @Test fun overlappingConfirmedPassesStayEligibleIndependently() {
        val source = timing(emptyMap())
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.OVERTAKES)
        director.sample(source, 3_000, null, listOf(DirectorMoment("4", 3_000, DirectorReason.OVERTAKE)), enabled)
        val concurrent = director.sample(source, 4_000, null,
            listOf(DirectorMoment("16", 4_000, DirectorReason.OVERTAKE)), enabled)
        assertEquals(listOf(listOf("16"), listOf("4")), concurrent.map { it.drivers })
        for (utc in listOf(6_000L, 8_000L, 10_000L)) director.sample(source, utc, null, emptyList(), enabled)
        assertEquals(listOf("16"), director.sample(source, 11_001, null, emptyList(), enabled).single().drivers)
    }

    @Test fun concurrentCoverageKeepsWholeShotsWithinTheActualSlotBudget() {
        val ready = DirectorShot(DirectorView.INCIDENT, listOf("4"), 2_000) to listOf("4")
        val open = DirectorShot(DirectorView.OVERTAKES, listOf("7"), 2_000) to listOf("7")
        val pair = DirectorShot(DirectorView.BATTLE_PAIR, listOf("4", "16"), 2_000) to listOf("4", "16")
        val otherPair = DirectorShot(DirectorView.BATTLE_PAIR, listOf("31", "87"), 2_000) to listOf("31", "87")
        val ranked = listOf(ready, open, pair, otherPair)
        assertEquals(listOf(ready), directorCameraBatch(ranked, 5, true) { it == "4" })
        assertEquals(listOf(ready, open), directorCameraBatch(ranked, 3, true) { false })
        assertEquals(listOf(ready, open, otherPair), directorCameraBatch(ranked, 4, true) { false })
        assertEquals(listOf(ready), directorCameraBatch(ranked, 4, false) { false })

        val nineOnboards = (1..9).map { driver ->
            DirectorShot(DirectorView.OVERTAKES, listOf(driver.toString()), 2_000) to listOf(driver)
        }
        assertEquals(7, directorCameraBatch(nineOnboards, 7, true) { false }.size)
        assertEquals(9, directorCameraBatch(nineOnboards, 9, true) { false }.size)
    }

    @Test fun battlePairWaitsForSustainedClosingAndDropsLappingOrSeparatedCars() {
        val source = timing(mapOf("4" to laps(1_000L to row(1)), "16" to laps(1_000L to row(2))))
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.BATTLE_PAIR)
        fun frame(utc: Long, gap: Int, distance: Double = 5.013) = OvertakeFrame(utc,
            listOf(OvertakeCar("4", 1, 5.02, null, utc, true),
                OvertakeCar("16", 2, distance, gap, utc, true)), OvertakeCondition.CLEAR)
        assertTrue(director.sample(source, 2_000, frame(2_000, 910), emptyList(), enabled).isEmpty())
        assertTrue(director.sample(source, 2_500, frame(2_500, 780), emptyList(), enabled).isEmpty())
        assertEquals(listOf("16", "4"),
            director.sample(source, 3_100, frame(3_100, 640), emptyList(), enabled).single().drivers)
        assertEquals(listOf("16", "4"),
            director.sample(source, 3_200, null, emptyList(), enabled).single().drivers)
        assertTrue(director.sample(source, 3_300, frame(3_300, 450, 4.02), emptyList(), enabled).isEmpty())
        assertTrue(director.sample(source, 3_500, frame(3_500, 2_000), emptyList(), enabled).isEmpty())
    }

    @Test fun restartUsesObservedAnnouncementAndDropsThePairOnWithdrawal() {
        val source = timing(mapOf("4" to laps(1_000L to row(1)), "16" to laps(1_000L to row(2))),
            TrackFlags(emptyList(), listOf(1_800L to 4, 3_000L to 1), safetyCarIn = listOf(2_000L)))
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.RESTART)
        assertTrue(director.sample(source, 1_999, null, emptyList(), enabled).isEmpty())
        assertEquals(listOf("4", "16"), director.sample(source, 2_000, null, emptyList(), enabled).single().drivers)
        assertEquals(DirectorView.RESTART, director.sample(source, 3_000, null, emptyList(), enabled).single().view)
        source.directorControl = listOf(DirectorControlEvent(2_400, null, "Safety car will remain out"))
        director.reset()
        assertTrue(director.sample(source, 2_400, null, emptyList(), enabled).isEmpty())
    }

    @Test fun liveIncidentWaitsForTheViewersClockAndHonoursTheViewSwitch() {
        val source = timing(emptyMap(), live = true).apply {
            directorControl = listOf(DirectorControlEvent(8_000, "16", "CAR 16 INCIDENT AT TURN 2"))
        }
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.INCIDENT)
        assertTrue(director.sample(source, 7_999, null, emptyList(), enabled).isEmpty())
        assertEquals(listOf("16"), director.sample(source, 8_000, null, emptyList(), enabled).single().drivers)
        assertTrue(director.sample(source, 8_010, null, emptyList(), emptySet()).isEmpty())
    }

    @Test fun liveOnboardJoinsTheProgrammeInstantOnlyInsideItsOwnWindow() {
        assertEquals(2_000L, directorLiveJoinPosition(7_000, 5_000, 3_000))
        assertEquals(0L, directorLiveJoinPosition(5_000, 5_000, 3_000))
        assertNull(directorLiveJoinPosition(4_999, 5_000, 3_000))
        assertNull(directorLiveJoinPosition(8_000, 5_000, 3_000))
        assertNull(directorLiveJoinPosition(7_000, null, 3_000))
        assertNull(directorLiveJoinPosition(null, 5_000, 3_000))
        assertNull(directorLiveJoinPosition(7_000, 5_000, -1))
    }

    @Test fun pitExitPairsAnApproachingRivalAndVerifiesBothStopsBeforeCallingAnUndercut() {
        val source = timing(mapOf(
            "4" to laps(1_000L to row(2), 1_400L to row(2, true), 2_000L to row(2), 3_000L to row(1)),
            "16" to laps(1_000L to row(1), 2_500L to row(1, true), 3_100L to row(2)),
        ), tracks = mapOf("4" to position(40f), "16" to position(34f)))
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.PIT_EXIT)
        assertTrue(director.sample(source, 1_999, null, emptyList(), enabled).isEmpty())
        val developing = director.sample(source, 2_050, null, emptyList(), enabled).single()
        assertEquals(listOf("4", "16"), developing.drivers)
        assertTrue(developing.detail.contains("developing"))
        assertEquals("Undercut confirmed", director.sample(source, 3_200, null, emptyList(), enabled).single().detail)
    }

    @Test fun incidentNeedsNamedRaceControlOrAStoppedCarInTheYellowSector() {
        val source = timing(mapOf("4" to laps(1_000L to row(1), 2_000L to row(1, stopped = true))),
            TrackFlags(listOf(SectorFlag(1_500, 1, 2)), emptyList()), tracks = mapOf("4" to position(30f)))
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.INCIDENT)
        assertTrue(director.sample(source, 1_800, null, emptyList(), enabled).isEmpty())
        val event = DirectorMoment("4", 2_000, DirectorReason.INCIDENT)
        assertEquals(listOf("4"), director.sample(source, 2_100, null, listOf(event), enabled).single().drivers)
        director.reset()
        source.directorControl = listOf(checkNotNull(directorControlEvent(
            JSONObject().put("Message", "CAR 16 INCIDENT AT TURN 2"), 2_200)))
        assertTrue(director.sample(source, 2_199, null, emptyList(), enabled).isEmpty())
        assertEquals("CAR 16 INCIDENT AT TURN 2",
            director.sample(source, 2_200, null, emptyList(), enabled).single().detail)
    }

    @Test fun qualifyingCloserRequiresAnObservedClockAndRetiresAnAbandonedLap() {
        val source = timing(mapOf("4" to laps(1_000L to row(1)), "16" to laps(1_000L to row(2))),
            type = "Qualifying", states = mapOf("4" to StateLog(longArrayOf(1_800L, 3_000L),
                arrayOf(LapState.PUSH, LapState.COOL_DOWN))),
            clock = SessionClock(listOf(SessionClock.Mark(2_000, 40_000, true)), listOf(2_000L to 3)))
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.QUALIFYING)
        assertTrue(director.sample(source, 1_950, null, emptyList(), enabled).isEmpty())
        assertEquals(listOf("4"), director.sample(source, 2_100, null, emptyList(), enabled).single().drivers)
        assertTrue(director.sample(source, 3_000, null, emptyList(), enabled).isEmpty())
    }

    @Test fun individualToggleAndSeekDropPriorCoverage() {
        val source = timing(mapOf("4" to laps(1_000L to row(1))))
        val director = DirectorCoverage()
        val lap = DirectorMoment("4", 2_000, DirectorReason.FASTEST_LAP)
        val enabled = setOf(DirectorView.FASTEST_LAPS)
        assertEquals(DirectorView.FASTEST_LAPS, director.sample(source, 2_100, null, listOf(lap), enabled).single().view)
        assertTrue(director.sample(source, 2_200, null, emptyList(), emptySet()).isEmpty())
        director.sample(source, 2_300, null, listOf(lap), enabled)
        assertTrue(director.sample(source, 1_999, null, emptyList(), enabled).isEmpty())
    }
}
