package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.junit.Assert.*
import org.junit.Test

class ArchiveCameraInitTest {
    @Test fun selectedBodyCompletionRechecksCapacityDuringSlowMapOnly() {
        val remaining = java.util.concurrent.atomic.AtomicInteger(1)
        var wakes = 0
        fun body() = kotlinx.coroutines.Job().also { job ->
            ArchiveCameraInit.onBodySlotReleased(job, remaining) { wakes++ }
        }
        body().complete()
        assertEquals(1, wakes)
        body().cancel()
        val late = body()
        remaining.set(0)
        late.complete()
        assertEquals(1, wakes)
    }

    @Test fun aSingleSelectedProbeUsesMeasuredCapacityInBothPairAndWideEdits() {
        assertEquals(5, ArchiveCameraInit.selectedProbeDemand(2,1,9_551,1))
        assertEquals(8, ArchiveCameraInit.selectedProbeDemand(9,1,11_203,1))
        assertEquals(8, ArchiveCameraInit.selectedProbeDemand(10,1,8_825,8))
        assertNull(ArchiveCameraInit.selectedProbeDemand(10,1,7_999,0))
        assertNull(ArchiveCameraInit.selectedProbeDemand(10,2,20_000,0))
        assertNull(ArchiveCameraInit.selectedProbeDemand(5,2,11_999,0))
        assertTrue(ArchiveCameraInit.extraSelectedRoom(5,2,9_551,1,540,0,0,2,2))
        assertFalse(ArchiveCameraInit.extraSelectedRoom(4,2,9_551,1,540,0,0,2,2))
        assertFalse(ArchiveCameraInit.extraSelectedRoom(5,2,9_551,1,540,0,1,2,2))
        assertFalse(ArchiveCameraInit.extraSelectedRoom(5,2,9_551,1,540,0,0,3,2))
    }

    @Test fun measuredSpareOverlapsOneExactCameraWhileAllFiveMapsRemainBusy() {
        fun room(capacity: Int = 7, reserve: Long = 16_748, incoming: Int = 3, height: Int? = 540,
                 thermal: Int = 0, programme: Int = 0, preparations: Int = 5) =
            ArchiveCameraInit.extraSelectedRoom(capacity,5,reserve,incoming,height,thermal,programme,preparations,5)
        assertTrue(room())
        assertTrue(room(incoming=1))
        assertFalse(room(capacity=6))
        assertFalse(room(capacity=4))
        assertFalse(room(thermal=3))
        assertFalse(room(reserve=11_999))
        assertFalse(room(programme=1))
        assertFalse(room(preparations=6))
        assertFalse(room(incoming=0))
        assertFalse(room(height=null))
        assertFalse(room(height=1080))
    }

    @Test fun anIneligibleHeadDoesNotBlockTheFirstCameraThatFitsTheSpareLane() {
        val waiting = linkedMapOf(2 to 1080, 4 to 540, 6 to 360)
        fun gate(programmeReads: Int) = ArchiveCameraInit.firstEligible(waiting) { height ->
            ArchiveCameraInit.extraSelectedRoom(7, 5, 16_748, 3, height, 0, programmeReads, 5, 5)
        }
        assertNull(gate(programmeReads = 1))
        assertEquals(4, gate(programmeReads = 0))
        waiting.remove(4)
        assertEquals(6, gate(programmeReads = 0))
        assertEquals(listOf(2, 6), waiting.keys.toList())
    }

    @Test fun build196ProgrammeParentOnlyOverlapsOnAnExactIdlePair() {
        fun allowed(capacity:Int=5, workers:Int=2, exact:Int?=1080, height:Int?=1080,
                    reserve:Long=50_310L, heat:Int=0, programme:Int=0, preparing:Int=2, owned:Int=2) =
            ArchiveCameraInit.pairOverlap(capacity,workers,exact,height,reserve,heat,programme,preparing,owned)
        assertTrue(allowed())
        assertTrue(allowed(exact=720,height=720,reserve=12_000L,heat=2,preparing=3,owned=3))
        assertFalse(allowed(capacity=4))
        assertFalse(allowed(capacity=9))
        assertFalse(allowed(workers=1))
        assertFalse(allowed(workers=3))
        assertFalse(allowed(exact=null))
        assertFalse(allowed(height=null))
        assertFalse(allowed(height=540))
        assertFalse(allowed(exact=2160,height=2160))
        assertFalse(allowed(reserve=11_999L))
        assertFalse(allowed(heat=-1))
        assertFalse(allowed(heat=3))
        assertFalse(allowed(programme=1))
        assertFalse(allowed(preparing=3))
        assertFalse(allowed(owned=4))
    }

