package app.grandvisor

import app.grandvisor.cast.CastMotionReceipt
import app.grandvisor.cast.CastScenePulse
import app.grandvisor.cast.CastTimingWorker
import app.grandvisor.cast.local.ReceiverDecoderReceipt
import app.grandvisor.cast.local.ReceiverProgrammeWindow
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CameraPublicationTest {
    @Test fun naturalDirectorMotionExportsOnlyTheOwningReceiverRevisionOnce() {
        for (route in listOf(CameraPlaybackOwner.GRANDVISOR_CAST, CameraPlaybackOwner.GOOGLE_CAST)) {
            val decision = CameraDecision { _, _ -> -1 }
            val signal = System.nanoTime() - 1_000_000L
            assertTrue(decision.begin(11,7,signal,2,2,route))
            val request = requireNotNull(decision.current(11,7))
            val receiver = Any()
            val publication = CameraPublication(request,emptyList(),receiver,naturalDirectorDrivers=setOf("44","4"))
            assertTrue(publication.dispatch("load",2,signal+20))
            assertNull(publication.receive("old",2,signal+30))
            assertNull(publication.receive("load",1,signal+30))
            assertNull(publication.takeNaturalDirectorMotion())
            val resource = "ee05f417-5076-43d7-a50f-4ecfc61ddf0e"
            val video = app.grandvisor.cast.local.ReceiverVideoRead(7, 100, 400, resource)
            val origins = (1..2).map { lane -> PairedCameraOrigin(resource, 3,
                app.grandvisor.tiled.F1DashFeedCapture.SourceRead(lane, 10L+lane, 300, signal+2, signal+18)) }
            val acquisition = PairedDirectorAcquisition(video, mapOf("4" to 1, "44" to 2), origins)
            assertNull(acquisition.copy(origins = origins.take(1)).matchedOrigins(listOf("4","44"), signal, signal+20))
            assertNull(acquisition.copy(video = video.copy(relayResourceId = null))
                .matchedOrigins(listOf("4","44"), signal, signal+20))
            assertNull(acquisition.matchedOrigins(listOf("4","44"), signal, signal+17))
            assertEquals(40L,publication.receive("load",2,signal+40,acquisition))
            assertTrue(publication.ownsReceiver(receiver))
            assertFalse(publication.ownsReceiver(Any()))
            val evidence = requireNotNull(publication.takeNaturalDirectorMotion())
            assertEquals(request.id,evidence.getLong("request"))
            assertEquals(signal,evidence.getLong("detectedNs"))
            assertEquals(signal+20,evidence.getLong("senderDispatchNs"))
            assertEquals("4,44",evidence.getString("drivers"))
            assertEquals("RECEIVER_MOTION_UPPER_BOUND",evidence.getString("evidence"))
            if (route == CameraPlaybackOwner.GRANDVISOR_CAST) {
                assertEquals(2,evidence.getJSONArray("originReads").length())
                assertFalse(evidence.getJSONObject("videoRead").has("relayResourceId"))
            } else assertFalse(evidence.has("originReads"))
            assertNull(publication.takeNaturalDirectorMotion())
            assertNull(publication.receive("load",2,signal+50))
        }
    }

    @Test fun pairedWireSendRequiresItsStagedRevisionAndCanRetryARefusedSend() {
        val decisions = CameraDecision { _, _ -> -1 }
        val signal = System.nanoTime() - 1_000_000L
        assertTrue(decisions.begin(11,7,signal,2,2,CameraPlaybackOwner.GRANDVISOR_CAST))
        val request = requireNotNull(decisions.current(11,7))
        val publication = CameraPublication(request,listOf(Channel("Main",1),Channel("Car",2)),Any())
        assertFalse(publication.dispatchTo("candidate",0,signal+1) { error("Invalid revision reached the link") })
        assertFalse(publication.dispatchTo("candidate",1,signal+2) {
            assertFalse(publication.needsDispatch())
            false
        })
        assertTrue(publication.needsDispatch())
        assertNull(publication.receive("candidate",1,signal+3))
        assertTrue(publication.dispatchTo("candidate",2,signal+4) { true })
        assertTrue(decisions.begin(11,7,System.nanoTime(),3,2,CameraPlaybackOwner.GRANDVISOR_CAST))
        assertFalse(publication.dispatchTo("candidate",3,System.nanoTime()) { error("Retired request reached the link") })
        assertNull(publication.receive("candidate",2,System.nanoTime()))
    }

    @Test fun preparationAndLoadFailureRetireOnlyTheirExactReceiverRequest() {
        for (route in listOf(CameraPlaybackOwner.GRANDVISOR_CAST, CameraPlaybackOwner.GOOGLE_CAST)) {
            val decision = CameraDecision { _, _ -> -1 }
            fun publication(): CameraPublication {
                assertTrue(decision.begin(11, 7, System.nanoTime(), 3, 2, route))
                return CameraPublication(requireNotNull(decision.current(11, 7)), emptyList(), Any())
            }
            val failedPreparation = publication()
            failedPreparation.retireUnsent()
            assertFalse(failedPreparation.request.current())

            val staged = publication()
            assertTrue(staged.dispatch("replacement", 2, System.nanoTime()))
            failedPreparation.retireUnsent()
            staged.retireUnsent()
            staged.expireDispatch("incumbent", 2)
            staged.expireDispatch("replacement", 1)
            assertTrue(staged.request.current())
            staged.expireDispatch("replacement", 2)
            assertFalse(staged.request.current())
            assertNull(staged.receive("replacement", 2, System.nanoTime()))

            val newer = publication()
            staged.expireDispatch("replacement", 2)
            assertTrue(newer.request.current())
        }
    }

    @Test fun receiverTeardownRetiresWithdrawnRequestsWithoutRetiringLocalPlayback() {
        for (route in listOf(CameraPlaybackOwner.GRANDVISOR_CAST, CameraPlaybackOwner.GOOGLE_CAST)) {
            val decision = CameraDecision { _, _ -> -1 }
            val signal = System.nanoTime() - 1_000_000L
            assertTrue(decision.begin(11, 7, signal, 3, 2, route))
            val request = requireNotNull(decision.current(11, 7))
            val publication = CameraPublication(request, emptyList(), Any())
            assertTrue(publication.dispatch("load", 1, signal + 1))
            assertTrue(publication.cancelDispatch("load", 1))

            assertSame(request, decision.retireDepartingOutput(remote = true))
            assertFalse(publication.needsDispatch())
            assertNull(publication.receive("load", 1, signal + 2))

            for (local in listOf(CameraPlaybackOwner.CLEAR_ATLAS, CameraPlaybackOwner.PROTECTED_ATLAS)) {
                assertTrue(decision.begin(11, 7, System.nanoTime(), 3, 2, local))
                val localRequest = requireNotNull(decision.current(11, 7))
                assertNull(decision.retireDepartingOutput(remote = true))
                assertTrue(localRequest.current())
            }
        }
    }

    @Test fun pairedReplacementFinishesOnlyFromMovingLanesOnItsOwnLoad() {
        val decisions = CameraDecision { _, _ -> -1 }
        val signal = System.nanoTime() - 1_000_000L
        val receiver = Any()
        val channels = listOf(Channel("Program",1), Channel("Car",2))
        assertTrue(decisions.begin(11,7,signal,3,2,CameraPlaybackOwner.GRANDVISOR_CAST))
        val request = requireNotNull(decisions.current(11,7))
        val publication = CameraPublication(request,channels,receiver)
        assertTrue(publication.dispatch("candidate",3,signal+30))
        val video = app.grandvisor.cast.local.ReceiverVideoRead(19, 99, 500,
            "ee05f417-5076-43d7-a50f-4ecfc61ddf0e")
        val origin = PairedCameraOrigin(requireNotNull(video.relayResourceId), 2,
            app.grandvisor.tiled.F1DashFeedCapture.SourceRead(1, 9, 400, signal+5, signal+25))
        var served = emptyList<PairedCameraOrigin>()
        val replacement = PairedCameraReplacement(publication,"candidate",3,"4:0,7:1",
            relayOrigins = { resource -> served.filter { it.fragmentId == resource } })
        val window = ReceiverProgrammeWindow()
        fun sample(load: String, n: Int, lanes: String) = window.observe(receiver,
            ReceiverDecoderReceipt(load,9,1,100L+n,1,n,0),100L+n,
            JSONObject().put("ptsUs",n*40_000L).put("decoderSerial",1).put("breaks",0)
                .put("audible", true).put("dropsAudio", 0).put("sinkErrors", 0).put("trackEvents", 1)
                .put("sourceRevision",1).put("frameGeneration",1).put("lanes",lanes).put("videoRead",video.json()))

        sample("incumbent",1,"4:0,7:1")
        sample("incumbent",2,"4:0,7:1")
        assertNull(replacement.receive(receiver,7,channels,window,102,signal+100,9))
        sample("candidate",3,"4:0,7:0")
        sample("candidate",4,"4:0,7:0")
        assertNull(replacement.receive(receiver,7,channels,window,104,signal+200,9))
        sample("candidate",5,"4:0,7:1")
        assertNull(replacement.receive(receiver,7,channels,window,105,signal+300,9))
        served = listOf(origin.copy(fragmentId = "another"), origin,
            origin.copy(read = origin.read.copy(beginNs = signal-1)))
        sample("candidate",6,"4:0,7:1")
        assertNull(replacement.receive(Any(),7,channels,window,106,signal+400,9))
        assertNull(replacement.receive(receiver,8,channels,window,106,signal+400,9))
        assertEquals(signal+700_000_000L,request.deadline)
        assertNull(replacement.receive(receiver,7,channels,window,106,signal+400,0))
        assertEquals(PairedCameraReplacement.Evidence(400L, true, 3L, video, origin),
            replacement.receive(receiver,7,channels,window,106,signal+400,9))
        assertFalse(request.current())
    }

    @Test fun retiredPreparationCancelsItsUnsentIntentAndKeepsANewerManualEdit() {
        val decisions = CameraDecision { _, _ -> -1 }
        val route = CameraPlaybackOwner.GRANDVISOR_CAST
        fun automatic(): CameraPublication {
            assertTrue(decisions.begin(11,7,System.nanoTime(),2,route=route))
            return CameraPublication(requireNotNull(decisions.current(11,7)),listOf(Channel("Car",2)),Any())
        }
        val cancelled = automatic()
        cancelled.retire()
        assertFalse(cancelled.request.current())
        assertEquals(false,decisions.lastTerminal?.submitted)

        val superseded = automatic()
        assertTrue(decisions.begin(11,7,System.nanoTime(),3,route=route))
        val manual = requireNotNull(decisions.current(11,7))
        superseded.retire()
        assertTrue(manual.current())
    }

    @Test fun staleCallbacksCannotAttachToEquivalentManualOrDirectorSelection() {
        for (priority in 2..3) {
            val d = CameraDecision { _,_ -> -1 }
            val channels = listOf(Channel("Main",1), Channel("Car",2))
            val receiver = Any()
            val now = System.nanoTime() - 1_000_000L
            assertTrue(d.begin(11,7,now,priority,route=CameraPlaybackOwner.GRANDVISOR_CAST))
            val pub = CameraPublication(requireNotNull(d.current(11,7)),channels,receiver)
            assertTrue(pub.matches(11,7,channels,receiver))
            assertFalse(pub.matches(11,8,channels,receiver))
            assertFalse(pub.matches(11,7,channels,Any()))
            assertFalse(pub.matches(11,7,channels.reversed(),receiver))
            assertTrue(pub.dispatch("load",3,now+500))
            assertFalse(pub.dispatch("other",4,now+600))
            assertTrue(pub.dispatch("load",4,now+700))
            assertNull(pub.receive("load",3,now+800))
            assertNull(pub.receive("load",4,now+600))
            assertTrue(d.begin(11,7,System.nanoTime(),priority,route=CameraPlaybackOwner.GRANDVISOR_CAST))
            assertNull(pub.receive("load",4,now+900))
            assertFalse(pub.matches(11,7,channels,receiver))
        }
    }

    @Test fun originalSignalSurvivesRetryAndOnlyOneReceiverReceiptCounts() {
        val d = CameraDecision { _,_ -> -1 }
        val now = System.nanoTime() - 1_000_000L
        assertTrue(d.begin(11,7,now,2,route=CameraPlaybackOwner.GOOGLE_CAST))
        val pub = CameraPublication(requireNotNull(d.current(11,7)),listOf(Channel("Car",2)),Any())
        assertTrue(pub.dispatch("load",1,now+10))
        assertTrue(pub.dispatch("load",2,now+25))
        assertEquals(60L,pub.receive("load",2,now+60))
        assertEquals(true,d.lastTerminal?.submitted)
        assertNull(pub.receive("load",2,now+61))
        assertFalse(pub.dispatch("load",3,now+70))
    }

    @Test fun expiredLayoutCannotExtendItsWaitOrRetireANewerDispatch() {
        val d = CameraDecision { _,_ -> -1 }
        val now = System.nanoTime() - 1_000_000L
        assertTrue(d.begin(11,7,now,3,route=CameraPlaybackOwner.GRANDVISOR_CAST))
        val pub = CameraPublication(requireNotNull(d.current(11,7)),listOf(Channel("Car",2)),Any())
        assertTrue(pub.dispatch("load",1,now+10))
        assertTrue(pub.dispatch("load",2,now+20))
        pub.expireDispatch("load",1)
        pub.expireDispatch("prior-load",2)
        assertTrue(pub.request.current())
        pub.expireDispatch("load",2)
        assertFalse(pub.request.current())
        assertFalse(pub.needsDispatch())
        assertFalse(pub.dispatch("load",3,now+30))
        assertNull(pub.receive("load",2,now+40))
    }

    @Test fun lateSendFailureCannotCancelNewRevision() {
        val gate = CastMotionReceipt()
        val receiver = Any()
        gate.request(receiver,"a",1,2,100)
        gate.request(receiver,"a",2,2,110)
        assertEquals(2L,gate.retryRevision(receiver,"a",5000))
        assertNull(gate.retryRevision(Any(),"a",5000))
        assertNull(gate.retryRevision(receiver,"b",5000))
        assertNull(gate.retryRevision(receiver,"a",15111))
        assertFalse(gate.cancelPending(1))
        assertTrue(gate.cancelPending(2))
        assertFalse(gate.cancelPending(2))
    }

    @Test fun failedCastRevisionIsWithdrawnInRustBeforeItsRetry() {
        for (route in listOf(CameraPlaybackOwner.GRANDVISOR_CAST, CameraPlaybackOwner.GOOGLE_CAST)) {
            val steps = mutableListOf<List<Long>>()
            val decision = CameraDecision { state, event ->
                if (event[0] == 1L) {
                    state[1] = event[2]
                    state[2] = event[3]
                    state[3] = event[5]
                    state[4] = event[5] + 700_000_000L
                } else steps += listOf(event[0], event[5], event[6], event[7])
                0
            }
            val now = System.nanoTime() - 1_000_000L
            assertTrue(decision.begin(11,7,now,3,route=route))
            val request = requireNotNull(decision.current(11,7))
            val publication = CameraPublication(request,listOf(Channel("Car",2)),Any())
            assertTrue(publication.dispatch("load",1,now+10))
            publication.cancelDispatch("wrong load",1)
            assertFalse(publication.needsDispatch())
            publication.cancelDispatch("load",1)
            assertTrue(publication.needsDispatch())
            assertFalse(request.finishRevision(1,remote=true,observedNs=now+20))
            assertNull(publication.receive("load",1,now+20))
            assertFalse(publication.dispatch("load",1,now+25))
            assertTrue(publication.dispatch("load",2,now+30))
            publication.expireDispatch("load",1)
            assertEquals(now+700_000_000L,request.deadline)
            assertEquals(40L,publication.receive("load",2,now+40))
            assertEquals(listOf(9L to 1L,12L to 1L,9L to 2L,10L to 2L)
                .map { (op,revision) -> listOf(op,route.wire,revision,11L) },steps)
        }
    }

    @Test fun onlyOneFailedSendWakesTheSenderWithinTheOriginalCameraDeadline() {
        val decision = CameraDecision { _, _ -> -1 }
        val signal = System.nanoTime() - 1_000_000L
        val channels = listOf(Channel("Car",2))
        assertTrue(decision.begin(11,7,signal,3,route=CameraPlaybackOwner.GOOGLE_CAST))
        val request = requireNotNull(decision.current(11,7))
        val publication = CameraPublication(request, channels, Any())
        assertFalse(publication.takeEarlyRetry(signal+5))
        assertTrue(publication.dispatch("load",1,signal+10))
        assertFalse(publication.cancelDispatch("superseded load",1))
        assertFalse(publication.takeEarlyRetry(signal+15))
        assertTrue(publication.cancelDispatch("load",1))
        assertFalse(publication.takeEarlyRetry(signal+9))
        assertTrue(publication.takeEarlyRetry(signal+20))
        assertTrue(publication.dispatch("load",2,signal+30))
        assertTrue(publication.cancelDispatch("load",2))
        assertFalse(publication.takeEarlyRetry(signal+40))
        assertTrue(publication.needsDispatch())

        assertTrue(decision.begin(11,7,signal,3,route=CameraPlaybackOwner.GOOGLE_CAST))
        val late = CameraPublication(requireNotNull(decision.current(11,7)), channels, Any())
        assertTrue(late.dispatch("load",3,signal+50))
        assertTrue(late.cancelDispatch("load",3))
        assertFalse(late.takeEarlyRetry(late.request.deadline))
        assertTrue(late.needsDispatch())
    }

    @Test fun wakeBeforeOrDuringWaitNeverAdvancesWarningOrTelemetry() = runBlocking {
        var now = 10L
        val pulse = CastScenePulse { now }
        val changes = MutableStateFlow(0L)
        assertTrue(pulse.timingDue(500))
        assertTrue(pulse.refreshDue())
        val waiting = async(start=CoroutineStart.UNDISPATCHED) { pulse.await(changes,0L) }
        changes.value++
        withTimeout(2_000L) {
            assertTrue(waiting.await())
            assertTrue(pulse.await(changes,0L))
        }
        repeat(300) {
            assertFalse(pulse.refreshDue())
            assertFalse(pulse.timingDue(500))
            assertFalse(pulse.warningDue())
        }
        now+=500
        assertTrue(pulse.timingDue(500))
        now+=14500
        assertTrue(pulse.refreshDue())
        assertTrue(pulse.warningDue())
        assertFalse(pulse.warningDue())
    }

    @Test fun directorObservationRebasesTheLayoutRefreshWithoutMakingTimingDue() {
        var now = 100L
        val pulse = CastScenePulse { now }
        assertTrue(pulse.timingDue(5_000))
        assertTrue(pulse.refreshDue())
        now = 300
        pulse.restartRefresh(1_000L)
        now = 1_299
        assertFalse(pulse.refreshDue(1_000L))
        now = 1_300
        assertTrue(pulse.refreshDue(1_000L))
        assertFalse(pulse.timingDue(5_000))
    }

    @Test fun sceneWakesWhileTimingSamplingIsSuspendedAndWaitingTicksCoalesce() = runBlocking {
        val first = CompletableDeferred<Unit>()
        val finishFirst = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        val unexpected = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        var samples = 0
        val worker = CastTimingWorker(this, { closed.complete(Unit) }) {
            when (++samples) {
                1 -> { first.complete(Unit); finishFirst.await() }
                2 -> second.complete(Unit)
                else -> unexpected.complete(Unit)
            }
        }
        try {
            worker.request()
            withTimeout(1_000L) { first.await() }
            val revisions = MutableStateFlow(0L)
            val pulse = CastScenePulse { 0L }
            pulse.timingDue(5_000L)
            val scene = async(start = CoroutineStart.UNDISPATCHED) { pulse.await(revisions, 0L) }
            repeat(32) { worker.request() }
            revisions.value++
            withTimeout(2_000L) { assertTrue(scene.await()) }
            assertFalse(finishFirst.isCompleted)
            assertEquals(1, samples)
            finishFirst.complete(Unit)
            withTimeout(1_000L) { second.await() }
            assertNull(withTimeoutOrNull(100L) { unexpected.await() })
        } finally {
            worker.cancel()
        }
        withTimeout(1_000L) { closed.await() }
    }

    @Test fun retiredSceneClosesItsTimingSamplerAfterTheActiveSampleDrains() = runBlocking {
        val sampling = CompletableDeferred<Unit>()
        val drained = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val worker = CastTimingWorker(this, { closed.complete(Unit) }) {
            sampling.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cancelled.complete(Unit)
                    drained.await()
                }
            }
        }
        try {
            worker.request()
            withTimeout(1_000L) { sampling.await() }
            worker.request()
            worker.cancel()
            withTimeout(1_000L) { cancelled.await() }
            assertFalse(closed.isCompleted)
        } finally {
            drained.complete(Unit)
            worker.cancel()
        }
        withTimeout(1_000L) { closed.await() }
    }
}
