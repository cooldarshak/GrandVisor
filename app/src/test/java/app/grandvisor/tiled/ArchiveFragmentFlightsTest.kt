package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ArchiveFragmentFlightsTest {
    private val media = FiniteArchiveMetadataReuse.FragmentKey("https://fixture/447", 0, 4,
        "init", 2_574_720_000L, 5_760_000L, 0)
    private fun key(label: String = "channel-1033", network: Any = "wifi",
                    start: Long = 1_000L, fragment: FiniteArchiveMetadataReuse.FragmentKey = media) =
        ArchiveFragmentFlights.Key(fragment, network, label, start)
    private val flights = ArchiveFragmentFlights()
    private val bytes = byteArrayOf(1,2,3,4)
    private val missing = ArchiveResponseFreshness.Outcome.MISSING_LIFETIME

    @Test fun aCutLosingRunwayDetachesOnlyItsSubscriber() {
        val publisher = flights.publish(key())!!
        val waiting = flights.join(key(), 4)!!
        var checks = 0
        assertNull(waiting.takeUntil(2_000, runwayMs = { if (checks++ == 0) 30 else 0 }))
        val successor = flights.join(key(), 4)!!
        publisher.finish(bytes, missing, "wifi")
        assertArrayEquals(bytes, successor.take(0))
    }

    @Test fun inspectedEarlyReadsAreCreditedOnceAcrossDeliveryPaths() {
        for (directFirst in listOf(true, false)) {
            val owner = FiniteArchiveMetadataReuse(replaySnapshots = true) { 1L }
            val scope = owner.scope("ua", "auth", "ent")
            val ticket = checkNotNull(scope.fragmentTicket())
            val early = FiniteArchiveMetadataReuse.EarlyInput(ticket, bytes.size)
            val cap = FiniteArchiveMetadataReuse.BASE_FRAGMENT_BYTES
            val source = flights.publish(key())!!
            val receiver = flights.join(key(), 4)!!
            assertTrue(scope.rememberReplayFragment(media, bytes, 500, cap, ticket, "wifi",
                optional = true, early = early))
            source.finish(bytes, ArchiveResponseFreshness.Outcome.FRESH, "wifi", early)
            assertNull(flights.join(key(), 4))
            assertTrue(scope.hasFragments(listOf(media), cap, "wifi"))
            val cached = scope.fragmentHit(media, cap, "wifi", requireNetworkScope = true)!!.usage
            var direct: FiniteArchiveMetadataReuse.FragmentUsage? = null
            assertArrayEquals(bytes, receiver.take(0) { direct = it })
            assertNotNull(direct)
            assertTrue(scope.sourceStats().contains("earlyCacheBytes=0 earlyFlightBytes=0"))
            val first = if (directFirst) direct else cached
            scope.consumedSources(arrayOf(first))
            if (directFirst) assertTrue(scope.sourceStats().contains("usefulBytes=0 reusedBytes=0"))
            scope.consumedSources(arrayOf(cached, direct))
            assertTrue(scope.sourceStats().contains(if (directFirst) "earlyCacheBytes=0 earlyFlightBytes=4"
                else "earlyCacheBytes=4 earlyFlightBytes=0"))
            assertTrue(scope.sourceStats().contains("usefulBytes=4"))
        }
    }

    @Test fun rejectedAndRetiredEarlyTransfersCannotClaimInspection() {
        val owner = FiniteArchiveMetadataReuse(replaySnapshots = true) { 1L }
        val scope = owner.scope("ua", "auth", "ent")
        val early = FiniteArchiveMetadataReuse.EarlyInput(scope.fragmentTicket()!!, bytes.size)
        val source = flights.publish(key())!!
        val receiver = flights.join(key(), 4)!!
        source.finish(bytes, missing, "mobile", early)
        assertNull(receiver.take(0) { fail("wrong network") })
        val next = flights.publish(key())!!
        val valid = flights.join(key(), 4)!!
        next.finish(bytes, missing, "wifi", early)
        var direct: FiniteArchiveMetadataReuse.FragmentUsage? = null
        assertArrayEquals(bytes, valid.take(0) { direct = it })
        owner.clear()
        scope.consumedSources(arrayOf(direct))
        assertFalse(early.inspected)
    }

    @Test fun segment447JoinsOnlyOverlappingReadsAndNeverReplaysMissingLifetime() {
        val source = flights.publish(key())!!
        val receiver = flights.join(key(), 4)!!
        assertNull(flights.join(key(), 4))
        val started = CountDownLatch(1)
        val read = FutureTask { started.countDown(); receiver.take(2_000) }
        val worker = Thread(read)
        worker.start()
        assertTrue(started.await(1, TimeUnit.SECONDS))
        source.finish(bytes, missing, "wifi")
        bytes.fill(0)
        assertArrayEquals(byteArrayOf(1,2,3,4), read.get(2, TimeUnit.SECONDS))
        assertNull(flights.join(key(), 4))
        assertNull(receiver.take(0))
        source.close()
        worker.join(1000)
        assertFalse(worker.isAlive)
    }

    @Test fun differentRenditionClockNetworkRangeOrChannelCannotJoin() {
        val source = flights.publish(key())!!
        assertNull(flights.join(key(network="mobile"),4))
        assertNull(flights.join(key(start=1_001),4))
        assertNull(flights.join(key(label="channel-1005"),4))
        for (other in listOf(media.copy(uri="other"),media.copy(offset=1),media.copy(length=3),
            media.copy(initDigest="new"),media.copy(startUs=10),media.copy(durationUs=10),
            media.copy(discontinuity=1))) assertNull(flights.join(key(fragment=other),4))
        val receiver = flights.join(key(),4)!!
        source.finish(bytes,missing,"mobile")
        assertNull(receiver.take(100))
    }

    @Test fun missingAndExplicitlyFreshCanJoinButDeniedOrAmbiguousCannot() {
        for (outcome in ArchiveResponseFreshness.Outcome.values()) {
            val source = flights.publish(key())!!
            val receiver = flights.join(key(),4)!!
            source.finish(bytes,outcome,"wifi")
            val result = receiver.take(100)
            if (outcome == missing || outcome == ArchiveResponseFreshness.Outcome.FRESH)
                assertArrayEquals(bytes,result)
            else assertNull(result)
        }
        val source = flights.publish(key())!!
        val receiver = flights.join(key(),3)!!
        source.finish(bytes,missing,"wifi")
        assertNull(receiver.take(100))
    }

    @Test fun cancelledOrTimedOutSubscriberCannotRetireThePlayerRead() {
        val source = flights.publish(key())!!
        val timed = flights.join(key(),4)!!
        assertNull(timed.take(0))
        val cancelled = flights.join(key(),4)!!
        Thread.currentThread().interrupt()
        try {
            cancelled.take(2000)
            fail("Interrupted subscriber must unwind")
        } catch (_: InterruptedException) {
            // The publisher still belongs to the running programme.
        } finally { Thread.interrupted() }
        val next = flights.join(key(),4)!!
        source.finish(bytes,missing,"wifi")
        assertArrayEquals(bytes,next.take(100))
        assertNull(cancelled.take(0))
    }

    @Test fun sourceFailureAndLateCloseCannotDamageReplacement() {
        val old = flights.publish(key())!!
        val cancelled = flights.join(key(),4)!!
        old.close()
        assertNull(cancelled.take(100))
        val replacement = flights.publish(key())!!
        val next = flights.join(key(),4)!!
        old.finish(byteArrayOf(9),missing,"wifi")
        replacement.finish(bytes,missing,"wifi")
        assertArrayEquals(bytes,next.take(100))
    }

    @Test fun clearingPlaybackOrChangingAccountDetachesExistingWaiters() {
        val cache = FiniteArchiveMetadataReuse { 100L }
        val first = cache.scope("ua","one","auth")
        val active = first.activeTransfers()!!
        val source = active.publish(key())!!
        val subscriber = active.join(key(),4)!!
        val second = cache.scope("ua","two","auth")
        source.finish(bytes,missing,"wifi")
        assertNull(subscriber.take(100))
        assertNull(first.activeTransfers())
        assertNotSame(active,second.activeTransfers())
        val later = second.activeTransfers()!!
        val programme = later.publish(key())!!
        val waiting = later.join(key(),4)!!
        second.trimFragments()
        assertNotSame(later,second.activeTransfers())
        programme.finish(bytes,missing,"wifi")
        assertNull(waiting.take(100))
        cache.clear()
    }

    @Test fun retiringCacheWipesDeliveredCopiesBeforeTheyCanLeaveTheOldEpoch() {
        val source = flights.publish(key())!!
        val subscriber = flights.join(key(), 4)!!
        source.finish(bytes, missing, "wifi")
        flights.clear()

        assertNull(subscriber.take(100))
        assertNull(flights.publish(key()))
        assertNull(flights.join(key(), 4))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), bytes)
    }
}