    @Test fun limitedWindowDoesNotChangeMediaIdentityOrModifyAnotherRequest() {
        val shared = F1HlsFeedCapture.PickerMediaWindow(2500L, 0L, 1920000L)
        val limited = shared.withSelectedOnly(true)
        assertEquals(shared, limited)
        assertFalse(shared.selectedOnly)
        assertTrue(limited.selectedOnly)
        assertSame(shared, shared.withSelectedOnly(false))
        assertSame(limited, limited.withSelectedOnly(false))
    }


    @Test fun onePriorCanStartAfterTheMapReleasesItsWorker() {
        fun gate(remaining: Int, workers: Int = 3, reserve: Long = 12_000L, busy: Int = 0, heat: Int = 0) =
            ArchiveCameraInit.priorBlock(workers, remaining, reserve, busy, heat)
        assertEquals("MAP_BUSY", gate(2))
        assertNull(gate(1))
        assertNull(gate(0, workers = 2))
        assertEquals("MAP_BUSY", gate(0, workers = 1))
        assertEquals("MAP_BUSY", gate(-1))
        assertEquals("RESERVE", gate(0, reserve = 11_999L))
        assertEquals("PROGRAMME_READ", gate(0, busy = 1))
        assertEquals("THERMAL", gate(0, heat = 3))
    }
    private val body = FiniteArchiveMetadataReuse.CameraBody("segment", 13, 4, 0, 1000, 0)
    private val exact = body.key("selected-init")
    private val flight = ArchiveFragmentFlights.Key(exact, "wifi", "new", 1_000_000)

    @Test fun earlyCameraExpiryIsRecheckedAtHandoffForKnownAndParallelMaps() {
        for (mapFirst in listOf(true, false)) {
            fun handoff(start: Long, finish: Long, current: Boolean, stored: Boolean): ByteArray? {
                val transfers = ArchiveFragmentFlights()
                val gate = ArchiveCameraInit<String>()
                if (mapFirst) gate.resolve("selected-init")
                assertTrue(gate.attach { transfers.publish(flight) })
                if (!mapFirst) gate.resolve("selected-init")
                val source = checkNotNull(gate.await()).second
                val receiver = checkNotNull(transfers.join(flight, 4))
                var now = start
                gate.use {
                    val result = publishEarlyCameraBeforeExpiry(100L, { now }, { current }, store = { remaining ->
                        assertTrue(remaining > 0)
                        assertEquals(100L - start, remaining)
                        now = finish
                        stored
                    }, publish = {
                        source.finish(byteArrayOf(1,2,3,4), ArchiveResponseFreshness.Outcome.FRESH, "wifi")
                    })
                    assertEquals(if (start >= 100) null else stored, result)
                }
                return receiver.take(100)
            }
            assertNull(handoff(100, 100, current = true, stored = false))
            assertNull(handoff(99, 100, current = true, stored = true))
            assertNull(handoff(99, 101, current = true, stored = false))
            assertNull(handoff(98, 99, current = false, stored = true))
            assertArrayEquals(byteArrayOf(1,2,3,4), handoff(98, 99, current = true, stored = false))
        }
    }

    @Test fun retryStartsAtZeroAndIgnoresLateWithdrawalAndDiscontinuousReads() {
        val registry=ArchiveFragmentFlights()
        ArchiveCameraInit<String>().use { gate ->
            gate.attach { registry.publish(flight) }
            gate.resolve("init")
            val publisher=checkNotNull(gate.await()).second
            val old=gate.prefixObserver()
            val body=byteArrayOf(1,2,3,4)
            old.declaredBuffer(body,true)
            old.read(body,0,3,10)
            old.decline()
            val next=byteArrayOf(5,6,7,8)
            old.declaredBuffer(next,true)
            old.read(next,0,1,20)
            assertEquals(1,publisher.copyPrefix(4,0,null)?.second)
            val current=gate.prefixObserver()
            current.declaredBuffer(body,true)
            current.read(body,0,2,30)
            old.read(body,2,1,31)
            old.decline()
            assertEquals(2,publisher.copyPrefix(4,0,null)?.second)
            current.read(body,3,1,32)
            assertNull(publisher.copyPrefix(4,0,null))
        }
    }

