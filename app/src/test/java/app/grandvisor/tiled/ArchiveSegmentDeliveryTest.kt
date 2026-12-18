package app.grandvisor.tiled

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

/** Exercises production delivery with real owned ByteArrays and concurrent callers. */
class ArchiveSegmentDeliveryTest {
    @Test fun warmupUsesOwnedCacheAndForegroundGetsIndependentCopy() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = 64)
        val owned = ByteArray(12) { 0x35.toByte() }
        val productions = AtomicInteger()
        val delivery = ArchiveSegmentDelivery(cache, Any(), ArchiveSegmentSingleFlight(),
            checkOpen = {},
            composeAndPublish = { n -> productions.incrementAndGet(); cache.put(n, owned) })
        assertNull(delivery.obtain(7, copyForCaller = false))
        assertEquals(1, productions.get())
        val borrowed = requireNotNull(delivery.obtain(7, copyForCaller = true))
        assertNotSame(owned, borrowed)
        borrowed.fill(0)
        assertArrayEquals(ByteArray(12) { 0x35.toByte() }, owned)
        assertEquals(1, productions.get())
        assertEquals(1L, delivery.lookupTotals()["WARMUP_MISS"])
        assertEquals(1L, delivery.lookupTotals()["FOREGROUND_HIT"])
        assertEquals(0L, delivery.lookupTotals()["FOREGROUND_MISS"])
        cache.clear()
        assertArrayEquals(ByteArray(12), owned)
    }

    @Test fun foregroundJoinerSharesOnlyOneProducerEvenWithActiveWarmup() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = 64)
        val lock = Any()
        val started = CountDownLatch(1)
        val joined = CountDownLatch(2)
        val release = CountDownLatch(1)
        val productions = AtomicInteger()
        val flights = ArchiveSegmentSingleFlight { joined.countDown() }
        val delivery = ArchiveSegmentDelivery(cache, lock, flights, {},
            { n ->
                productions.incrementAndGet()
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                synchronized(lock) { cache.put(n, ByteArray(8) { 7 }) }
            })
        val workers = Executors.newFixedThreadPool(2)
        try {
            val warm = workers.submit<ByteArray?> { delivery.obtain(2, copyForCaller = false) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val playing = workers.submit<ByteArray?> { delivery.obtain(2, copyForCaller = true) }
            assertTrue(joined.await(2, TimeUnit.SECONDS))
            release.countDown()
            assertNull(warm.get(2, TimeUnit.SECONDS))
            assertArrayEquals(ByteArray(8) { 7 }, playing.get(2, TimeUnit.SECONDS))
            assertEquals(1, productions.get())
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun contestedCacheFailsRetryableAfterThreePublicationsNotInfiniteLoop() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 1, maxBytes = 16)
        val lock = Any()
        var attempts = 0
        val evictionCallbacks = mutableListOf<Int>()
        val delivery = ArchiveSegmentDelivery(cache, lock, ArchiveSegmentSingleFlight(), {},
            { number ->
                attempts++
                synchronized(lock) {
                    cache.put(number, ByteArray(4) { 1 })
                    cache.put(number + 1, ByteArray(4) { 2 })
                }
            },
            onEvictionRace = { _, retry -> evictionCallbacks += retry })
        val failure = assertThrows(ArchiveVodMediaException::class.java) {
            delivery.obtain(4, copyForCaller = true)
        }
        assertTrue(failure.retryable)
        assertEquals(3, attempts)
        assertEquals(listOf(1, 2), evictionCallbacks)
    }

    @Test fun cancelledWarmupIsRecoveredOnceButRepeatedCancellationFailsClosed() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = 64)
        val calls = AtomicInteger()
        val recovered = AtomicInteger()
        val delivery = ArchiveSegmentDelivery(cache, Any(), ArchiveSegmentSingleFlight(), {},
            { n ->
                if (calls.incrementAndGet() == 1) throw ArchiveWarmupCancelledException()
                cache.put(n, ByteArray(3) { 9 })
            },
            onCancelledWarmupRecovery = { recovered.incrementAndGet() })
        assertArrayEquals(ByteArray(3) { 9 }, delivery.obtain(6, copyForCaller = true))
        assertEquals(2, calls.get())
        assertEquals(1, recovered.get())
        val alwaysCancelled = ArchiveSegmentDelivery(
            BoundedArchiveFragmentCache(), Any(), ArchiveSegmentSingleFlight(), {},
            { throw ArchiveWarmupCancelledException() })
        assertThrows(ArchiveWarmupCancelledException::class.java) {
            alwaysCancelled.obtain(6, copyForCaller = true)
        }
    }

    @Test fun foregroundJoinerRecoversFromCancelledPrefetchWithoutDuplicatingProduction() {
        val lock = Any()
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = 64)
        val started = CountDownLatch(1)
        val registered = CountDownLatch(2)
        val release = CountDownLatch(1)
        val producers = AtomicInteger()
        val recovered = AtomicInteger()
        val delivery = ArchiveSegmentDelivery(
            cache, lock, ArchiveSegmentSingleFlight { registered.countDown() }, {},
            { key ->
                if (producers.incrementAndGet() == 1) {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    throw ArchiveWarmupCancelledException()
                }
                synchronized(lock) { cache.put(key, ByteArray(6) { 0x37 }) }
            }, onCancelledWarmupRecovery = { recovered.incrementAndGet() }
        )
        val workers = Executors.newFixedThreadPool(2)
        try {
            val prefetch = workers.submit {
                assertThrows(ArchiveWarmupCancelledException::class.java) {
                    delivery.obtain(12, copyForCaller = false)
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val foreground = workers.submit<ByteArray?> { delivery.obtain(12, copyForCaller = true) }
            assertTrue(registered.await(2, TimeUnit.SECONDS))
            release.countDown()
            prefetch.get(2, TimeUnit.SECONDS)
            val copy = requireNotNull(foreground.get(2, TimeUnit.SECONDS))
            assertArrayEquals(ByteArray(6) { 0x37 }, copy)
            assertEquals(2, producers.get())
            assertEquals(1, recovered.get())
            cache.clear()
            assertArrayEquals(ByteArray(6) { 0x37 }, copy)
            copy.fill(0)
        } finally {
            release.countDown()
            workers.shutdownNow()
        }
    }

    @Test fun socketTimeoutIsFailureButSeekInterruptIsCancellation() {
        val timeout = java.net.SocketTimeoutException("network timed out")
        assertEquals(ArchiveWarmupStopReason.FAILED,
            ArchiveWarmupFailurePolicy.classify(timeout, false, false))
        assertEquals(ArchiveWarmupStopReason.FAILED,
            ArchiveWarmupFailurePolicy.classify(IOException("wrapped", timeout), false, false))
        assertEquals(ArchiveWarmupStopReason.CANCELLED,
            ArchiveWarmupFailurePolicy.classify(timeout, false, true))
        assertEquals(ArchiveWarmupStopReason.CANCELLED,
            ArchiveWarmupFailurePolicy.classify(java.io.InterruptedIOException("seek interrupted"), false, false))
        assertEquals(ArchiveWarmupStopReason.CANCELLED,
            ArchiveWarmupFailurePolicy.classify(IOException("wrapped", ArchiveWarmupCancelledException()), false, false))
    }

    @Test fun failedWarmupIsVisibleAndDoesNotPoisonNextForegroundRequest() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = 64)
        val calls = AtomicInteger()
        val delivery = ArchiveSegmentDelivery(cache, Any(), ArchiveSegmentSingleFlight(), {},
            { n ->
                if (calls.incrementAndGet() == 1) throw IOException("network unavailable")
                cache.put(n, byteArrayOf(1, 2, 3))
            })
        assertThrows(IOException::class.java) {
            delivery.obtain(1, copyForCaller = false)
        }
        assertArrayEquals(byteArrayOf(1, 2, 3), delivery.obtain(1, copyForCaller = true))
        assertEquals(2, calls.get())
        assertEquals(ArchiveWarmupStopReason.FAILED,
            ArchiveWarmupFailurePolicy.classify(IOException("contains confidential URL"), false, false))
        assertEquals(ArchiveWarmupStopReason.CANCELLED,
            ArchiveWarmupFailurePolicy.classify(ArchiveWarmupCancelledException(), false, false))
        assertEquals(ArchiveWarmupStopReason.CANCELLED,
            ArchiveWarmupFailurePolicy.classify(IOException("closed"), true, false))
    }

    @Test fun supersededSeekCannotRetryOrBorrowStaleLease() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 3, maxBytes = 64)
        var generation = 1
        var calls = 0
        val delivery = ArchiveSegmentDelivery(cache, Any(), ArchiveSegmentSingleFlight(), {},
            { key ->
                calls++
                generation++
                if (key == 1) throw ArchiveWarmupCancelledException()
                cache.put(key, ByteArray(8) { 7 })
            })
        assertThrows(ArchiveWarmupCancelledException::class.java) {
            delivery.obtainLease(1) { generation == 1 }
        }
        assertEquals(1, calls)
        assertThrows(ArchiveWarmupCancelledException::class.java) {
            delivery.obtainLease(2) { generation == 2 }
        }
        assertEquals(2, calls)
        // New generation can reuse valid immutable cached bytes.
        val lease = delivery.obtainLease(2) { generation == 3 }
        try { assertEquals(8, lease.size) } finally { lease.close(); cache.clear() }
        assertEquals(2, calls)
    }

    @Test fun mediaLoaderLeaseUsesSharedPublicationAndSurvivesReplacement() {
        val cache = BoundedArchiveFragmentCache(maxEntries = 1, maxBytes = 64)
        val owned = ByteArray(12) { 7 }
        val calls = AtomicInteger()
        val delivery = ArchiveSegmentDelivery(cache, Any(), ArchiveSegmentSingleFlight(), {},
            { key -> calls.incrementAndGet(); cache.put(key, owned) })
        delivery.obtain(1, copyForCaller = false)
        val lease = delivery.obtainLease(1)
        cache.put(2, ByteArray(12) { 8 })
        val read = ByteArray(5)
        lease.readInto(read, 0, 4, 5)
        assertArrayEquals(ByteArray(5) { 7 }, read)
        assertEquals(1, calls.get())
        lease.close()
        assertArrayEquals(ByteArray(12), owned)
        cache.clear()
    }

    @Test fun fullWorkAdmissionBoundsWaitersAndCloseWakesQueuedProducer() {
        val admission = ArchiveWorkAdmission(maxWaiters = 1)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val active = workers.submit<Int> {
                admission.run(TimeUnit.SECONDS.toNanos(5)) {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    7
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val queued = workers.submit {
                waiting.countDown()
                assertThrows(IOException::class.java) {
                    admission.run(TimeUnit.SECONDS.toNanos(5)) { error("Closed admission ran queued work") }
                }
            }
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (admission.queued() == 0 && System.nanoTime() < deadline) Thread.yield()
            assertEquals(1, admission.queued())
            val failure = assertThrows(ArchiveVodMediaException::class.java) {
                admission.run(0L) { error("Over-budget admission ran work") }
            }
            assertTrue(failure.retryable)
            admission.close()
            queued.get(2, TimeUnit.SECONDS)
            release.countDown()
            assertEquals(7, active.get(2, TimeUnit.SECONDS).toInt())
            assertThrows(IOException::class.java) { admission.run(0L) { Unit } }
        } finally {
            release.countDown()
            admission.close()
            workers.shutdownNow()
        }
    }

    @Test fun queuedWorkUsesArrivalOrderAndCancelledHeadDoesNotStarveSuccessor() {
        val admission = ArchiveWorkAdmission(maxWaiters = 3)
        val workers = Executors.newFixedThreadPool(4)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(mutableListOf<Int>())
        fun awaitQueued(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (admission.queued() != count && System.nanoTime() < deadline) Thread.yield()
            assertEquals(count, admission.queued())
        }
        try {
            val active = workers.submit {
                admission.run(TimeUnit.SECONDS.toNanos(5)) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val cancelled = workers.submit {
                admission.run(TimeUnit.SECONDS.toNanos(5)) { error("Cancelled work ran") }
            }
            awaitQueued(1)
            val first = workers.submit { admission.run(TimeUnit.SECONDS.toNanos(5)) { order.add(1) } }
            awaitQueued(2)
            val second = workers.submit { admission.run(TimeUnit.SECONDS.toNanos(5)) { order.add(2) } }
            awaitQueued(3)
            cancelled.cancel(true)
            awaitQueued(2)
            release.countDown()
            active.get(2, TimeUnit.SECONDS)
            first.get(2, TimeUnit.SECONDS)
            second.get(2, TimeUnit.SECONDS)
            assertEquals(listOf(1, 2), order)
        } finally {
            release.countDown()
            admission.close()
            workers.shutdownNow()
        }
    }
    @Test fun transientForegroundFailureRetriesWholeFragmentOnce(){
        val cache=BoundedArchiveFragmentCache(3,64)
        var calls=0
        val delivery=ArchiveSegmentDelivery(cache,Any(),ArchiveSegmentSingleFlight(),{}, { n ->
            if(++calls==1)throw ArchiveVodMediaException("timeout",true,java.net.SocketTimeoutException())
            cache.put(n,ByteArray(8){1})
        })
        assertArrayEquals(ByteArray(8){1},delivery.obtain(1,true))
        assertEquals(2,calls)
        assertFalse(ArchiveSegmentNetworkRecovery.eligible(ArchiveVodMediaException("tls",true,javax.net.ssl.SSLException("untrusted"))))
        assertFalse(ArchiveSegmentNetworkRecovery.eligible(ArchiveVodMediaException("invalid",false,java.net.SocketTimeoutException())))
    }
    @Test fun validatedPreflightAndInstalledLoaderUseTheirOwnNetworkRetryAuthority() {
        val cache = BoundedArchiveFragmentCache(3,64)
        var attempts = 0
        val delivery = ArchiveSegmentDelivery(cache,Any(),ArchiveSegmentSingleFlight(),{}, { number ->
            if (++attempts % 2 == 1) throw ArchiveVodMediaException("timeout",true,java.net.SocketTimeoutException())
            cache.put(number,ByteArray(8){1})
        })

        delivery.prove(1)
        assertEquals(2, attempts)
        assertEquals(1L, delivery.lookupTotals()["FOREGROUND_MISS"])
        assertEquals(0L, delivery.lookupTotals()["WARMUP_MISS"])
        assertEquals(1L, delivery.lookupTotals()["RECOVERY_ATTEMPTED"])

        assertThrows(ArchiveVodMediaException::class.java) { delivery.obtainLease(2,loaderOwnsRetry = true) }
        assertEquals(3, attempts)
        delivery.obtainLease(2,loaderOwnsRetry = true).use { assertEquals(8,it.size) }
        assertEquals(4, attempts)
        assertEquals(1L, delivery.lookupTotals()["RECOVERY_ATTEMPTED"])
    }
    @Test fun expiredGroupCannotEnterEvenAnIdleLane() {
        val admission=ArchiveWorkAdmission(4)
        try{assertThrows(ArchiveVodMediaException::class.java){admission.run(0L){error("Expired idle group ran")}}}
        finally{admission.close()}
    }
    @Test fun noWireAdmissionUsesOuterRetryBudgetWithoutImmediateGroupReplay() {
        for(reason in app.grandvisor.OriginAdmissionReason.entries){
            val admission=app.grandvisor.OriginAdmissionException(reason,"fixture")
            var attempts=0
            val delivery=ArchiveSegmentDelivery(BoundedArchiveFragmentCache(),Any(),ArchiveSegmentSingleFlight(),{}, {
                attempts++
                throw ArchiveVodMediaException("admission",true,admission)
            })
            assertThrows(ArchiveVodMediaException::class.java){delivery.obtain(1,true)}
            assertEquals(1,attempts)
            assertEquals(0L,delivery.lookupTotals()["RECOVERY_ATTEMPTED"])
            assertTrue(CaptureFailure.from(admission).retryable)
        }
    }
    @Test fun transientRetryUsesOriginalGroupDeadline() {
        val cache=BoundedArchiveFragmentCache(3,64)
        var now=0L
        var attempts=0
        val starts=mutableListOf<Long>()
        val delivery=ArchiveSegmentDelivery(cache,Any(),ArchiveSegmentSingleFlight(),{}, {},
            composeAndPublishAt={ number,start ->
                starts += start
                if (++attempts==1) {
                    now=TimeUnit.SECONDS.toNanos(24)
                    throw ArchiveVodMediaException("timeout",true,java.net.SocketTimeoutException())
                }
                cache.put(number,ByteArray(2))
            }, nowNs={now})
        assertNotNull(delivery.obtain(1,true))
        assertEquals(listOf(0L,0L),starts)
        assertEquals(1L,delivery.lookupTotals()["RECOVERY_ATTEMPTED"])
    }

    @Test fun expiredRecoveryDoesNotStartAnotherRead() {
        var now=0L
        var attempts=0
        val delivery=ArchiveSegmentDelivery(BoundedArchiveFragmentCache(),Any(),ArchiveSegmentSingleFlight(),{}, {},
            composeAndPublishAt={ _,_ ->
                attempts++
                now=TimeUnit.SECONDS.toNanos(25)
                throw ArchiveVodMediaException("timeout",true,java.net.SocketTimeoutException())
            }, nowNs={now})
        assertThrows(ArchiveVodMediaException::class.java) { delivery.obtain(1,true) }
        assertEquals(1,attempts)
        assertEquals(1L,delivery.lookupTotals()["RECOVERY_EXHAUSTED"])
    }

    @Test fun secondTransientFailureCountsOneExhaustedRecovery() {
        var attempts = 0
        val delivery = ArchiveSegmentDelivery(BoundedArchiveFragmentCache(), Any(),
            ArchiveSegmentSingleFlight(), {}, { _ ->
                attempts++
                throw ArchiveVodMediaException("timeout", true, java.net.SocketTimeoutException())
            })
        assertThrows(ArchiveVodMediaException::class.java) { delivery.obtain(1, true) }
        assertEquals(2, attempts)
        assertEquals(1L, delivery.lookupTotals()["RECOVERY_ATTEMPTED"])
        assertEquals(1L, delivery.lookupTotals()["RECOVERY_EXHAUSTED"])
    }

    @Test fun transientRetryDoesNotOverrideSupersededSelection() {
        var current = true
        var attempts = 0
        val delivery = ArchiveSegmentDelivery(BoundedArchiveFragmentCache(), Any(),
            ArchiveSegmentSingleFlight(), {}, { _ ->
                attempts++
                current = false
                throw ArchiveVodMediaException("timeout", true, java.net.SocketTimeoutException())
            })
        assertThrows(ArchiveVodMediaException::class.java) { delivery.obtain(1, true) { current } }
        assertEquals(1, attempts)
        assertEquals(0L, delivery.lookupTotals()["RECOVERY_ATTEMPTED"])
    }

}
