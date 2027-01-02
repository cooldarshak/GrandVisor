package app.grandvisor

import app.grandvisor.cast.local.ReceiverDecoderReceipt
import app.grandvisor.cast.local.ReceiverProgrammeWindow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorCoverageTest {
    @Test fun retainedDirectorUsesReadyLanesAcrossEventsWithoutWaitingForColdPeers() {
        val shots = listOf(
            DirectorShot(DirectorView.PREDICTOR,listOf("4"),1_000L),
            DirectorShot(DirectorView.INCIDENT,listOf("14","31"),1_040L),
            DirectorShot(DirectorView.PIT_STOPS,listOf("63"),1_080L),
        )
        val available = mapOf("4" to 3,"31" to 2,"63" to 1)
        val selected = retainedDirectorCameras(shots,emptySet(),available,3)
        assertEquals(setOf("4","31","63"),selected.keys)
        assertEquals(listOf("31"),retainedDirectorCameras(shots,emptySet(),available,1).keys.toList())
        assertEquals(setOf("4","63"),retainedDirectorCameras(shots,setOf("31"),available,3).keys)
        assertEquals(2,retainedDirectorCameras(shots,emptySet(),available + ("63" to 3),3).size)
        assertTrue(retainedDirectorCameras(shots,emptySet(),available,0).isEmpty())
    }

    @Test fun injectedEventCannotSupplyNaturalReceiptForIdenticalLaterKey() {
        val coverage = DirectorEventCoverage()
        val route = CameraOutput(CameraOutput.Route.PHONE,false,false,false)
        val key = DirectorEventCoverage.Key(DirectorView.PREDICTOR,1_000L,listOf("4"))
        val evidence = DirectorEventCoverage.Evidence.LOCAL_SUBMISSION
        coverage.sampleOwned(2,route,1_000L,setOf(key),emptySet(),evidence,null,injected = true) {}
        assertNotNull(coverage.signalNs(2,route,key))
        assertNull(coverage.signalNs(2,route,key.view.name,setOf("4"),naturalOnly = true))
        val ends = mutableListOf<DirectorEventCoverage.Result>()
        coverage.sampleOwned(2,route,1_100L,setOf(key),emptySet(),evidence,null,report = ends::add)
        assertEquals("DISCONTINUITY", ends.single().reason)
        assertTrue(ends.single().injected)
        assertNotNull(coverage.signalNs(2,route,key.view.name,setOf("4"),naturalOnly = true))
        val cutoff = mutableListOf<DirectorEventCoverage.Result>()
        coverage.cutoff(cutoff::add)
        assertFalse(cutoff.single().injected)
    }

    @Test fun overlappingReceiverEventsKeepDistinctOriginalSignalBindings() {
        val coverage = DirectorEventCoverage()
        val route = CameraOutput(CameraOutput.Route.GOOGLE,false,false,true)
        val receiver = DirectorEventCoverage.ReceiverOwner(Any(),"load")
        val first = DirectorEventCoverage.Key(DirectorView.PREDICTOR,1_000L,listOf("4"))
        val later = first.copy(utc = 1_100L)
        fun sample(utc: Long, keys: Set<DirectorEventCoverage.Key>) = coverage.sampleOwned(2,route,utc,keys,
            emptySet(),DirectorEventCoverage.Evidence.RECEIVER_DRAW,receiver) {}
        sample(1_000L,setOf(first))
        val original = requireNotNull(coverage.signalNs(2,route,first,currentReceiver = receiver))
        assertNull(coverage.signalNs(2,route,first))
        assertNull(coverage.signalNs(2,route,first,currentReceiver = receiver.copy(playbackId = "new-load")))
        assertNull(coverage.signalNs(2,route,first,currentReceiver = receiver.copy(connection = Any())))
        sample(1_100L,setOf(first,later))
        assertNull(coverage.signalNs(2,route,DirectorView.PREDICTOR.name,setOf("4"),currentReceiver = receiver))
        assertEquals(original,coverage.signalNs(2,route,first,currentReceiver = receiver))
        assertTrue(coverage.signalNs(2,route,later,currentReceiver = receiver) != null)
        assertNull(coverage.signalNs(3,route,first,currentReceiver = receiver))
    }

    @Test fun receiverSignalRequiresCurrentLoadAndConnectionOnBothCastRoutes() {
        val key = DirectorEventCoverage.Key(DirectorView.PIT_STOPS, 1_000L, listOf("4"))
        for (kind in listOf(CameraOutput.Route.GRANDVISOR, CameraOutput.Route.GOOGLE)) {
            val coverage = DirectorEventCoverage()
            val route = CameraOutput(kind, false, false, true)
            val owner = DirectorEventCoverage.ReceiverOwner(Any(), "load")
            coverage.sampleOwned(2, route, 1_000L, setOf(key), emptySet(),
                DirectorEventCoverage.Evidence.OBSERVE_ONLY, owner) {}
            assertNotNull(coverage.signalNs(2, route, key, currentReceiver = owner))
            assertNull(coverage.signalNs(2, route, key, currentReceiver = owner.copy(playbackId = "next")))
            assertNull(coverage.waitMillis(2, route, key.view.name, setOf("4"), System.nanoTime(),
                owner.copy(connection = Any())))
        }
    }

    @Test fun pairedDwellStartsOnlyWithMatchingMotionAndSurvivesSetupTimeout() {
        val clock=DirectorReceiverClock(8500)
        clock.expect(8)
        assertFalse(clock.accept(8000,8))
        assertFalse(clock.motion(8200,7))
        assertFalse(clock.visible)
        assertTrue(clock.motion(9000,8))
        assertTrue(clock.current(68000))
        assertFalse(clock.motion(10000,8))
        val early=DirectorReceiverClock(1000)
        early.expect(1)
        assertFalse(early.motion(800,1))
        assertTrue(early.accept(900,1))
        val load=DirectorReceiverClock(8500)
        assertFalse(load.accept(8000,null))
        assertFalse(load.motion(9000,null,7999))
        assertTrue(load.motion(9000,null,8700))
        val missing=DirectorReceiverClock(8500)
        assertFalse(missing.accept(8000,null))
        assertFalse(missing.current(13000))
    }

    @Test fun pairedDirectorUsesExactMovingReceiptTimeEvenWhenSubmissionArrivesLater() {
        val decisions = CameraDecision { _, _ -> -1 }
        val selected = System.nanoTime() - 2_000_000L
        assertTrue(decisions.begin(41,5,selected,2,2,CameraPlaybackOwner.GRANDVISOR_CAST))
        val request = requireNotNull(decisions.current(41,5))
        val publication = CameraPublication(request,listOf(Channel("Main",1)),Any())
        val clock = DirectorReceiverClock(2_000L)
        assertTrue(publication.dispatch("load",1,selected+100))
        clock.expect(1)
        assertFalse(clock.motion(100,1,receivedNs=selected+700))
        assertNull(clock.motionReceiptNs(1))
        assertTrue(publication.dispatch("load",2,selected+800))
        clock.expect(2)
        assertFalse(clock.accept(150,1))
        assertFalse(clock.motion(200,1,receivedNs=selected+900))
        assertFalse(clock.motion(300,2,receivedNs=selected+1_000))
        assertNull(clock.motionReceiptNs(2))
        assertTrue(clock.accept(600,2))
        assertNull(clock.motionReceiptNs(1))
        val received = requireNotNull(clock.motionReceiptNs(2))
        assertEquals(1_000L,publication.receive("load",2,received))
        assertEquals(selected+700_000_000L,request.deadline)
        assertNull(publication.receive("load",2,received))
    }

    @Test fun pairedReplacementPreservesOriginalDeadlineAndNeedsMotionAfterTheCurrentLoadRenders() {
        val decisions = CameraDecision { _, _ -> -1 }
        val requestedNs = System.nanoTime() - 900_000_000L
        val peer = Any()
        val channels = listOf(Channel("Main",1))
        assertTrue(decisions.begin(41,5,requestedNs,2,2,CameraPlaybackOwner.GRANDVISOR_CAST))
        val request = requireNotNull(decisions.current(41,5))
        val publication = CameraPublication(request,channels,peer)
        val receiver = ReceiverProgrammeWindow()
        val clock = DirectorReceiverClock(2_000L)
        val lanes = "1:0,9:1"
        val revision = 71L
        assertTrue(publication.dispatch("replacement",revision,requestedNs+750_000_000L))
        assertNull(publication.receive("previous",revision,requestedNs+780_000_000L))
        assertFalse(clock.accept(100,null))
        assertFalse(clock.motion(120,null,90,receivedNs=requestedNs+820_000_000L))

        fun sample(at: Long, frames: Int): Long? = receiver.observe(peer,
            ReceiverDecoderReceipt("replacement",6,1,at,1,frames,0),at,JSONObject()
                .put("ptsUs",frames*20_000L).put("decoderSerial",1).put("breaks",0)
                .put("sourceRevision",7).put("frameGeneration",4).put("lanes",lanes))
        assertNull(sample(120,1))
        val firstAt = requireNotNull(sample(140,2))
        assertTrue(receiver.matchesScene(lanes))
        assertFalse(receiver.matchesScene("1:0,10:1"))
        assertFalse(publication.matches(41,5,channels,Any()))
        assertTrue(clock.motion(140,null,firstAt,receivedNs=requestedNs+850_000_000L))
        assertEquals(requestedNs+700_000_000L,request.deadline)
        assertEquals(850_000_000L,publication.receive("replacement",revision,requireNotNull(clock.motionReceiptNs(null))))
    }

    @Test fun replayContinuesOnlyAfterAnOwnedPartialSubmissionWithinTheOriginalWindow() {
        val receipt=org.json.JSONObject().put("a6",org.json.JSONObject().put("controller","DIRECTOR"))
            .put("outcome","MOVING_REQUESTED_ATLAS").put("requestedSources",org.json.JSONArray().put("main").put("1"))
        fun tick(op:String,shown:Set<String>,ns:Long=2000000000L)=
            continueDirectorReplay(op,setOf("1","2"),shown,receipt,ns)
        assertTrue(tick("DIRECTOR_PIT",setOf("1")))
        assertTrue(tick("DIRECTOR_PAIRS",setOf("1")))
        assertFalse(tick("DIRECTOR_PIT",setOf("1","2")))
        assertFalse(tick("DIRECTOR_PIT",setOf("8")))
        assertFalse(tick("DIRECTOR_PIT",setOf("1"),15000000000L))
        assertFalse(tick("DIRECTOR_NATURAL",setOf("1")))
        receipt.getJSONObject("a6").put("controller","PICKER")
        assertFalse(tick("DIRECTOR_PAIRS",setOf("1")))
    }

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
        val shot = DirectorShot(DirectorView.OVERTAKES, listOf("4", "16"), 1_000L)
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

    @Test fun injectedReplayUsesPlaybackTimeEvenBeforeLightsOutWithoutChangingNaturalEligibility() {
        val archive = SessionTiming("Race", racers, emptyMap(), emptyMap(), outline, true,
            emptyList(), 1_000L, startedUtc = 100_000L)
        val stamp = 57_000L
        val signal = DirectorMoment("4", stamp, DirectorReason.BATTLE, "16")
        fun natural() = DirectorCoverage().sample(archive, stamp, null, listOf(signal), setOf(DirectorView.PREDICTOR))
        assertTrue(natural().isEmpty())
        val replay = A12DirectorReplay(archive, "DIRECTOR_REPLAY", listOf("4"), stamp, "16")
        val shot = replay.shots(stamp, DirectorView.PREDICTOR).single()
        assertEquals(listOf("4"), shot.drivers)
        assertEquals(stamp, shot.utc)
        assertEquals(shot, replay.shots(stamp + 100L, DirectorView.PREDICTOR).single())
        assertTrue(natural().isEmpty())
        val stale = A12DirectorReplay(archive, "DIRECTOR_STALE", listOf("4"), stamp, "16")
        assertTrue(stale.shots(stamp, DirectorView.PREDICTOR).isEmpty())
    }

    @Test fun injectedEventsKeepBothPairsAndCorroborateOnlyTheSelectedIncident() {
        val archive = timing(emptyMap()).apply {
            archivePartial = true
            directorControl = listOf(DirectorControlEvent(900L, "16", "Unrelated incident"))
        }
        val drivers = listOf("4", "16", "30", "10")
        val pairs = A12DirectorReplay(archive, "DIRECTOR_PAIRS", drivers, 1_000L)
        assertEquals(drivers.chunked(2).toSet(),
            pairs.shots(1_000L, DirectorView.OVERTAKES).map { it.drivers }.toSet())
        val pass = A12DirectorReplay(archive, "DIRECTOR_PASS", drivers.take(2), 1_000L)
        assertEquals(drivers.take(2), pass.shots(1_000L, DirectorView.OVERTAKES).single().drivers)
        val incident = A12DirectorReplay(archive, "DIRECTOR_INCIDENT", listOf("4"), 1_000L)
        assertEquals(listOf("4"), incident.shots(1_000L, DirectorView.INCIDENT).single().drivers)
        assertTrue(archive.archivePartial)
        assertEquals("16", archive.directorControl.single().driver)
        val pit = A12DirectorReplay(archive, "DIRECTOR_PIT", drivers.take(2), 1_000L)
        assertEquals(listOf(DirectorPitVisit("4", 1_000L), DirectorPitVisit("16", 1_000L)), pit.pits?.visits)
    }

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
        val battle = DirectorShot(DirectorView.PREDICTOR,listOf("10"), 500L)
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
        val battle = DirectorShot(DirectorView.OVERTAKES, listOf("23","16"), 1_000L)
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

    @Test fun pairedReceiverShowsTheReadyMemberThenKeepsItInThePartnerReplacement() {
        val shot = DirectorShot(DirectorView.OVERTAKES, listOf("23", "16"), 1_000L)
        val cold = DirectorShot(DirectorView.INCIDENT, listOf("44"), 700L)
        val ready = requireNotNull(pairedDirectorCut(listOf(cold, shot), emptySet(), mapOf("16" to 2),
            null, emptySet(), setOf("81"), room = 3))
        assertEquals(shot, ready.shot)
        assertEquals(mapOf("16" to 2), ready.ready)
        assertTrue(ready.replacement.isEmpty())

        val later = requireNotNull(pairedDirectorCut(listOf(shot), emptySet(), mapOf("16" to 2),
            shot, setOf("16"), setOf("81"), room = 3))
        assertTrue(later.ready.isEmpty())
        assertEquals(listOf("23", "16"), later.replacement)
        assertEquals(null, pairedDirectorCut(listOf(shot), emptySet(), mapOf("16" to 2),
            shot, setOf("16"), setOf("81"), room = 2))

        val competing = DirectorShot(DirectorView.OVERTAKES, listOf("55", "10"), 1_100L)
        val uninterrupted = requireNotNull(pairedDirectorCut(listOf(competing, shot), emptySet(),
            mapOf("16" to 2, "55" to 3), shot, setOf("16"), emptySet(), room = 2))
        assertEquals(shot, uninterrupted.shot)
        assertEquals(listOf("23", "16"), uninterrupted.replacement)
        val urgent = requireNotNull(pairedDirectorCut(listOf(shot, cold), emptySet(),
            mapOf("16" to 2, "44" to 3), shot, setOf("16"), emptySet(), room = 2))
        assertEquals(cold, urgent.shot)
        assertEquals(mapOf("44" to 3), urgent.ready)

        val joined = requireNotNull(pairedDirectorCut(listOf(shot), emptySet(), mapOf("23" to 1, "16" to 2),
            shot, setOf("16"), setOf("16"), room = 2))
        assertEquals(mapOf("16" to 2, "23" to 1), joined.ready)
        assertTrue(joined.replacement.isEmpty())

        val viewerOwned = requireNotNull(pairedDirectorCut(listOf(shot), setOf("23"), mapOf("16" to 2),
            null, emptySet(), emptySet(), room = 1))
        assertEquals(mapOf("16" to 2), viewerOwned.ready)
        assertEquals(null, pairedDirectorCut(emptyList(), emptySet(), mapOf("16" to 2),
            shot, setOf("16"), emptySet(), room = 2))
    }

    @Test fun pairedConfirmationAddsFormerDefenderWithoutReplacingTheChaser() {
        val chaser = DirectorShot(DirectorView.PREDICTOR, listOf("16"), 1_000L, opponent = "4")
        val confirmation = DirectorShot(DirectorView.PREDICTOR, listOf("4"), 1_500L,
            opponent = "16", confirmedUtc = 1_500L, contestUtc = chaser.utc)
        fun cut(shot: DirectorShot, installed: Map<String, Int>, room: Int = 2, prior: DirectorShot? = chaser) =
            pairedDirectorCut(listOf(shot), emptySet(), installed, prior, setOf("16"), emptySet(), room)
        val installed = mapOf("16" to 1, "4" to 2)
        assertEquals(installed, requireNotNull(cut(confirmation, installed)).ready)
        assertEquals(listOf("16", "4"), requireNotNull(cut(confirmation, mapOf("16" to 1))).replacement)
        assertNull(cut(confirmation, installed, room = 1))
        assertEquals(mapOf("4" to 2), requireNotNull(cut(confirmation.copy(contestUtc = 1_200L), installed)).ready)
        assertEquals(mapOf("4" to 2), requireNotNull(cut(confirmation.copy(opponent = "7"), installed)).ready)
        assertEquals(mapOf("4" to 2), requireNotNull(cut(confirmation, installed, prior = null)).ready)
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
        val b = DirectorShot(DirectorView.PREDICTOR, listOf("18"), 2_000) to listOf("18")
        val c = DirectorShot(DirectorView.PIT_EXIT, listOf("4", "16"), 2_000) to listOf("4", "16")
        val ranked = listOf(a, b, c)
        assertEquals(listOf(a, c.first to listOf("16")),
            directorCameraBatch(ranked, 2, true) { it != "18" })
        assertEquals(listOf(a, b, c.first to listOf("16")), directorCameraBatch(ranked, 3, true) { false })
        assertEquals(listOf(a), directorCameraBatch(ranked, 3, false) { true })
        assertEquals(emptyList<Pair<DirectorShot, List<String>>>(), directorCameraBatch(ranked, 0, true) { true })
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
        val views = setOf(DirectorView.PREDICTOR,DirectorView.OVERTAKES)
        val prediction = forecast.sample(source,1_000L,5_000L,1L,views,false)
        assertEquals(DirectorView.PREDICTOR,prediction?.view)
        assertEquals(listOf("16"),prediction?.drivers)
        val pass = forecast.others.single { it.view == DirectorView.PREDICTOR && it.drivers == listOf("4") }
        assertEquals(listOf("4"),pass.drivers)
        assertTrue(pass.utc in 2_200L..2_400L)
        assertNull(forecast.sample(source,1_100L,1_400L,1L,views,false))
        assertEquals(pass,forecast.sample(source,1_800L,3_200L,1L,views,false))
        assertNull(forecast.sample(source,2_600L,5_000L,2L,views,false))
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
        val enabled = setOf(DirectorView.PREDICTOR)
        assertEquals(DirectorView.PREDICTOR, director.sample(source, 2_100, null, listOf(battle), enabled).single().view)
        assertTrue(director.sample(source, 2_200, null, emptyList(), emptySet()).isEmpty())
        director.sample(source, 2_300, null, listOf(battle), enabled)
        assertTrue(director.sample(source, 1_999, null, emptyList(), enabled).isEmpty())
    }

    @Test fun predictionOpensOnlyChaserAndStandaloneConfirmationCoversPair() {
        val source = timing(emptyMap())
        for (kind in OvertakeKind.entries) {
            val events = directorOvertakeMoments(listOf(OvertakeEvent(kind, "16", "4", 2_000)))
            val shots = DirectorCoverage().sample(source, 2_050, null, events, DirectorView.entries.toSet())
            if (kind == OvertakeKind.PREDICTION) {
                assertEquals(listOf("16"),shots.single().drivers)
                assertTrue(shots.single().hasParticipants)
                continue
            }
            assertEquals(listOf("16","4"), shots.single().drivers)
            val offers = directorCameraCandidates(shots, emptySet(), 2, true) { it }
            assertEquals(listOf("16","4"), directorCameraBatch(offers,2,true) { false }.single().second)
            assertEquals(listOf("4"), directorCameraCandidates(shots, setOf("16"),1,true) { it }.single().second)
        }
    }

    @Test fun sixPitsAndTwoOverlappingPairsCanShareNineOnboards() {
        val pits = (1..6).map { DirectorPitVisit(it.toString(), 1_000L + it) }
        val chosen = directorPitBatch(pits,pits.mapTo(hashSetOf()) { it.driver },emptySet(),9)
        assertEquals(pits,chosen)
        assertEquals(pits.take(1),directorPitBatch(pits,emptySet(),emptySet(),9))
        assertEquals(pits.take(1),directorPitBatch(pits,emptySet(),emptySet(),1))
        assertEquals(pits.takeLast(2),directorPitBatch(pits,setOf("5","6"),emptySet(),9))
        val shots = listOf(DirectorShot(DirectorView.OVERTAKES,listOf("7","8"),1_002L),
            DirectorShot(DirectorView.OVERTAKES,listOf("8","9"),1_003L))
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

    @Test fun pendingPitsLetAResidentCameraUseSpareRoomWithoutAdmittingItsColdPartner() {
        val shot = DirectorShot(DirectorView.OVERTAKES, listOf("7", "8"), 1_002L)
        val pendingPits = setOf("1", "2")
        assertEquals(1, directorEventSlots(3, emptySet(), listOf(shot), pendingPits))
        assertEquals(listOf("7"), shot.drivers.filter { driver ->
            directorCandidateWhilePitsPending(shot, driver, pendingPits, prepared = driver == "7")
        })
        assertTrue(directorCandidateWhilePitsPending(shot, "7", emptySet(), prepared = false))
        assertTrue(directorCandidateWhilePitsPending(shot, "8", setOf("8"), prepared = false))
        assertFalse(directorCandidateWhilePitsPending(shot, "7", setOf("8"), prepared = false))
        assertTrue(directorCandidateWhilePitsPending(shot.copy(view = DirectorView.INCIDENT),
            "7", pendingPits, prepared = false))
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

    @Test fun predictorFollowsPassWithIndependentMinutesAndNoDefenderBeforeConfirmation() {
        val tracker = DirectorCoverage()
        val source = timing(emptyMap())
        fun at(now: Long, vararg events: DirectorMoment) =
            tracker.sample(source,now,null,events.toList(),setOf(DirectorView.PREDICTOR)).map { it.drivers.single() }.toSet()
        assertEquals(setOf("16"), at(1000,DirectorMoment("16",1000,DirectorReason.BATTLE,"4")))
        assertEquals(setOf("16"), at(1500,DirectorMoment("10",1500,DirectorReason.OVERTAKE,"4")))
        assertEquals(setOf("16","4"), at(3000,DirectorMoment("16",3000,DirectorReason.OVERTAKE,"4")))
        for (time in 5000L until 61000L step 2000L) assertEquals(setOf("16","4"), at(time))
        assertEquals(setOf("4"), at(61000))
        assertTrue(at(63000).isEmpty())
        val hold = DirectorShotPresentation()
        hold.submitted(4000)
        assertTrue(hold.keepAfterEvent(63999,DirectorView.PREDICTOR))
        assertFalse(hold.keepAfterEvent(64000,DirectorView.PREDICTOR))
    }

    @Test fun delayedPredictionFollowsOnlyItsOpponentDuringTheViewingHold() {
        fun pass(held:Set<String>,opponent:String):List<String> {
            val tracker=DirectorCoverage()
            val source=timing(emptyMap())
            val views=setOf(DirectorView.PREDICTOR)
            tracker.sample(source,1000,null,listOf(DirectorMoment("16",1000,DirectorReason.BATTLE,"4")),views)
            for (time in 3000L..61000L step 2000L)
                tracker.sample(source,time,null,emptyList(),views,held)
            return tracker.sample(source,62000,null,
                listOf(DirectorMoment("16",62000,DirectorReason.OVERTAKE,opponent)),views,held).flatMap { it.drivers }
        }
        assertEquals(listOf("4"),pass(setOf("16"),"4"))
        assertTrue(pass(emptySet(),"4").isEmpty())
        assertTrue(pass(setOf("16"),"1").isEmpty())
    }
}