    @Test fun bodyAheadOfInitPreservesItsExactProgressOnlyAfterBinding() {
        for (withdrawn in listOf(true, false)) {
            val registry = ArchiveFragmentFlights()
            ArchiveCameraInit<String>().use { gate ->
                assertTrue(gate.attach { registry.publish(flight) })
                val reader = gate.prefixObserver()
                val bytes = byteArrayOf(1, 2, 3, 4)
                reader.declaredBuffer(bytes, true)
                reader.read(bytes, 0, 3, 1234L)
                if (withdrawn) reader.decline()
                assertNull(registry.join(flight, 4))
                gate.resolve("selected-init")
                val publisher = checkNotNull(gate.await()).second
                val prefix = publisher.copyPrefix(4, 0, null)
                if (withdrawn) assertNull(prefix) else {
                    assertArrayEquals(byteArrayOf(1, 2, 3, 0), checkNotNull(prefix).first)
                    assertEquals(1234L, prefix.third)
                }
            }
        }
    }

    @Test fun singleSelectedCameraMayUseIdleWorkerDuringInitWithEightSecondsOfReserve() {
        fun allowed(workers:Int=4,unfinished:Int=1,programme:Int=0,preparations:Int=1,owned:Int=1,
                    reserve:Long=8_000,thermal:Int=0,incoming:Int=1,height:Int?=540) =
            ArchiveCameraInit.selectedOverlap(workers,unfinished,programme,preparations,owned,
                reserve,thermal,incoming,height)
        assertTrue(allowed())
        assertTrue(allowed(workers=3))
        assertTrue(allowed(unfinished=2,reserve=9_242))
        assertTrue(allowed(unfinished=2,reserve=10_941))
        assertFalse(allowed(workers=2))
        assertFalse(allowed(unfinished=3))
        assertFalse(allowed(owned=3))
        assertFalse(allowed(programme=1))
        assertFalse(allowed(preparations=2))
        assertFalse(allowed(reserve=7_999))
        assertFalse(allowed(thermal=3))
        assertFalse(allowed(thermal=-1))
        assertFalse(allowed(incoming=2))
        assertFalse(allowed(height=1080))
        assertFalse(allowed(height=null))
    }

    @Test fun parallelInitAndVideoRespectActiveTransportBudgetAndProgrammeReserve() {
        fun spare(capacity: Int = 5, unfinished: Int = 1, programme: Int = 2,
                  preparations: Int = 1, owned: Int = 1, reserve: Long = 16_000L, heat: Int = 1) =
            ArchiveCameraInit.spareRead(capacity, unfinished, programme, preparations, owned, reserve, heat)
        assertTrue(spare())
        assertTrue(spare(capacity = 4, programme = 1))
        assertFalse(spare(capacity = 4))
        assertFalse(spare(unfinished = 2))
        assertFalse(spare(owned = 2))
        assertFalse(spare(preparations = 2))
        assertFalse(spare(heat = 3))
        assertFalse(spare(reserve = 11_999))
        assertFalse(spare(heat = -1))
    }

    @Test fun priorAndNormalCanResolveOneMapBeforeOrAfterStartingTheirSeparateFlights() {
        for (early in listOf(false,true)) {
            val transfers = ArchiveFragmentFlights()
            ArchiveCameraInit<String>().use { normal ->
                if (early) normal.resolve("selected-init")
                val prior = checkNotNull(normal.priorBinding())
                prior.use {
                    val other = ArchiveFragmentFlights.Key(exact, "wifi", "new", 0)
                    assertTrue(normal.attach { transfers.publish(flight) })
                    assertTrue(it.attach { transfers.publish(other) })
                    if (!early) normal.resolve("selected-init")
                    val (digest, source) = checkNotNull(it.await())
                    assertEquals("selected-init", digest)
                    assertNotSame(source, checkNotNull(normal.await()).second)
                    normal.close()
                    val subscriber = checkNotNull(transfers.join(other, 4))
                    val bytes = byteArrayOf(1,2,3,4)
                    source.finish(bytes, ArchiveResponseFreshness.Outcome.FRESH, "wifi")
                    assertArrayEquals(bytes, subscriber.take(100))
                }
            }
        }
    }

