package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorCoverageTest {
    @Test fun dismissedPairNeverBlocksTheNextPassOrAnotherViewOfTheSameDriver() {
        val cooldown = DirectorEventCooldown()
        val first = DirectorShot(DirectorView.OVERTAKES, listOf("4", "16"), 1_000L)
        cooldown.advance(10L, 3_000L)
        cooldown.release(first, "4", 3_000L)
        cooldown.advance(10L, 5_000L)
        fun cameras(shot: DirectorShot, slots: Int = 2, offered: Set<String> = shot.drivers.toSet()) =
            directorCameraCandidates(listOf(shot), emptySet(), slots) { driver ->
                driver.takeIf { it in offered && !cooldown.blocks(shot, it) }
            }.singleOrNull()?.second

        assertNull(cameras(first.copy(detail = "Same pass", preparationUtc = 2_500L)))
        assertFalse(cooldown.blocks(first, "16"))
        val next = first.copy(drivers = listOf("4", "81"), utc = 5_000L)
        assertEquals(next.drivers, cameras(next))
        assertEquals(next.drivers, cameras(next.copy(utc = first.utc)))
        assertEquals(first.drivers, cameras(first.copy(utc = 5_000L)))
        assertEquals(first.drivers, cameras(first.copy(view = DirectorView.RESTART)))
        assertEquals(first.drivers, cameras(first.copy(view = DirectorView.INCIDENT)))
        assertNull(cameras(next, slots = 1))
        assertNull(cameras(next, offered = setOf("4")))
    }

    @Test fun dismissedEventsExpireIndependentlyOnTheRaceClockAndNeverCarryAcrossSeeks() {
        val cooldown = DirectorEventCooldown()
        val shot = DirectorShot(DirectorView.BATTLE_PAIR, listOf("4", "16"), 1_000L)
        val incident = shot.copy(view = DirectorView.INCIDENT, drivers = listOf("4"), utc = 3_000L)
        cooldown.advance(1L, 2_000L)
        cooldown.release(shot, "4", 2_000L)
        cooldown.advance(1L, 3_000L)
        cooldown.release(incident, "4", 3_000L)
        cooldown.advance(1L, 2_000L + SmartDirector.COOLDOWN_MS - 1L)
        assertTrue(cooldown.blocks(shot, "4"))
        cooldown.advance(1L, 2_000L + SmartDirector.COOLDOWN_MS)
        assertFalse(cooldown.blocks(shot, "4"))
        assertTrue(cooldown.blocks(incident, "4"))
        assertFalse(cooldown.blocks(incident.copy(utc = 3_100L), "4"))
        cooldown.advance(2L, 2_000L + SmartDirector.COOLDOWN_MS)
        assertFalse(cooldown.blocks(incident, "4"))
        cooldown.release(shot, "4", 20_000L)
        cooldown.advance(2L, 19_999L)
        assertFalse(cooldown.blocks(shot, "4"))
    }

    private val outline = floatArrayOf(0f, 0f, 100f, 0f, 100f, 100f, 0f, 100f)
    private val racers = mapOf("4" to DriverInfo("4", "NOR", 0), "16" to DriverInfo("16", "LEC", 0))
    private fun row(rank: Int, inPit: Boolean = false, stopped: Boolean = false, retired: Boolean = false) =
        DriverLaps.Snapshot(rank, emptyList(), emptyList(), SectorCell("1:34.123", Pace.GREEN),
            null, inPit, null, null, stopped = stopped, retired = retired)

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

    @Test fun privateLookaheadIncludesShortVisitsAndSeparatesLaterCameraWindows() {
        val sample = timing(mapOf(
            "4" to laps(1_000L to row(1), 3_000L to row(1,inPit=true), 5_000L to row(1)),
            "16" to laps(1_000L to row(2), 7_000L to row(2,inPit=true))
        ))
        val forecast = CameraPrediction(OvertakeOptions(predictor=false,confirmed=false))
        val switches = setOf(DirectorView.PIT_STOPS)
        val result = forecast.sample(sample,2_000L,8_000L,1,switches,false)
        assertEquals(listOf("4"),result?.drivers)
        assertEquals(3_000L,result?.utc)
        assertEquals(listOf("16"),forecast.others.single().drivers)
        assertEquals(7_000L,forecast.others.single().utc)
        assertTrue(directorPitFrame(sample.laps,2_000L).visits.isEmpty())
        assertEquals(listOf("16"),forecast.sample(sample,3_001L,8_500L,1,switches,false)?.drivers)
        assertNull(forecast.sample(sample,7_001L,9_000L,2,switches,false))
        assertTrue(forecast.others.isEmpty())
    }

    @Test fun pitExitHoldStartsAtMatchingVideoAndCannotBeRenewedByRepeatedFrames() {
        val presentation = DirectorShotPresentation()
        assertFalse(presentation.keepAfterEvent(9_000))
        presentation.installed(9_000)
        assertTrue(presentation.keepAfterEvent(10_999))
        assertFalse(presentation.keepAfterEvent(11_000))

        assertTrue(presentation.submitted(9_200))
        assertFalse(presentation.submitted(10_000))
        assertTrue(presentation.keepAfterEvent(19_199))
        assertFalse(presentation.keepAfterEvent(19_200))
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

    @Test fun anExpiredColdShotCannotBlockAReadyCameraFromAnotherEvent() {
        val cold = DirectorShot(DirectorView.INCIDENT, listOf("4"), 2_000) to listOf("4")
        val exit = DirectorShot(DirectorView.PIT_EXIT, listOf("16", "7"), 2_000)
        val partial = exit to listOf("16", "7")
        assertEquals(listOf(exit to listOf("7")),
            directorCameraBatch(listOf(cold, partial), 2, true) { it == "7" })
        assertEquals(listOf(exit to listOf("7")),
            directorCameraBatch(listOf(partial), 2, true) { it == "7" })
        val next = directorCameraCandidates(listOf(exit), setOf("7"), 1, allowPartial = true) { it }
        assertEquals(listOf(exit to listOf("16")), directorCameraBatch(next, 1, true) { false })
    }

    @Test fun tenFeedDirectorCeilingRequiresCapacityAndIncumbentReserve() {
        assertEquals(10, directorClearSceneCeiling(null, 24, true))
        assertEquals(8, directorClearSceneCeiling(null, 24, false))
        assertEquals(7, directorClearSceneCeiling(7, 24, true))
        assertEquals(9, directorClearSceneCeiling(12, 9, true))
    }

    @Test fun aBurstOfPassesCannotStarveAnOlderWaitingPairOrOverrideAnIncident() {
        val first = DirectorShot(DirectorView.OVERTAKES, listOf("23","16"), 1_000L)
        val latest = DirectorShot(DirectorView.OVERTAKES, listOf("27","16"), 6_400L)
        val halfVisible = DirectorShot(DirectorView.OVERTAKES,listOf("10","16"), 3_000L)
        val battle = DirectorShot(DirectorView.BATTLE_PAIR,listOf("10","44"), 500L)
        val incident = DirectorShot(DirectorView.INCIDENT,listOf("5"), 7_000L)
        val input = listOf(latest, halfVisible, first, battle, incident)
        assertEquals(listOf(incident, first, halfVisible, latest, battle), input.directorAdmissionOrder(emptySet()))
        assertEquals(listOf(incident, halfVisible, first, latest, battle), input.directorAdmissionOrder(setOf("10")))
        assertEquals(listOf(latest,halfVisible,first,battle,incident), input)
    }

    @Test fun twoRecentPassesCanShareOneCutWithoutSplittingPairsOrWaitingForColdSiblings() {
        val a = DirectorShot(DirectorView.OVERTAKES, listOf("23","16"), 1_000L)
        val b = DirectorShot(DirectorView.OVERTAKES, listOf("44","16"), 1_500L)
        val c = DirectorShot(DirectorView.OVERTAKES, listOf("10","16"), 2_800L)
        val unrelated = DirectorShot(DirectorView.OVERTAKES, listOf("1","81"), 1_200L)
        fun select(slots: Int, at: Long = 3_000L, installed: Set<String> = emptySet(),
                   prepared: Set<String> = emptySet(), batch: Boolean = true) =
            directorWholeShots(
                directorCameraCandidates(listOf(a,unrelated,b,c),installed,slots) { it },
                slots, canBatch = batch, programmeUtc = at, prepared = prepared::contains,
                ready = { false })
        assertEquals(listOf(a to listOf("23","16"), b to listOf("44")),select(6))
        assertEquals(listOf(a to listOf("23"), b to listOf("44")),select(2,installed=setOf("16")))
        assertEquals(listOf(a to listOf("23","16")),select(2))
        assertTrue(select(1).isEmpty())
        assertEquals(listOf(a),select(3, at = 7_001L).map { it.first })
        assertEquals(listOf(a),select(3, batch = false).map { it.first })
        assertEquals(listOf(b),select(3, prepared = setOf("44","16")).map { it.first })
    }

    @Test fun readyMemberKeepsTheFullEventIdentityWhileTheOtherCameraIsCold() {
        val battle = DirectorShot(DirectorView.BATTLE_PAIR, listOf("23","16"), 1_000L)
        val shot = battle to battle.drivers
        val candidates = listOf(shot)
        assertEquals(listOf(battle to listOf("16")), directorWholeShots(candidates, 2, true,
            prepared = { false }, ready = { it == "16" }))
        assertEquals(listOf(battle to listOf("23")), directorWholeShots(candidates, 2, true,
            prepared = { it == "23" }, ready = { false }))
        assertEquals(candidates, directorWholeShots(candidates, 2, true,
            prepared = { false }, ready = { false }))
        assertTrue(directorWholeShots(candidates, 1, true, prepared = { true }, ready = { true }).isEmpty())
    }

    @Test fun firstReadyCameraDoesNotWaitForAnUnrelatedCompleteEvent() {
        val first = DirectorShot(DirectorView.OVERTAKES, listOf("23", "16"), 1_000L)
        val next = DirectorShot(DirectorView.OVERTAKES, listOf("10", "44"), 1_500L)
        val candidates = listOf(first to first.drivers, next to next.drivers)
        for (batch in listOf(false, true)) {
            val admitted = directorWholeShots(candidates, 4, canBatch = batch, programmeUtc = 1_600L,
                prepared = { it != "16" }, ready = { false })
            assertEquals(first to listOf("23"), admitted.first())
        }
    }

    @Test fun recoveryKeepsTheFirstPairWholeAndLeavesTheThirdColdLaneForTheNextCut() {
        val first = DirectorShot(DirectorView.OVERTAKES, listOf("23","16"), 1_000L)
        val second = DirectorShot(DirectorView.OVERTAKES, listOf("44","16"), 1_500L)
        fun lanes(shown: Set<String>, prepared: Boolean) = directorWholeShots(
            directorCameraCandidates(listOf(first,second),shown,6) { it },
            6,true,3_000L,prepared = { prepared },ready = { false }, recoveryEligible = true)
            .flatMap { it.second }
        assertEquals(listOf("23","16"),lanes(emptySet(),false))
        assertEquals(listOf("44"),lanes(first.drivers.toSet(),false))
        assertEquals(listOf("23","16","44"),lanes(emptySet(),true))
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

    @Test fun readyWindowsFillSpareSlotsWithoutWaitingForABatchOfColdCameras() {
        val a = DirectorShot(DirectorView.INCIDENT, listOf("4"), 2_000) to listOf("4")
        val b = DirectorShot(DirectorView.CLOSE_BATTLES, listOf("18"), 2_000) to listOf("18")
        val c = DirectorShot(DirectorView.PIT_EXIT, listOf("4", "16"), 2_000) to listOf("4", "16")
        val ranked = listOf(a, b, c)
        assertEquals(listOf(a, c.first to listOf("16")),
            directorCameraBatch(ranked, 2, true) { it != "18" })
        assertEquals(listOf(a, b, c.first to listOf("16")), directorCameraBatch(ranked, 3, true) { false })
        assertEquals(listOf(a), directorCameraBatch(ranked, 3, false) { true })
        assertEquals(emptyList<Pair<DirectorShot, List<String>>>(), directorCameraBatch(ranked, 0, true) { true })
    }

    @Test fun lateBattleQualificationKeepsTheOriginalEventButTargetsTheLaterSegment() {
        val source = timing(mapOf("4" to laps(1_000L to row(1)), "16" to laps(1_000L to row(2))))
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.BATTLE_PAIR)
        fun observe(at: Long, gap: Int) = director.sample(source,at,OvertakeFrame(at,listOf(
            OvertakeCar("4",1,5.020,null,at,true),
            OvertakeCar("16",2,5.015,gap,at,true)),OvertakeCondition.CLEAR),emptyList(),enabled)
        for (at in 1_000L..13_000L step 1_000L) assertTrue(observe(at,920).isEmpty())
        val shot = observe(14_000L,800).single()
        assertEquals(1_000L,shot.utc)
        assertEquals(14_000L,shot.preparationUtc)
        assertTrue(shot.sameEvent(DirectorShot(DirectorView.BATTLE_PAIR,listOf("16","4"),1_000L)))
        assertEquals(shot,observe(15_000L,750).single())
    }

    @Test fun replayScansThroughFirstWindowAndRetainsConfirmedPassAcrossLeadContraction() {
        val times = LongArray(17) { 1_000L + 250L*it }
        fun position(before: Float, after: Float) = DriverTrack(times,
            FloatArray(times.size) { if (times[it] <= 2_000L) before else after },FloatArray(times.size),times.size)
        fun order(rank:Int, gap:String? = null) =
            DriverLaps.Snapshot(rank,emptyList(),emptyList(),null,null,false,null,gap)
        val source = SessionTiming("Race",racers,mapOf("4" to position(60f,60f),"16" to position(56f,64f)),
            emptyMap(),outline,true,emptyList(),1_000L,startedUtc=1_000L,laps=mapOf(
                "4" to laps(1_000L to order(1),2_200L to order(2)),
                "16" to laps(1_000L to order(2,"+0.720"),1_600L to order(2,"+0.150"),2_200L to order(1))))
        val forecast = CameraPrediction(OvertakeOptions())
        val views = setOf(DirectorView.CLOSE_BATTLES,DirectorView.OVERTAKES)
        val prediction = forecast.sample(source,1_000L,5_000L,1L,views,false)
        assertEquals(DirectorView.CLOSE_BATTLES,prediction?.view)
        assertEquals(listOf("16","4"),prediction?.drivers)
        val pass = forecast.others.single { it.view == DirectorView.OVERTAKES }
        assertEquals(listOf("16","4"),pass.drivers)
        assertTrue(pass.utc in 2_200L..2_400L)
        assertNull(forecast.sample(source,1_100L,1_400L,1L,views,false))
        assertEquals(pass,forecast.sample(source,1_800L,3_200L,1L,views,false))
        assertNull(forecast.sample(source,2_600L,5_000L,2L,views,false))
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
        assertEquals(listOf("4","16"), director.sample(source, 2_100, null, emptyList(), enabled).single().drivers)
        assertTrue(director.sample(source, 3_000, null, emptyList(), enabled).isEmpty())
    }

    @Test fun individualToggleAndSeekDropPriorCoverage() {
        val source = timing(mapOf("4" to laps(1_000L to row(1))))
        val director = DirectorCoverage()
        val battle = DirectorMoment("4", 2_000, DirectorReason.BATTLE,"16")
        val enabled = setOf(DirectorView.CLOSE_BATTLES)
        assertEquals(DirectorView.CLOSE_BATTLES, director.sample(source, 2_100, null, listOf(battle), enabled).single().view)
        assertTrue(director.sample(source, 2_200, null, emptyList(), emptySet()).isEmpty())
        director.sample(source, 2_300, null, listOf(battle), enabled)
        assertTrue(director.sample(source, 1_999, null, emptyList(), enabled).isEmpty())
    }

    @Test fun predictionAndConfirmedPassBothCarryTheOpponentIntoTheCameraBatch() {
        val source = timing(emptyMap())
        for (kind in OvertakeKind.entries) {
            val events = directorOvertakeMoments(listOf(OvertakeEvent(kind, "16", "4", 2_000)))
            val shots = DirectorCoverage().sample(source, 2_050, null, events, DirectorView.entries.toSet())
            assertEquals(listOf("16","4"), shots.single().drivers)
            val offers = directorCameraCandidates(shots, emptySet(), 2, true) { it }
            assertEquals(listOf("16","4"), directorCameraBatch(offers,2,true) { false }.single().second)
            assertEquals(listOf("4"), directorCameraCandidates(shots, setOf("16"),1,true) { it }.single().second)
        }
    }

    @Test fun simultaneousBattlesSurviveAChangeOfLeadAndEndAfterSeparation() {
        val director = DirectorCoverage()
        val enabled = setOf(DirectorView.BATTLE_PAIR,DirectorView.OVERTAKES)
        val t = timing(emptyMap())
        fun frame(time: Long, gap: Int, reverse: Boolean = false): OvertakeFrame {
            val ids = if (reverse) listOf("16","4","14","10") else listOf("4","16","14","10")
            return OvertakeFrame(time,ids.mapIndexed { i,id ->
                OvertakeCar(id,i+1,5.9-i/2*0.1-i%2*0.008,if(i%2==1)gap else null,time,true)
            },OvertakeCondition.CLEAR)
        }
        director.sample(t,2_000,frame(2_000,910),emptyList(),enabled)
        val both = director.sample(t,3_050,frame(3_050,600),emptyList(),enabled)
        assertEquals(setOf(listOf("16","4"),listOf("10","14")),both.map { it.drivers }.toSet())
        val confirmed = listOf(DirectorMoment("16",3_100,DirectorReason.OVERTAKE,"4"))
        director.sample(t,3_100,frame(3_100,200,true),confirmed,enabled)
        for (time in 4_000L..20_000L step 1_000L) {
            val active = director.sample(t,time,frame(time,300,true),emptyList(),enabled)
            assertTrue(active.any { it.view == DirectorView.OVERTAKES })
            assertTrue(both.all { initial -> active.any(initial::sameEvent) })
        }
        for(time in 21_000L..23_000L step 1_000L)
            director.sample(t,time,frame(time,3000,true),emptyList(),enabled)
        assertTrue(director.sample(t,23_001,null,emptyList(),enabled).isEmpty())
    }

    @Test fun sixPitsAndTwoOverlappingPairsCanShareNineOnboards() {
        val pits = (1..6).map { DirectorPitVisit(it.toString(), 1_000L + it) }
        val chosen = directorPitBatch(pits,pits.mapTo(hashSetOf()) { it.driver },emptySet(),9)
        assertEquals(pits,chosen)
        assertEquals(pits.take(1),directorPitBatch(pits,emptySet(),emptySet(),9))
        assertEquals(pits.take(1),directorPitBatch(pits,emptySet(),emptySet(),1))
        assertEquals(pits.takeLast(2),directorPitBatch(pits,setOf("5","6"),emptySet(),9))
        val shots = listOf(DirectorShot(DirectorView.OVERTAKES,listOf("7","8"),1_002L),
            DirectorShot(DirectorView.BATTLE_PAIR,listOf("8","9"),1_003L))
        val pending = pits.mapTo(hashSetOf()) { it.driver }
        assertEquals(3,directorEventSlots(9,emptySet(),shots,pending))
        assertEquals(4,directorEventSlots(9,emptySet(),shots,pending-"1"+"7"))
        val urgent = DirectorShot(DirectorView.INCIDENT,listOf("14","16"),2_000L)
        assertEquals(2,directorEventSlots(5,emptySet(),listOf(urgent),pending))
        val missing = directorCameraCandidates(shots,chosen.map { it.driver }.toSet(),3,true) { it }
        val batch = directorCameraBatch(missing,3,true) { false }
        assertEquals(listOf("7","8","9"),batch.flatMap { it.second })
        assertEquals(listOf("7","8"),directorCameraBatch(missing,2,true) { false }.flatMap { it.second })
    }

    @Test fun incidentCorrelatesLaterYellowAndNamedCarsWithoutTreatingTurnAsOpponent() {
        val director = DirectorCoverage()
        val t = timing(mapOf("14" to laps(1_000L to row(1), 2_000L to row(1,stopped=true,retired=true))),
            TrackFlags(listOf(SectorFlag(3_000,1,2)),emptyList()),tracks = mapOf("14" to position(30f)))
        val enabled = setOf(DirectorView.INCIDENT)
        val event = directorTimingMoments(t.laps.getValue("14"),"14",1_000,2_100)
        assertEquals(DirectorReason.INCIDENT,event.single().reason)
        assertTrue(director.sample(t,2_100,null,event,enabled).isEmpty())
        assertEquals(listOf("14"),director.sample(t,3_050,null,emptyList(),enabled).single().drivers)
        val cars = directorControlEvent(JSONObject().put("Message",
            "INCIDENT BETWEEN CARS 4 (NOR) AND 16 (LEC) AT TURN 7"),3_200)!!
        assertEquals(listOf("16"),cars.others)
        val named = timing(emptyMap()).apply { directorControl = listOf(cars) }
        assertEquals(listOf("4","16"),DirectorCoverage().sample(named,3_250,null,emptyList(),enabled).single().drivers)
        for(time in 4_000L..24_000L step 1_000L) director.sample(t,time,null,emptyList(),enabled)
        assertTrue(director.sample(t,24_001,null,emptyList(),enabled).isEmpty())
    }

    @Test fun onlyTemporarySilentOnboardsGiveUpDecoderSpace() {
        val desired = mapOf("main" to 1080,"audio" to 1080,"manual" to 1080,"pinned" to 1080,
            "a" to 1080,"b" to 270,"c" to 0)
        assertEquals(mapOf("a" to 540,"b" to 270,"c" to 540),
            directorRenditions(desired,desired.keys-"manual",setOf("pinned"),"main","audio"))
    }
}
