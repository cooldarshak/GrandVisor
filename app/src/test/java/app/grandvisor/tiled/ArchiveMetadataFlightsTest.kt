package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.A4SwitchTiming
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ArchiveMetadataFlightsTest {
    @Test fun expiredWaitClaimsReadyCopyAndRejectsTruncatedRange() {
        val uri = Uri.parse("https://fixture.test/init.mp4")
        val bytes = byteArrayOf(7,8)
        val response = CmafHttpReader.Response(uri, bytes, 0L, 25L, null, Long.MAX_VALUE,
            ArchiveResponseFreshness.Outcome.FRESH)
        for (length in listOf(2L, -1L, 3L)) {
            val range = 5L to length
            val receipt = PickerMasterRead(trackDelivery = true)
            assertTrue(receipt.begin(uri, "wifi", range))
            assertTrue(receipt.promoteActive())
            receipt.finish(response, "wifi")
            val copy = receipt.join(uri, "wifi", 0L, range)
            try {
                if (length == 3L) assertNull(copy) else assertArrayEquals(bytes, copy?.bytes)
                assertNull(receipt.join(uri, "wifi", 0L, range))
            } finally {
                copy?.bytes?.fill(0)
                copy?.closeCharge()
            }
        }
        assertArrayEquals(byteArrayOf(7,8), bytes)
    }

    @Test fun interruptedSubscriberDoesNotReopenOrRetainLateMetadata() {
        val uri = Uri.parse("https://fixture.test/init.mp4")
        val flight = ArchiveMetadataFlights()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val producer = FutureTask {
            flight.read(uri, "wifi", A4SwitchTiming.Role.INIT, null, { "wifi" }, null, 100) {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                CmafHttpReader.Response(uri, byteArrayOf(1), 0, 0, null, Long.MAX_VALUE,
                    ArchiveResponseFreshness.Outcome.FRESH)
            }
        }
        Thread(producer).start()
        try {
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val follower = FutureTask {
                assertThrows(InterruptedException::class.java) {
                    flight.read(uri, "wifi", A4SwitchTiming.Role.INIT, null, { "wifi" }, null, 100) {
                        error("Interrupted follower retried")
                    }
                }
                Thread.currentThread().isInterrupted
            }
            val thread = Thread(follower)
            thread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (thread.state != Thread.State.TIMED_WAITING && thread.isAlive && System.nanoTime() < deadline)
                Thread.sleep(1)
            assertEquals(Thread.State.TIMED_WAITING, thread.state)
            thread.interrupt()
            assertTrue(follower.get(1, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
        assertArrayEquals(byteArrayOf(1), producer.get(2,TimeUnit.SECONDS).bytes)
        assertTrue(flight.idleForTrial())
    }

    @Test fun pickerAndRegistryShareOneBudget() {
        org.junit.Assert.assertEquals(2500L,ArchiveMetadataFlights.remainingJoinMs(null,801))
        org.junit.Assert.assertEquals(1000L,ArchiveMetadataFlights.remainingJoinMs(1,801))
        org.junit.Assert.assertEquals(0L,ArchiveMetadataFlights.remainingJoinMs(1,1801))
        org.junit.Assert.assertEquals(0L,ArchiveMetadataFlights.remainingJoinMs(1,2001))
        org.junit.Assert.assertEquals(0L,ArchiveMetadataFlights.remainingJoinMs(2,1))
    }
    @Test fun onlyOverlappingEquivalentReadsCanObtainAnIndependentBody() {
        for (outcome in listOf(ArchiveResponseFreshness.Outcome.FRESH,
                              ArchiveResponseFreshness.Outcome.MISSING_LIFETIME,
                              ArchiveResponseFreshness.Outcome.CACHE_CONTROL_DENIED)) {
            val flights = ArchiveMetadataFlights()
            val uri = Uri.parse("https://fixture.test/init.mp4")
            val range = 5L to 1L
            val role = A4SwitchTiming.Role.INIT
            val ready = CountDownLatch(1)
            val release = CountDownLatch(1)
            fun result(value: Byte) = CmafHttpReader.Response(uri,byteArrayOf(value),0,0,null,
                if (outcome == ArchiveResponseFreshness.Outcome.FRESH) Long.MAX_VALUE else 0L, outcome,
                if (outcome == ArchiveResponseFreshness.Outcome.MISSING_LIFETIME) Long.MAX_VALUE else 0L)
            val leader = FutureTask {
                flights.read(uri,"wifi",role,range,{"wifi"},null,100) {
                    ready.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    result(1)
                }
            }
            Thread(leader).start()
            try {
                assertTrue(ready.await(5,TimeUnit.SECONDS))
                assertFalse(flights.idleForTrial())
                for ((network, requested) in listOf("mobile" to range, "wifi" to (10L to 1L))) {
                    val other = flights.read(uri,network,role,requested,{network},null,100) { result(2) }
                    assertArrayEquals(byteArrayOf(2), other.bytes)
                }
                val follower = FutureTask {
                    flights.read(uri,"wifi",role,range,{"wifi"},null,100) { result(3) }
                }
                val thread = Thread(follower)
                thread.start()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                while (thread.state != Thread.State.TIMED_WAITING && thread.isAlive && System.nanoTime() < deadline)
                    Thread.sleep(1)
                assertEquals(Thread.State.TIMED_WAITING, thread.state)
                release.countDown()
                val a = leader.get(3,TimeUnit.SECONDS)
                val b = follower.get(3,TimeUnit.SECONDS)
                assertTrue(flights.idleForTrial())
                a.bytes.fill(0)
                assertArrayEquals(if (outcome == ArchiveResponseFreshness.Outcome.CACHE_CONTROL_DENIED)
                    byteArrayOf(3) else byteArrayOf(1), b.bytes)
                val later = flights.read(uri,"wifi",role,range,{"wifi"},null,100) { result(4) }
                assertArrayEquals(byteArrayOf(4),later.bytes)
            } finally {
                release.countDown()
                flights.retire()
            }
        }
    }

    @Test fun retiringDuringHandoffWakesSubscribersBeforeTheProducerReturns() {
        val flights = ArchiveMetadataFlights()
        val uri = Uri.parse("https://fixture.test/init.mp4")
        val role = A4SwitchTiming.Role.INIT
        val reading = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val detached = CountDownLatch(1)
        val release = CountDownLatch(1)
        var handingOff = false
        val producer = FutureTask {
            flights.read(uri, "wifi", role, null, {
                if (handingOff) {
                    detached.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
                "wifi"
            }, null, 100) {
                reading.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                handingOff = true
                CmafHttpReader.Response(uri, byteArrayOf(1), 0, 0, null, Long.MAX_VALUE,
                    ArchiveResponseFreshness.Outcome.FRESH)
            }
        }
        Thread(producer).start()
        try {
            assertTrue(reading.await(2, TimeUnit.SECONDS))
            val follower = FutureTask {
                assertThrows(java.io.IOException::class.java) {
                    flights.read(uri, "wifi", role, null, { "wifi" }, null, 100) {
                        error("Retired subscriber started a duplicate read")
                    }
                }
            }
            val thread = Thread(follower)
            thread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (thread.state != Thread.State.TIMED_WAITING && thread.isAlive && System.nanoTime() < deadline)
                Thread.sleep(1)
            assertEquals(Thread.State.TIMED_WAITING, thread.state)
            finish.countDown()
            assertTrue(detached.await(2, TimeUnit.SECONDS))
            assertFalse(flights.idleForTrial())
            flights.retire()
            follower.get(1, TimeUnit.SECONDS)
        } finally {
            finish.countDown()
            release.countDown()
            flights.retire()
        }
        assertArrayEquals(byteArrayOf(1), producer.get(2,TimeUnit.SECONDS).bytes)
    }

    @Test fun authorizationChangeRetiresFlightsAndInvalidatesReceiptResidency() {
        var now = 100L
        val owner = FiniteArchiveMetadataReuse(replaySnapshots = true, nowMs = { now })
        val a = owner.scope("ua","a","ticket")
        val (warm, receipt) = a.withWarmReceipt()
        assertTrue(warm.rememberInit(FiniteArchiveMetadataReuse.InitKey("https://fixture.test/init",0,1),
            byteArrayOf(1), 100L, true, "wifi"))
        assertEquals(0 to 1,receipt.residentMetadata("wifi"))
        assertEquals(0 to 0,receipt.residentMetadata("mobile"))
        now = 200L
        assertEquals(0 to 0,receipt.residentMetadata("wifi"))
        val flights = a.metadataFlights()!!
        val b = owner.scope("ua","b","ticket")
        assertNull(a.metadataFlights())
        assertNotSame(flights,b.metadataFlights())
        assertThrows(java.io.IOException::class.java) {
            flights.read(Uri.parse("https://fixture.test/init"),"wifi",A4SwitchTiming.Role.INIT,null,{"wifi"},null,100) {
                error("Retired flight must not start another read")
            }
        }
        owner.clear()
    }

    @Test fun scopedFlightChargesOnlyItsPrivateDeliveryAndDeclinesAnObsoleteNetwork() {
        val uri = Uri.parse("https://fixture.test/init.mp4")
        val flights = ArchiveMetadataFlights()
        assertThrows(java.io.IOException::class.java) {
            flights.read(uri, "wifi", A4SwitchTiming.Role.INIT, null, { "mobile" }, null, 100) {
                error("An obsolete network must not start a read")
            }
        }
        val accounting = app.grandvisor.MediaMemoryAccounting.process
        val kind = app.grandvisor.MediaMemoryAccounting.Kind.CLEAR_SOURCE
        fun owned() = accounting.snapshot()[kind]?.owned ?: 0L
        val before = owned()
        val delivery = PickerMasterRead(trackDelivery = true)
        val raw = byteArrayOf(12, 24)
        assertTrue(delivery.begin(uri, "wifi"))
        assertTrue(delivery.promoteActive())
        delivery.finish(CmafHttpReader.Response(uri, raw, 0L, 25L, null, Long.MAX_VALUE,
            ArchiveResponseFreshness.Outcome.FRESH), "wifi")
        val joined = requireNotNull(delivery.join(uri, "wifi", 100L))
        try {
            assertEquals(before + raw.size, owned())
            assertNotSame(raw, joined.bytes)
            raw.fill(0)
            assertArrayEquals(byteArrayOf(12, 24), joined.bytes)
        } finally {
            joined.bytes.fill(0)
            joined.closeCharge()
        }
        assertEquals(before, owned())
    }
}