    @Test fun failedInitReleasesThePriorBindingWithoutAFlight() {
        val gate = ArchiveCameraInit<String>()
        val prior = checkNotNull(gate.priorBinding())
        assertTrue(prior.attach { error("Should not start") })
        gate.close()
        assertNull(prior.await())
        prior.close()
    }

    @Test fun bindingWaitsForTheSelectedMapInEitherOrder() {
        for (mapFirst in listOf(false,true)) {
            val transfers = ArchiveFragmentFlights()
            ArchiveCameraInit<String>().use { gate ->
                if (mapFirst) gate.resolve("selected-init")
                assertTrue(gate.attach { digest ->
                    transfers.publish(ArchiveFragmentFlights.Key(body.key(digest), "wifi", "new", 1_000_000))
                })
                if (!mapFirst) {
                    assertNull(transfers.join(flight, 4))
                    gate.resolve("selected-init")
                }
                assertNull(transfers.join(ArchiveFragmentFlights.Key(body.key("old-init"), "wifi", "new", 1_000_000), 4))
                val subscriber = checkNotNull(transfers.join(flight, 4))
                val (digest, publisher) = checkNotNull(gate.await())
                assertEquals("selected-init", digest)
                val bytes = byteArrayOf(1,2,3,4)
                publisher.finish(bytes, ArchiveResponseFreshness.Outcome.FRESH, "wifi")
                assertArrayEquals(bytes, subscriber.take(100))
            }
            assertNull(transfers.join(flight, 4))
        }
    }

    @Test fun failedMapOrRejectedFlightCannotPublish() {
        ArchiveCameraInit<String>().use { gate ->
            assertTrue(gate.attach { error("Rejected initialization opened a flight") })
            gate.resolve(null)
            assertNull(gate.await())
        }
        ArchiveCameraInit<String>().use { gate ->
            gate.resolve("selected-init")
            assertFalse(gate.attach { null })
            assertNull(gate.await())
        }
    }

    @Test fun cancellationWhileWaitingClosesTheClaimAndIgnoresALateMap() = runBlocking<Unit> {
        val scope = FiniteArchiveMetadataReuse(replaySnapshots = true) { 100L }.scope("agent","auth","ticket")
        val ticket = checkNotNull(scope.fragmentTicket())
        val transfers = checkNotNull(scope.activeTransfers())
        // Only foreground demand supplies the cache budget.
        assertNull(scope.reserveCameraBody(body,ticket,"wifi",4))
        assertNull(scope.fragment(exact,8,"wifi"))
        val gate = ArchiveCameraInit<String>()
        val opened = CountDownLatch(1)
        val worker = async(Dispatchers.IO) {
            runInterruptible {
                checkNotNull(scope.reserveCameraBody(body,ticket,"wifi",4)).use {
                    gate.use {
                        check(gate.attach { transfers.publish(flight) })
                        opened.countDown()
                        gate.await()
                    }
                }
            }
        }
        try {
            assertTrue(opened.await(3,TimeUnit.SECONDS))
            assertNull(scope.reserveEarly(exact,ticket,"wifi",4))
            assertNull(scope.reserveEarly(body.key("different"),ticket,"wifi",4))
            assertFalse(scope.hasCameraFragments(listOf(exact),8,"wifi"))
        } finally {
            worker.cancel()
            worker.join()
        }
        gate.resolve("selected-init")
        assertNull(transfers.join(flight,4))
        checkNotNull(scope.reserveEarly(exact,ticket,"wifi",4)).close()
        assertTrue(scope.rememberReplayFragment(exact,byteArrayOf(1,2,3,4),1_000,8,ticket,"wifi",false))
        assertNull(scope.reserveCameraBody(body,ticket,"wifi",4))
    }
}
