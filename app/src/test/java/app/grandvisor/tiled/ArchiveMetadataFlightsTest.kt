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
    @Test fun onlyOverlappingEquivalentReadsCanObtainAnIndependentBody() {
        for (outcome in listOf(ArchiveResponseFreshness.Outcome.FRESH,
                              ArchiveResponseFreshness.Outcome.MISSING_LIFETIME,
                              ArchiveResponseFreshness.Outcome.CACHE_CONTROL_DENIED)) {
            val flights = ArchiveMetadataFlights()
            val uri = Uri.parse("https://fixture.test/init.mp4")
            val range = 5L to 100L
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
                for ((network, requested) in listOf("mobile" to range, "wifi" to (10L to 100L))) {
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
