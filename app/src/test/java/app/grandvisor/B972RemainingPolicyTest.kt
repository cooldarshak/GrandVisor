package app.grandvisor

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import app.grandvisor.cast.BakedCastStartupPolicy
import app.grandvisor.cast.local.BakedLiveWindowRecoveryBudget
import app.grandvisor.scene.BakedCastCapturePacing
import java.io.IOException
import java.net.UnknownHostException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class B972RemainingPolicyTest {
    @Test fun networkCallbackRetiresSleepingRetryReservationsAndRejectsStaleObservation() {
        val slots=SharedOriginRetrySlots({1000L},maxOrigins=1)
        assertEquals(1000L,slots.reserve("https://old:443",1000L,1L,1L,1L))
        slots.networkChanged(2L,3L)
        assertEquals(1000L,slots.reserve("https://new:443",1000L,2L,2L,4L))
        slots.networkChanged(1L,2L)
        assertNull(slots.reserve("https://old:443",1000L,1L,3L,2L))
        assertEquals(1250L,slots.reserve("https://new:443",1000L,2L,4L,5L))
    }

    @Test fun networkChangeRetiresOldOriginReservationsWithoutSpreadingOldOutage() {
        val slots = SharedOriginRetrySlots({ 1000L })
        assertEquals(1000L, slots.reserve("https://a:443", 1000L, 1L))
        assertEquals(1250L, slots.reserve("https://a:443", 1000L, 1L))
        assertEquals(1000L, slots.reserve("https://a:443", 1000L, 0L))
        assertEquals(1250L, slots.reserve("https://a:443", 1000L, 0L))
        assertEquals(1000L, slots.reserve("https://a:443", 1000L, 2L))
        assertEquals(1250L, slots.reserve("https://a:443", 1000L, null))
    }

    @Test fun delayedNetworkSampleCannotRetireNewerRetrySlots() {
        val slots=SharedOriginRetrySlots({ 1000L })
        assertEquals(1000L,slots.reserve("https://a:443",1000L,1L,1L,1L))
        assertEquals(1000L,slots.reserve("https://a:443",1000L,2L,2L,3L))
        // The old handle was sampled before observation 3 but arrived later.
        assertEquals(1250L,slots.reserve("https://a:443",1000L,1L,3L,2L))
        assertEquals(1500L,slots.reserve("https://a:443",1000L,null,4L,4L))
        assertEquals(1750L,slots.reserve("https://a:443",1000L,1L,5L,3L))
        assertEquals(2000L,slots.reserve("https://a:443",1000L,2L,6L,5L))
    }

    @Test fun sharedRetrySlotsBoundReplacementTasksAndExpireWithoutKeepingTaskIds() {
        var now = 1_000L
        val slots = SharedOriginRetrySlots({ now }, spacingMs = 250L, horizonMs = 3_000L, maxOrigins = 2)
        val first = (1..8).map { slots.reserve("https://a:443", 1_000L) }
        assertEquals((0..7).map { 1_000L + it * 250L }, first)
        assertEquals(3_000L, slots.reserve("https://a:443", 1_000L))
        assertNull(slots.reserve("https://a:443", 1_000L))
        assertEquals(1_000L, slots.reserve("https://b:443", 1_000L))
        assertNull(slots.reserve("https://c:443", 1_000L))
        now += 4_000L
        assertEquals(1_000L, slots.reserve("https://c:443", 1_000L))
        assertEquals(1_000L, slots.reserve("https://a:443", 1_000L))
    }

    @Test fun concludedRetryTasksReleaseFutureTailWithoutMovingOtherDeadlines() {
        var now = 1000L
        val slots = SharedOriginRetrySlots({ now }, spacingMs = 250L, horizonMs = 3000L, maxOrigins = 1)
        assertEquals(1000L, slots.reserve("https://a:443", 1000L, 1L, 11L))
        assertEquals(1250L, slots.reserve("https://a:443", 1000L, 1L, 12L))
        assertEquals(1500L, slots.reserve("https://a:443", 1000L, 1L, 13L))
        slots.conclude(12L)
        assertEquals(1750L, slots.reserve("https://a:443", 1000L, 1L, 14L))
        slots.conclude(14L)
        slots.conclude(13L)
        assertEquals(1250L, slots.reserve("https://a:443", 1000L, 1L, 15L))
        now = 2000L
        slots.conclude(11L)
        slots.conclude(15L)
        assertEquals(250L, slots.reserve("https://a:443", 0L, 1L, 16L))
        slots.conclude(16L)
        now = 2250L
        assertEquals(0L, slots.reserve("https://b:443", 0L, 1L, 17L))
    }

    @Test fun conclusionFromOldNetworkCannotClearReplacementTask() {
        val slots = SharedOriginRetrySlots({ 1000L }, maxOrigins = 1)
        assertEquals(1000L, slots.reserve("https://a:443", 1000L, 1L, 11L))
        assertEquals(1000L, slots.reserve("https://b:443", 1000L, 2L, 12L))
        slots.conclude(11L)
        assertNull(slots.reserve("https://a:443", 1000L, 2L, 13L))
        slots.conclude(12L)
        assertEquals(1000L, slots.reserve("https://a:443", 1000L, 2L, 13L))
    }

    @Test fun liveCatchupCountsInFlightCharactersAndPreservesDataStatusOrder() {
        val inbox = LiveCatchupInbox(maxItems = 4, maxChars = 12L)
        val data = LiveCatchupEvent.Data(LiveConnection.Message("TimingData", "value", 100L, false))
        val status = LiveCatchupEvent.Status(null)
        assertTrue(inbox.offer(data, 8))
        assertTrue(inbox.offer(status, 4))
        val first = inbox.events.tryReceive().getOrThrow()
        assertEquals(data, first.event)
        inbox.consumed(first)
        assertTrue(inbox.offer(data, 8))
        val second = inbox.events.tryReceive().getOrThrow()
        assertEquals(status, second.event)
        // A slow external consumer still owns its in-flight entry.
        assertFalse(inbox.offer(status, 1))
        inbox.consumed(second)
        assertFalse(inbox.offer(status, 1))
        inbox.cancel()
        val itemLimit = LiveCatchupInbox(maxItems = 1, maxChars = 100)
        assertTrue(itemLimit.offer(data, 1))
        assertFalse(itemLimit.offer(status, 1))
        itemLimit.cancel()
    }

    @Test fun dnsAndTimeoutRetriesBackOffAndTerminate() {
        val dns = IOException("transport", UnknownHostException())
        val expected = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 16000L, 16000L, 16000L)
        assertEquals(expected, (1..8).map { NetworkRetryBudget.delayFor(dns, it) })
        assertEquals(C.TIME_UNSET, NetworkRetryBudget.delayFor(dns, 9))
        assertEquals(C.TIME_UNSET, NetworkRetryBudget.delayFor(SocketTimeoutException(), 100))
        assertNull(NetworkRetryBudget.delayFor(IOException("not a classified network failure"), 9))
    }

    @Test fun cancellationAndPermanentErrorsTakePrecedenceOverNestedTimeout() {
        val timeout = SocketTimeoutException()
        assertNull(NetworkRetryBudget.delayFor(java.io.InterruptedIOException().apply { initCause(timeout) }, 2))
        assertNull(NetworkRetryBudget.delayFor(java.io.FileNotFoundException().apply { initCause(timeout) }, 2))
        assertNull(NetworkRetryBudget.delayFor(InterruptedException().apply { initCause(timeout) }, 2))
        assertEquals(1000L, NetworkRetryBudget.delayFor(IOException("new load", timeout), 1))
    }

    @Test fun serviceRestartSurvivesLateDestructionAndStaleStart() {
        val gate = app.grandvisor.cast.local.CastServiceLifecycleGate()
        val first = Any()
        val second = Any()
        val old = requireNotNull(gate.request(0))
        assertNull(gate.request(100))
        assertTrue(gate.claim(old, first))
        assertNull(gate.request(6000))
        gate.stop()
        val next = requireNotNull(gate.request(7000))
        assertFalse(gate.destroy(first))
        assertFalse(gate.claim(old, first))
        gate.failed(old)
        assertTrue(gate.claim(next, second))
        assertFalse(gate.destroy(first))
        assertTrue(gate.owns(second))
        assertTrue(gate.destroy(second))
    }

    @Test fun failedAndExpiredServiceRequestsCannotClearReplacement() {
        val gate = app.grandvisor.cast.local.CastServiceLifecycleGate()
        val old = requireNotNull(gate.request(0))
        val replacement = requireNotNull(gate.request(6000))
        gate.failed(old)
        assertFalse(gate.claim(old, Any()))
        assertTrue(gate.claim(replacement, Any()))
        gate.stop()
        val retry = requireNotNull(gate.request(8000))
        gate.failed(retry)
        assertNotNull(gate.request(8001))
    }

    @Test fun bakedWindowRetainsExistingCeilingAndStartupThreshold() {
        assertEquals(12_000_000L, BakedCastStartupPolicy.STARTUP_MEDIA_US)
        assertEquals(20_000_000L, BakedCastStartupPolicy.ADVERTISED_MEDIA_US)
        assertEquals(28_000_000L, BakedCastStartupPolicy.RETAINED_MEDIA_US)
        assertTrue(BakedCastStartupPolicy.ready(3, 12_000_000L))
        assertFalse(BakedCastStartupPolicy.ready(2, 12_000_000L))
    }

    @Test fun bakedRecoveryIsSpecificToLiveWindowAndBoundedAcrossReadyCycles() {
        val budget = BakedLiveWindowRecoveryBudget()
        val code = PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        assertFalse(budget.tryRecover(code, false, 0))
        assertFalse(budget.tryRecover(PlaybackException.ERROR_CODE_IO_UNSPECIFIED, true, 0))
        assertTrue(budget.tryRecover(code, true, 0))
        assertFalse(budget.tryRecover(code, true, 4000)) // same recovery cycle
        budget.notReady()
        budget.ready()
        assertFalse(budget.tryRecover(code, true, 4999)) // real spacing boundary, not clock rollback
        assertTrue(budget.tryRecover(code, true, 5000))
        budget.ready() // duplicate READY must not reset a spent cycle
        assertFalse(budget.tryRecover(code, true, 10000))
        budget.notReady()
        budget.ready()
        assertTrue(budget.tryRecover(code, true, 10000))
        budget.notReady()
        budget.ready()
        assertFalse(budget.tryRecover(code, true, 59999)) // three recoveries in rolling minute
        assertTrue(budget.tryRecover(code, true, 60000))
        assertFalse(budget.tryRecover(code, true, 59999)) // stale clock
    }

    @Test fun fastCaptureUsesTwentyFiveFpsBudgetWithoutArtificialWarmupDelay() {
        val pacing = BakedCastCapturePacing.Controller()
        assertEquals(30L, pacing.nextDelayMs(0L, 10_000_000L))
        repeat(100) { assertEquals(30L, pacing.nextDelayMs(0L, 10_000_000L)) }
        val overloaded = BakedCastCapturePacing.Controller()
        assertTrue(overloaded.nextDelayMs(0L, 50_000_000L) >= 4L)
        assertEquals(0L, overloaded.nextDelayMs(0L, 50_000_000L, true))
    }
}
