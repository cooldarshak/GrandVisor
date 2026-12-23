package app.grandvisor

import java.io.InterruptedIOException
import java.net.ConnectException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class OriginRecoveryGateTest {
    @Test fun probeBodyAndResponseOnlyOutcomesHaveSeparateReceipts() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val report = try {
            outage(gate)
            val responseOnly = gate.acquire(origin, ::observe)
            gate.complete(responseOnly, OriginRecoveryGate.Outcome.REACHABLE, observe())
            outage(gate)
            val refilled = gate.acquire(origin, ::observe)
            val progressed = gate.progressed(refilled, observe())
            assertFalse(progressed.probe)
            gate.complete(progressed, OriginRecoveryGate.Outcome.REACHABLE, observe())
            capture.finish()
        } finally { capture.finish() }
        val effects = report.getJSONObject("originProbeEffectsByRoute")
        assertEquals(2, effects.getInt("PROGRAMME/GRANTED"))
        assertEquals(1, effects.getInt("PROGRAMME/RESPONSE_ONLY"))
        assertEquals(1, effects.getInt("PROGRAMME/BODY_PROGRESS"))
        assertFalse(report.getJSONObject("nativeOriginBodyProgressByRoute").has("PROGRAMME"))
        assertEquals(0, report.getInt("findings"))
    }

    @Test fun candidateRetryWakesOnProgrammeProgressAfterOriginalAdmissionWindow() {
        val now = AtomicLong()
        val gate = OriginRecoveryGate(clockMs=now::get,waitMs=2000,cooldownMs=0)
        outage(gate)
        val active = gate.acquire(origin, ::observe)
        val result = gate.acquire(origin, {
            now.set(3100)
            gate.complete(active,OriginRecoveryGate.Outcome.REACHABLE,observe())
            observe()
        }, priority=OriginRecoveryPriority.PREPARATION,retryAfterTransportFailure=true)
        assertFalse(result.probe)
        assertThrows(OriginAdmissionException::class.java) {
            gate.acquire(origin,{now.addAndGet(2500);observe()},
                priority=OriginRecoveryPriority.PREPARATION,retryAfterTransportFailure=true)
        }
    }

    @Test fun queuedReadAdmittedAfterNewerProbeCanStillReportAnOutage() {
        val gate = OriginRecoveryGate(cooldownMs=0)
        val delayed = gate.acquire(origin, {
            outage(gate)
            val probe = gate.acquire(origin, ::observe)
            gate.complete(probe,OriginRecoveryGate.Outcome.REACHABLE,observe())
            observe()
        })
        gate.complete(delayed,OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,observe())
        assertTrue(gate.acquire(origin, ::observe).probe)
    }

    @Test fun lateSiblingTimeoutDoesNotRestartRecoveredOutage() {
        val gate = OriginRecoveryGate(cooldownMs=0)
        val old = gate.acquire(origin, ::observe)
        outage(gate)
        val probe = gate.acquire(origin, ::observe)
        assertTrue(probe.probe)
        gate.complete(probe, OriginRecoveryGate.Outcome.REACHABLE, observe())
        gate.complete(old, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val fresh = gate.acquire(origin, ::observe)
        assertFalse(fresh.probe)
        gate.complete(fresh, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        assertTrue(gate.acquire(origin, ::observe).probe)
    }

    private val origin = "https://fixture:443"
    private val sequence = AtomicLong()
    private val network = AtomicLong(1)
    private fun observe() = OriginRecoveryGate.Observation(sequence.incrementAndGet(), network.get())
    private fun outage(gate: OriginRecoveryGate) {
        gate.complete(gate.acquire(origin, ::observe), OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
    }

    @Test fun cancellationAfterElectionCannotStrandAProbeOrRequireAnotherObservation() {
        for (throwOnCheck in listOf(true, false)) {
            val gate = OriginRecoveryGate(waitMs = 150L, cooldownMs = 0)
            outage(gate)
            var reads = 0
            var checks = 0
            val thrown = assertThrows(Exception::class.java) {
                gate.acquire(origin, {
                    check(++reads == 1) { "Unexpected second observation" }
                    observe()
                }, cancelled = {
                    if (++checks == 2 && throwOnCheck) throw IllegalStateException("lost owner")
                    checks == 2
                })
            }
            if (throwOnCheck) assertEquals("lost owner", thrown.message)
            else assertTrue(thrown is OriginAdmissionCancelledException)
            assertEquals(1, reads)
            val retry = gate.acquire(origin, ::observe)
            assertTrue(retry.probe)
            gate.complete(retry, OriginRecoveryGate.Outcome.REACHABLE, observe())
            assertFalse(gate.acquire(origin, ::observe).probe)
        }
    }

    @Test fun stalledFirstObservationCannotElectExpiredRequest() {
        val clock = AtomicLong(1)
        val gate = OriginRecoveryGate(clockMs = clock::get, waitMs = 50L, cooldownMs = 0)
        outage(gate)
        val failure = assertThrows(OriginAdmissionException::class.java) {
            gate.acquire(origin, { clock.addAndGet(50L); observe() }, nativeAdmission = true)
        }
        assertEquals(OriginAdmissionReason.DEADLINE, failure.reason)
        assertEquals(0, gate.waitingCount(origin))
        assertTrue(gate.acquire(origin, ::observe).probe)
    }

    @Test fun overloadSuppressesOnlyOptionalWorkAndExpiresOnNetworkReplacement() {
        val clock=AtomicLong(1000)
        val gate=OriginRecoveryGate(clockMs=clock::get,cooldownMs=0)
        val first=gate.acquire(origin,::observe)
        gate.overloaded(first,4000,observe())
        gate.complete(first,OriginRecoveryGate.Outcome.REACHABLE,observe())
        assertThrows(InterruptedIOException::class.java){gate.acquire(origin,::observe,speculative=true)}
        assertFalse(gate.acquire(origin,::observe).probe)
        clock.set(5000)
        assertFalse(gate.acquire(origin,::observe,speculative=true).probe)
        val second=gate.acquire(origin,::observe)
        gate.overloaded(second,10000,observe())
        network.set(2)
        assertFalse(gate.acquire(origin,::observe,speculative=true).probe)
    }

    @Test fun healthyRequestsAreNotSerialized() {
        val gate = OriginRecoveryGate()
        val first = gate.acquire(origin, ::observe)
        val second = gate.acquire(origin, ::observe)
        assertFalse(first.probe); assertFalse(second.probe)
    }

    @Test fun aRetryWithNoHeadersKeepsOneProbeAndQueuesProgrammeAheadOfCandidate() {
        val gate = OriginRecoveryGate(waitMs = 4_000L, cooldownMs = 0L, maxWaiters = 2)
        outage(gate)
        val stuck = gate.acquire(origin, ::observe)
        assertTrue(stuck.probe)
        val pool = Executors.newFixedThreadPool(2)
        fun awaitWaiters(count:Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (gate.waitingCount(origin) != count && System.nanoTime() < deadline) Thread.sleep(2L)
            assertEquals(count, gate.waitingCount(origin))
        }
        try {
            val camera = pool.submit<OriginRecoveryGate.Permit> {
                gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
            }
            awaitWaiters(1)
            val capacity = assertThrows(OriginAdmissionException::class.java) {
                gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
            }
            assertEquals(OriginAdmissionReason.WAITERS_FULL, capacity.reason)
            val programme = pool.submit<OriginRecoveryGate.Permit> {
                gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PROGRAMME)
            }
            awaitWaiters(2)
            assertFalse(programme.isDone)
            gate.complete(stuck, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
            val recovered = programme.get(2, TimeUnit.SECONDS)
            assertTrue(recovered.probe)
            assertFalse(camera.isDone)
            gate.progressed(recovered, observe())
            assertFalse(camera.get(2, TimeUnit.SECONDS).probe)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun stalledPreparationProbeCannotBlockProgrammeOrReleaseItsProbe() {
        val gate = OriginRecoveryGate(waitMs = 1_000L, cooldownMs = 0L)
        outage(gate)
        val preparation = gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
        assertTrue(preparation.probe)

        val programme = gate.acquire(origin, ::observe)
        assertTrue(programme.probe)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val follower = pool.submit<OriginRecoveryGate.Permit> { gate.acquire(origin, ::observe) }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500L)
            while (gate.waitingCount(origin) == 0 && System.nanoTime() < deadline) Thread.sleep(2L)
            assertEquals(1, gate.waitingCount(origin))
            assertFalse(gate.progressed(preparation, observe()).probe)
            assertFalse(follower.isDone)
            assertFalse(gate.progressed(programme, observe()).probe)
            assertFalse(follower.get(1, TimeUnit.SECONDS).probe)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun programmeSegmentCanWaitPastTheOrdinaryDeadlineForTheProgrammeProbe() {
        val clock = AtomicLong(0L)
        val gate = OriginRecoveryGate(clockMs = clock::get, cooldownMs = 0)
        outage(gate)
        val probe = gate.acquire(origin, ::observe)
        val observedPastOrdinaryDeadline = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val follower = pool.submit<OriginRecoveryGate.Permit> {
                gate.acquire(origin, {
                    if (clock.get() > 2_000L) observedPastOrdinaryDeadline.countDown()
                    observe()
                }, programmeSegmentGroup = true, cancelled = { false })
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (gate.waitingCount(origin) == 0 && System.nanoTime() < deadline) Thread.sleep(2L)
            assertEquals(1, gate.waitingCount(origin))
            clock.set(3_000L)
            assertTrue(observedPastOrdinaryDeadline.await(1, TimeUnit.SECONDS))
            gate.progressed(probe, observe())
            assertFalse(follower.get(1, TimeUnit.SECONDS).probe)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun programmeSegmentWaitIsCappedAndPreparationRetainsTheShortDeadline() {
        val clock = AtomicLong(0L)
        val gate = OriginRecoveryGate(clockMs = clock::get, cooldownMs = 0)
        outage(gate)
        val probe = gate.acquire(origin, ::observe)
        fun expired(priority: OriginRecoveryPriority, elapsedMs: Long) =
            assertThrows(OriginAdmissionException::class.java) {
                gate.acquire(origin, {
                    clock.addAndGet(elapsedMs)
                    observe()
                }, priority = priority, programmeSegmentGroup = true)
            }.reason
        assertEquals(OriginAdmissionReason.DEADLINE, expired(OriginRecoveryPriority.PREPARATION, 2_000L))
        assertEquals(OriginAdmissionReason.DEADLINE, expired(OriginRecoveryPriority.PROGRAMME, 9_000L))
        gate.progressed(probe, observe())
        assertFalse(gate.acquire(origin, ::observe).probe)
    }

    @Test fun lateFailuresDoNotExtendTheFirstRecoveryCooldown() {
        val clock = AtomicLong(100L)
        val gate = OriginRecoveryGate(clockMs = clock::get, waitMs = 500L, cooldownMs = 250L)
        val first = gate.acquire(origin, ::observe)
        val second = gate.acquire(origin, ::observe)
        gate.complete(first, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        clock.set(349L)
        gate.complete(second, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        clock.set(350L)
        val permit = gate.acquire(origin, ::observe, cancelled = { clock.incrementAndGet() > 360L })
        assertTrue(permit.probe)
    }

    @Test fun aSecondOutageRetainsTheFirstPreparationSocketUntilItCloses() {
        val gate = OriginRecoveryGate(cooldownMs = 0L, maxWaiters = 1)
        outage(gate)
        val preparation = gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
        val programme = gate.acquire(origin, ::observe)
        assertTrue(preparation.probe)
        assertTrue(programme.probe)
        assertFalse(gate.progressed(programme, observe()).probe)
        val nextPlaybackRequest = gate.acquire(origin, ::observe)
        assertFalse(nextPlaybackRequest.probe)
        gate.complete(nextPlaybackRequest, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
        val blocked = assertThrows(OriginAdmissionException::class.java) {
            gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
        }
        assertEquals(OriginAdmissionReason.WAITERS_FULL, blocked.reason)
        assertTrue(gate.acquire(origin, ::observe).probe)
    }

    @Test fun stalePreparationBodyCannotClearTheSecondProgrammeOutage() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        outage(gate)
        val oldPreparation = gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
        val programme = gate.acquire(origin, ::observe)
        assertTrue(gate.progressed(programme, observe()).recoveryBodyObserved)
        outage(gate)

        val retired = gate.progressed(oldPreparation, observe())
        assertFalse(retired.probe)
        assertFalse(retired.recoveryBodyObserved)
        assertTrue(gate.acquire(origin, ::observe).probe)
    }

    @Test fun stalePreparationFailureCannotExtendTheSecondProgrammeCooldown() {
        val clock = AtomicLong(100L)
        val gate = OriginRecoveryGate(clockMs = clock::get, waitMs = 100L, cooldownMs = 250L)
        outage(gate)
        clock.set(350L)
        val oldPreparation = gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
        val programme = gate.acquire(origin, ::observe)
        gate.progressed(programme, observe())
        outage(gate)
        clock.set(599L)
        gate.complete(oldPreparation, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())

        clock.set(600L)
        val next = gate.acquire(origin, ::observe, cancelled = { clock.incrementAndGet() > 605L })
        assertTrue(next.probe)
    }

    @Test fun eightConcurrentRequestsHaveOneRecoveryProbeUntilReachable() {
        val gate = OriginRecoveryGate(waitMs = 4_000, cooldownMs = 0)
        outage(gate)
        val pool = Executors.newFixedThreadPool(8)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val probes = AtomicInteger()
        val healthy = AtomicInteger()
        try {
            val tasks = (1..8).map {
                pool.submit {
                    val permit = gate.acquire(origin, ::observe)
                    if (permit.probe) {
                        probes.incrementAndGet()
                        started.countDown()
                        check(release.await(3, TimeUnit.SECONDS))
                    } else healthy.incrementAndGet()
                    gate.complete(permit, OriginRecoveryGate.Outcome.REACHABLE, observe())
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (gate.waitingCount(origin) < 7 && System.nanoTime() < end) Thread.sleep(5)
            assertEquals(7, gate.waitingCount(origin))
            assertEquals(1, probes.get()); assertEquals(0, healthy.get())
            release.countDown()
            tasks.forEach { it.get(3, TimeUnit.SECONDS) }
            assertEquals(1, probes.get()); assertEquals(7, healthy.get())
        } finally { release.countDown(); pool.shutdownNow() }
    }

    @Test fun prefetchCannotTakeProbeAndCancelledProbeReleasesAdmission() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        outage(gate)
        assertThrows(ConnectException::class.java) { gate.acquire(origin, ::observe, speculative = true) }
        val first = gate.acquire(origin, ::observe)
        assertTrue(first.probe)
        gate.complete(first, OriginRecoveryGate.Outcome.CANCELLED, observe())
        val second = gate.acquire(origin, ::observe)
        assertTrue(second.probe)
        gate.complete(second, OriginRecoveryGate.Outcome.REACHABLE, observe())
        assertFalse(gate.acquire(origin, ::observe, speculative = true).probe)
    }

    @Test fun networkReplacementRejectsLateFailureAndOldObservation() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        outage(gate)
        val old = gate.acquire(origin, ::observe)
        val stale = observe()
        network.set(2)
        assertFalse(gate.acquire(origin, ::observe).probe)
        gate.complete(old, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, stale)
        assertFalse(gate.acquire(origin, ::observe).probe)
    }

    @Test fun unknownNewerObservationFencesDelayedOlderNetworkRead() {
        val gate=OriginRecoveryGate(cooldownMs=0)
        val first=gate.acquire(origin,{ OriginRecoveryGate.Observation(1,1) })
        gate.complete(first,OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,OriginRecoveryGate.Observation(2,1))
        assertThrows(ConnectException::class.java) {
            gate.acquire(origin,{ OriginRecoveryGate.Observation(4,null) },speculative=true)
        }
        assertThrows(ConnectException::class.java) {
            gate.acquire(origin,{ OriginRecoveryGate.Observation(3,2) },speculative=true)
        }
        assertTrue(gate.acquire(origin,{ OriginRecoveryGate.Observation(5,1) }).probe)
    }

    @Test fun cancelledWaiterIsRemovedAndDoesNotBlockNextProbe() {
        val gate = OriginRecoveryGate(waitMs = 4_000, cooldownMs = 0)
        outage(gate)
        val probe = gate.acquire(origin, ::observe)
        val cancelled = CountDownLatch(1)
        val thread = Thread {
            try { gate.acquire(origin, ::observe) }
            catch (expected: InterruptedIOException) { cancelled.countDown() }
        }
        thread.start()
        try {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (gate.waitingCount(origin) != 1 && System.nanoTime() < end) Thread.sleep(5)
            assertEquals(1, gate.waitingCount(origin))
            thread.interrupt()
            assertTrue(cancelled.await(2, TimeUnit.SECONDS))
            assertEquals(0, gate.waitingCount(origin))
        } finally { thread.interrupt(); thread.join(2_000) }
        gate.complete(probe, OriginRecoveryGate.Outcome.CANCELLED, observe())
        assertTrue(gate.acquire(origin, ::observe).probe)
    }
    @Test fun explicitCancellationDoesNotTakeRecoveryProbe() {
        val gate=OriginRecoveryGate(cooldownMs=0)
        outage(gate)
        assertThrows(InterruptedIOException::class.java){gate.acquire(origin,::observe,cancelled={true})}
        assertEquals(0,gate.waitingCount(origin))
        val probe=gate.acquire(origin,::observe)
        assertTrue(probe.probe)
        gate.complete(probe,OriginRecoveryGate.Outcome.REACHABLE,observe())
    }
    @Test fun unknownAndStaleObservationsCannotClearCurrentNetworkRecovery() {
        val gate = OriginRecoveryGate(cooldownMs = 0)
        val origin = "https://fixture:443"
        gate.complete(gate.acquire(origin, { OriginRecoveryGate.Observation(1, 10) }),
            OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, OriginRecoveryGate.Observation(2, 10))
        val staleProbe = gate.acquire(origin, { OriginRecoveryGate.Observation(3, 10) })
        val newRequest = gate.acquire(origin, { OriginRecoveryGate.Observation(4, 20) })
        gate.complete(newRequest, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, OriginRecoveryGate.Observation(5, 20))
        gate.progressed(staleProbe, OriginRecoveryGate.Observation(6, null))
        gate.complete(staleProbe, OriginRecoveryGate.Outcome.REACHABLE, OriginRecoveryGate.Observation(3, 10))
        assertThrows(java.net.ConnectException::class.java) {
            gate.acquire(origin, { OriginRecoveryGate.Observation(7, null) }, speculative = true)
        }
        assertTrue(gate.acquire(origin, { OriginRecoveryGate.Observation(8, 20) }).probe)
    }

    @Test fun queuedLoaderWaitsForProgressRatherThanPolling() {
        val gate=OriginRecoveryGate(waitMs=3_000,cooldownMs=0)
        outage(gate)
        val probe=gate.acquire(origin,::observe)
        val observed=AtomicInteger()
        val pool=Executors.newSingleThreadExecutor()
        try {
            val task=pool.submit<OriginRecoveryGate.Permit>{gate.acquire(origin,{
                observed.incrementAndGet();observe()
            })}
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1)
            while(gate.waitingCount(origin)!=1&&System.nanoTime()<until)Thread.sleep(2)
            assertEquals(1,gate.waitingCount(origin))
            Thread.sleep(150)
            assertTrue("no periodic network reads while waiting: ${observed.get()}",observed.get()<=2)
            gate.progressed(probe,observe())
            assertFalse(task.get(1,TimeUnit.SECONDS).probe)
        }finally{pool.shutdownNow()}
    }

    @Test fun networkCallbackRetiresOldGenerationAndWakesBlockedLoader() {
        val gate=OriginRecoveryGate(waitMs=3_000,cooldownMs=0)
        outage(gate)
        val old=gate.acquire(origin,::observe)
        val pool=Executors.newSingleThreadExecutor()
        try {
            val task=pool.submit<OriginRecoveryGate.Permit>{gate.acquire(origin,::observe)}
            val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1)
            while(gate.waitingCount(origin)!=1&&System.nanoTime()<until)Thread.sleep(2)
            assertEquals(1,gate.waitingCount(origin))
            network.set(2)
            gate.networkChanged(observe())
            val next=task.get(1,TimeUnit.SECONDS)
            assertFalse(next.probe)
            assertNotEquals(old.generation,next.generation)
            gate.complete(old,OriginRecoveryGate.Outcome.TRANSIENT_FAILURE,observe())
            assertFalse(gate.acquire(origin,::observe).probe)
        }finally{pool.shutdownNow()}
    }

    @Test fun networkChangeRetiresEachProbeOnceWithoutCreditingOldBytes() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        try {
            outage(gate)
            val preparation = gate.acquire(origin, ::observe, priority = OriginRecoveryPriority.PREPARATION)
            val programme = gate.acquire(origin, ::observe)
            network.set(2)
            gate.networkChanged(observe())
            assertFalse(gate.progressed(programme, observe()).recoveryBodyObserved)
            gate.complete(preparation, OriginRecoveryGate.Outcome.TRANSIENT_FAILURE, observe())
            gate.networkChanged(observe())
            assertFalse(gate.acquire(origin, ::observe).probe)
            val report = capture.finish()
            val effects = report.getJSONObject("originProbeEffectsByRoute")
            assertEquals(1, effects.getInt("PROGRAMME/CANCELLED"))
            assertEquals(1, effects.getInt("PREPARATION/CANCELLED"))
            assertFalse(effects.has("PROGRAMME/BODY_PROGRESS"))
            assertEquals(0, report.getInt("unfinishedOriginProbes"))
            assertEquals(0, report.getInt("findings"))
        } finally {
            capture.finish()
        }
    }

    @Test fun earliestDeadlineWinsEvenWhenItsNetworkObservationFinishesLater() {
        val gate=OriginRecoveryGate(waitMs=3_000,cooldownMs=0)
        outage(gate)
        val probe=gate.acquire(origin,::observe)
        val firstStarted=CountDownLatch(1)
        val releaseObservation=CountDownLatch(1)
        val reads=AtomicInteger()
        val pool=Executors.newFixedThreadPool(2)
        try {
            val first=pool.submit<OriginRecoveryGate.Permit>{gate.acquire(origin,{
                if(reads.incrementAndGet()==1){
                    firstStarted.countDown()
                    check(releaseObservation.await(1,TimeUnit.SECONDS))
                }
                observe()
            })}
            assertTrue(firstStarted.await(1,TimeUnit.SECONDS))
            val second=pool.submit<OriginRecoveryGate.Permit>{gate.acquire(origin,::observe)}
            var until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1)
            while(gate.waitingCount(origin)!=1&&System.nanoTime()<until)Thread.sleep(2)
            assertEquals(1,gate.waitingCount(origin))
            releaseObservation.countDown()
            until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1)
            while(gate.waitingCount(origin)!=2&&System.nanoTime()<until)Thread.sleep(2)
            assertEquals(2,gate.waitingCount(origin))
            gate.complete(probe,OriginRecoveryGate.Outcome.CANCELLED,observe())
            val elected=first.get(1,TimeUnit.SECONDS)
            assertTrue(elected.probe)
            assertFalse(second.isDone)
            gate.complete(elected,OriginRecoveryGate.Outcome.REACHABLE,observe())
            assertFalse(second.get(1,TimeUnit.SECONDS).probe)
        }finally{releaseObservation.countDown();pool.shutdownNow()}
    }

}
