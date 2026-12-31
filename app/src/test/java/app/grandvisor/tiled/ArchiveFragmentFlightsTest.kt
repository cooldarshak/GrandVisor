package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.launch

class ArchiveFragmentFlightsTest {
    private val media = FiniteArchiveMetadataReuse.FragmentKey("https://fixture/447", 0, 4,
        "init", 2_574_720_000L, 5_760_000L, 0)
    private fun key(label: String = "channel-1033", network: Any = "wifi",
                    start: Long = 1_000L, fragment: FiniteArchiveMetadataReuse.FragmentKey = media) =
        ArchiveFragmentFlights.Key(fragment, network, label, start)
    private val flights = ArchiveFragmentFlights()
    private val bytes = byteArrayOf(1,2,3,4)
    private val missing = ArchiveResponseFreshness.Outcome.MISSING_LIFETIME

    @Test fun coldStartupJoinsOnlyItsExactAdvancingProgrammeAndReadsValidatedBody() {
        val now = System.nanoTime()
        val unrelated = checkNotNull(flights.publish(key(label = "other")))
        unrelated.declared(bytes.size, now)
        unrelated.prefix(bytes, 3, now)
        assertNull(flights.joinColdProgramme(key(label = "other"), 4, now))
        unrelated.close()

        val publisher = checkNotNull(flights.publish(key(), coldProgramme = true))
        publisher.declared(bytes.size, now)
        assertNull(flights.joinColdProgramme(key(), 4, now))
        publisher.prefix(bytes, 1, now)
        assertNull(flights.joinColdProgramme(key(), 4, now))
        publisher.prefix(bytes, 3, now)
        assertNull(flights.joinColdProgramme(key(), 4, now + 51_000_000L))
        assertNull(flights.joinColdProgramme(key(network = "mobile"), 4, now))
        assertNull(flights.joinColdProgramme(key(fragment = media.copy(initDigest = "different")), 4, now))
        assertNull(flights.joinColdProgramme(key(), 3, now))
        val receiver = checkNotNull(flights.joinColdProgramme(key(), 4, now))
        assertNull(flights.joinColdProgramme(key(), 4, now))
        publisher.finish(bytes, missing, "wifi")
        val actual = receiver.takeStartup({ true }) { error("Unexpected early receipt") }
        assertArrayEquals(bytes, actual)
        assertNotSame(bytes, actual)
    }

    @Test fun coldStartupCanAbandonStalledOrRetiredProgramme() {
        for (retired in listOf(false, true)) {
            val registry = ArchiveFragmentFlights()
            val publisher = checkNotNull(registry.publish(key(), coldProgramme = true))
            val now = System.nanoTime() - 251_000_000L
            publisher.prefix(bytes, 3, now)
            val receiver = checkNotNull(registry.joinColdProgramme(key(), 4, now))
            if (retired) registry.clear()
            assertNull(receiver.takeStartup({ true }) { error("Unvalidated bytes cannot carry an early receipt") })
            publisher.close()
        }
    }

    @Test fun priorWakeBelongsToExactPublisherAndSurvivesLateRegistration() = kotlinx.coroutines.runBlocking {
        for (clear in listOf(false,true)) {
            val registry=ArchiveFragmentFlights()
            val first=requireNotNull(registry.publish(key()))
            val other=requireNotNull(registry.publish(key("other")))
            val waiter=launch(start=kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { first.awaitRetirement() }
            other.close()
            assertTrue(waiter.isActive)
            if (clear) registry.clear() else first.finish(bytes,missing,"wifi")
            kotlinx.coroutines.withTimeout(2000L) {
                waiter.join()
                first.awaitRetirement()
            }
        }
    }

    @Test fun retiringTheOriginalWaitDoesNotEndAnExactSubscribersRead() {
        for (revoked in listOf(false,true)) {
            val registry = ArchiveFragmentFlights()
            val publisher = checkNotNull(registry.publish(key()))
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val discarded = CountDownLatch(1)
            val valid = java.util.concurrent.atomic.AtomicBoolean(true)
            val body = bytes.copyOf()
            val original = FutureTask {
                publisher.readForSubscribers<ByteArray>(
                    authority = { valid.get() }, ownerCurrent = { true },
                    load = { cancelled ->
                        started.countDown()
                        check(release.await(2,TimeUnit.SECONDS))
                        if (!revoked) check(!cancelled())
                        body
                    },
                    deliverDetached = { publisher.finish(it,missing,"wifi") },
                    discard = { it.fill(0); discarded.countDown() })
            }
            val thread = Thread(original)
            thread.start()
            assertTrue(started.await(1,TimeUnit.SECONDS))
            assertNull(registry.successor(key(network = "mobile"),4))
            val survivor = checkNotNull(registry.successor(key(),4))
            thread.interrupt()
            thread.join(1_000)
            assertFalse(thread.isAlive)
            assertTrue(assertThrows(java.util.concurrent.ExecutionException::class.java) {
                original.get()
            }.cause is InterruptedException)
            assertNull(registry.successor(key(),4))
            valid.set(!revoked)
            release.countDown()
            val received = survivor.take(1_000)
            if (revoked) assertNull(received) else assertArrayEquals(bytes,received)
            assertTrue(discarded.await(1,TimeUnit.SECONDS))
            assertArrayEquals(ByteArray(4),body)
            assertNull(registry.join(key(),4))
            registry.clear()
        }
    }

    @Test fun cancelledAtFinalClaimStillDeliversTheOriginalUnmodifiedBodyToTheSuccessor() {
        val publisher = checkNotNull(flights.publish(key()))
        val successor = checkNotNull(flights.successor(key(),4))
        val body = bytes.copyOf()
        val discarded = CountDownLatch(1)
        val original = Thread.currentThread()
        assertThrows(java.io.InterruptedIOException::class.java) {
            publisher.readForSubscribers<ByteArray>(
                authority = { true },
                // The producer reports ownership, then the consumer loses
                // it on the final check immediately before claiming.
                ownerCurrent = { Thread.currentThread() !== original },
                load = { body },
                deliverDetached = { publisher.finish(it,missing,"wifi") },
                discard = { it.fill(0); discarded.countDown() })
        }
        assertArrayEquals(bytes,successor.take(1_000))
        assertTrue(discarded.await(1,TimeUnit.SECONDS))
        assertArrayEquals(ByteArray(4),body)
    }

    @Test fun lastSubscriberDepartureOrRegistryRetirementInterruptsTheSocketOwner() {
        for (clear in listOf(false,true)) {
            val registry = ArchiveFragmentFlights()
            val publisher = checkNotNull(registry.publish(key()))
            val opened = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val original = FutureTask {
                publisher.readForSubscribers<ByteArray>(
                    authority = { true }, ownerCurrent = { true },
                    load = {
                        opened.countDown()
                        try {
                            Thread.sleep(5_000)
                            error("Leaked socket")
                        } catch (cancel: InterruptedException) {
                            interrupted.countDown()
                            throw cancel
                        }
                    }, deliverDetached = { error("Stale delivery") }, discard = { it.fill(0) })
            }
            val thread = Thread(original)
            thread.start()
            assertTrue(opened.await(1,TimeUnit.SECONDS))
            val receiver = checkNotNull(registry.successor(key(),4))
            thread.interrupt()
            thread.join(1_000)
            assertFalse(thread.isAlive)
            assertEquals(1L,interrupted.count)
            if (clear) registry.clear()
            assertNull(receiver.take(0))
            assertTrue(interrupted.await(1,TimeUnit.SECONDS))
            registry.clear()
        }
    }

    @Test fun attachedOwnerKeepsOriginalBytesAndRetainsNormalPublicationOrder() {
        val publisher = checkNotNull(flights.publish(key()))
        val receiver = checkNotNull(flights.successor(key(),4))
        val result = publisher.readForSubscribers<ByteArray>(authority = { true }, ownerCurrent = { true },
            load = { bytes }, deliverDetached = { fail("unexpected detached delivery") },
            discard = { fail("attached worker owns the bytes") })
        assertSame(bytes, result)
        publisher.finish(result, missing, "wifi")
        assertArrayEquals(bytes,receiver.take(100))
    }

    @Test fun retiredPriorCannotBorrowProgressFromAnIdenticalNewFlight() {
        val first=checkNotNull(flights.publish(key()))
        first.declared(4,10L)
        assertNull(flights.progressingPublisher(key(),4,10L))
        first.prefix(bytes,3,20L)
        assertSame(first,flights.progressingPublisher(key(),4,20L))
        assertNull(flights.progressingPublisher(key(network="other"),4,20L))
        assertNull(flights.progressingPublisher(key(),4,50_000_021L))
        first.close()
        val second=checkNotNull(flights.publish(key()))
        second.declared(4,30L)
        second.prefix(bytes,3,40L)
        assertSame(second,flights.progressingPublisher(key(),4,40L))
        assertNotSame(first,flights.progressingPublisher(key(),4,40L))
        second.close()
    }

    @Test fun priorGraceRequiresTheSameLiveBodyWithRecentRealProgress() {
        val owner = checkNotNull(flights.publish(key()))
        val tick = 500_000_000L
        owner.declared(4, tick)
        assertFalse(flights.advancingPrior(key(), 4L, tick))
        owner.prefix(bytes, 1, tick)
        assertFalse(flights.advancingPrior(key(), 4L, tick))
        owner.prefix(bytes, 3, tick)
        assertTrue(flights.advancingPrior(key(), 4L, tick + 50_000_000L))
        assertFalse(flights.advancingPrior(key(), 4L, tick + 50_000_001L))
        assertFalse(flights.advancingPrior(key(), 4L, tick - 1L))
        assertFalse(flights.advancingPrior(key(), 3L, tick))
        assertFalse(flights.advancingPrior(key(network = "cell"), 4L, tick))
        assertFalse(flights.advancingPrior(key(start = 1_001L), 4L, tick))
        assertFalse(flights.advancingPrior(key(fragment = media.copy(initDigest = "next")), 4L, tick))
        owner.withdraw()
        assertFalse(flights.advancingPrior(key(), 4L, tick))
        owner.close()
        val new = checkNotNull(flights.publish(key()))
        new.declared(4, tick)
        new.progress(2, tick)
        assertTrue(flights.advancingPrior(key(), 4L, tick))
        flights.clear()
        assertFalse(flights.advancingPrior(key(), 4L, tick))
    }

    @Test fun subscriberIsSignalledForProgressButNeverReceivesAnUnvalidatedTail() {
        val source = checkNotNull(flights.publish(key()))
        val receiver = checkNotNull(flights.join(key(), 4))
        val observer = Prefix()
        val waiting = CountDownLatch(1)
        val take = FutureTask { receiver.takeIndexed(2_000, { waiting.countDown(); 2_000L }, observer) }
        Thread(take).start()
        assertTrue(waiting.await(1, TimeUnit.SECONDS))
        source.prefix(bytes, 3, 100L)
        assertTrue(observer.first.await(1, TimeUnit.SECONDS))
        assertArrayEquals(byteArrayOf(1, 2, 3, 0), observer.target)
        source.prefix(bytes, 4, 110L)
        assertFalse(take.isDone)
        source.close()
        assertNull(take.get(1, TimeUnit.SECONDS))
        assertArrayEquals(ByteArray(4), observer.target)
        assertEquals(1, observer.declines)
    }

    private class Prefix(private val onTail: () -> Unit = {}) : ProgressiveReadObserver {
        val first = CountDownLatch(1)
        val reads = mutableListOf<Triple<Int, Int, Long>>()
        var target: ByteArray? = null
        var declines = 0
        override fun buffer(bytes: ByteArray) = fail("Extent required")
        override fun declaredBuffer(bytes: ByteArray, exactExtent: Boolean) {
            assertTrue(exactExtent)
            assertNull(target)
            target = bytes
        }
        override fun read(bytes: ByteArray, offset: Int, count: Int, arrivedAt: Long) {
            assertSame(target, bytes)
            reads += Triple(offset, count, arrivedAt)
            if (offset > 0) onTail()
            first.countDown()
        }
        override fun decline() { declines++ }
    }

    @Test fun exactHeaderAndAdvancingBodiesCanUseLimitedRetrySlackFromBuild175() {
        // #10: the response declared its extent 10ms before fallback, but the
        // first body arrived another 177ms later. #43 and #47 had body progress.
        assertTrue(ArchiveFragmentFlights.extensionMs(286_061, 0, 10) > 177)
        assertTrue(ArchiveFragmentFlights.extensionMs(301_919, 256_000, 30) > 25)
        assertTrue(ArchiveFragmentFlights.extensionMs(307_314, 307_314 - 22_934, 150) > 387)
        assertEquals(0L, ArchiveFragmentFlights.extensionMs(307_314, 300_000, 251))
        assertEquals(0L, ArchiveFragmentFlights.extensionMs(307_314, 310_000, 0))
        assertEquals(0L, ArchiveFragmentFlights.extensionMs(0, 0, 0))
    }

    @Test fun validatedCompletionAfterSoftTimeoutKeepsPrivatePrefixAndPublishesExactlyOnce() {
        val source = checkNotNull(flights.publish(key()))
        val subscriber = checkNotNull(flights.join(key(), 4))
        val observer = Prefix()
        var polls = 0
        val result = subscriber.takeIndexed(0L, { 0L }, observer, {
            if (++polls == 1) {
                source.prefix(bytes, 3, System.nanoTime())
            } else {
                source.prefix(bytes, 4, System.nanoTime())
                source.finish(bytes, missing, "wifi")
            }
            300L
        })
        assertArrayEquals(bytes, result)
        assertSame(observer.target, result)
        assertEquals(listOf(0 to 3, 3 to 1), observer.reads.map { it.first to it.second })
        assertEquals(0, observer.declines)
        assertNull(flights.join(key(), 4))
        assertNull(subscriber.take(0))
    }

    @Test fun extensionCannotOverrideStaleIdentityExpiryOrQueueDeadline() {
        for (reason in listOf("network", "failure", "withdrawal", "noProgress", "stale", "deadline", "denied")) {
            val registry = ArchiveFragmentFlights()
            val source = checkNotNull(registry.publish(key()))
            val subscriber = checkNotNull(registry.join(key(), 4))
            var calls = 0
            val observer = Prefix()
            val result = subscriber.takeIndexed(0L, { 0L }, observer, {
                if (++calls == 1) {
                    if (reason != "noProgress")
                        source.prefix(bytes, 3, System.nanoTime() - if (reason == "stale") 1_000_000_000L else 0L)
                    if (reason == "withdrawal") source.withdraw()
                } else {
                    when (reason) {
                        "network" -> source.finish(bytes, missing, "other")
                        "failure" -> source.close()
                        "denied" -> source.finish(bytes, ArchiveResponseFreshness.Outcome.EXPIRED, "wifi")
                        "deadline" -> source.finish(bytes, missing, "wifi")
                        else -> fail("Unexpected retry after $reason")
                    }
                }
                if (calls > 1 && reason == "deadline") 0L else 300L
            })
            assertNull(result)
            observer.target?.let { assertArrayEquals(ByteArray(4), it) }
            registry.clear()
        }
    }

    @Test fun lateSubscriberUsesTheSamePrivateOwnerBeforeAndAfterValidatedEof() {
        val source = checkNotNull(flights.publish(key()))
        source.prefix(bytes, 2, 110L)
        val subscriber = checkNotNull(flights.join(key(), 4))
        val observer = Prefix()
        val take = FutureTask { subscriber.takeIndexed(2_000, null, observer) }
        Thread(take).start()
        assertTrue(observer.first.await(1, TimeUnit.SECONDS))
        assertNotSame(bytes, observer.target)
        assertArrayEquals(byteArrayOf(1,2,0,0), observer.target)
        source.prefix(bytes, 4, 193L)
        assertFalse(take.isDone)
        source.finish(bytes, missing, "wifi")
        bytes.fill(0)
        val result = take.get(1, TimeUnit.SECONDS)
        assertSame(observer.target, result)
        assertArrayEquals(byteArrayOf(1,2,3,4), result)
        assertEquals(listOf(Triple(0,2,110L), Triple(2,2,193L)), observer.reads)
        assertEquals(0, observer.declines)
    }

    @Test fun deliveryCallbackDoesNotBlockAnotherFlightOrReturnAfterRetirement() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { 1L }
        val scope = cache.scope("ua", "auth", "ent")
        val early = FiniteArchiveMetadataReuse.EarlyInput(checkNotNull(scope.fragmentTicket()), bytes.size)
        val source = checkNotNull(flights.publish(key()))
        val receiver = checkNotNull(flights.join(key(), bytes.size.toLong()))
        val started = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        source.finish(bytes, missing, "wifi", early)
        val task = FutureTask {
            receiver.take(1_000) {
                started.countDown()
                assertTrue(unblock.await(2, TimeUnit.SECONDS))
            }
        }
        Thread(task).start()
        try {
            assertTrue(started.await(1, TimeUnit.SECONDS))
            val another = FutureTask { checkNotNull(flights.publish(key(label = "another"))).close() }
            Thread(another).start()
            another.get(1, TimeUnit.SECONDS)
            flights.clear()
        } finally { unblock.countDown() }
        assertNull(task.get(1, TimeUnit.SECONDS))
    }

    @Test fun retryCannotBorrowPriorProgressOrAttachItsTailToWithdrawnScratch() {
        val source = checkNotNull(flights.publish(key()))
        val receiver = checkNotNull(flights.join(key(), 4))
        val observer = Prefix()
        source.prefix(bytes, 3, 110L)
        val take = FutureTask { receiver.takeIndexed(2_000, null, observer) }
        Thread(take).start()
        assertTrue(observer.first.await(1, TimeUnit.SECONDS))
        source.withdraw()
        source.declared(4, 200L)
        assertFalse(flights.advancingPrior(key(), 4, 200L))
        val retry = byteArrayOf(1,2,3,9)
        source.prefix(retry, 1, 210L)
        assertArrayEquals(byteArrayOf(1,0,0,0), source.copyPrefix(4, 0, null)?.first)
        source.prefix(retry, 4, 230L)
        source.finish(retry, missing, "wifi")
        assertArrayEquals(retry, take.get(1, TimeUnit.SECONDS))
        assertEquals(listOf(Triple(0,3,110L)), observer.reads)
        assertEquals(1, observer.declines)
        assertArrayEquals(ByteArray(4), observer.target)
    }

    @Test fun retirementDuringTailReconstructionWipesThePrivateCopy() {
        val source = checkNotNull(flights.publish(key()))
        val subscriber = checkNotNull(flights.join(key(), 4))
        val observer = Prefix { flights.clear() }
        source.prefix(bytes, 2, 110L)
        val take = FutureTask { subscriber.takeIndexed(2_000, null, observer) }
        Thread(take).start()
        assertTrue(observer.first.await(1, TimeUnit.SECONDS))
        source.prefix(bytes, 4, 120L)
        source.finish(bytes, missing, "wifi")
        assertNull(take.get(1, TimeUnit.SECONDS))
        assertEquals(1, observer.declines)
        assertArrayEquals(ByteArray(4), observer.target)
        assertArrayEquals(byteArrayOf(1,2,3,4), bytes)
    }

    @Test fun bothConsumersDeclineAnIncompleteRangeOrDeclaredBody() {
        for (length in listOf(4L, -1L)) {
            val request = key(fragment = media.copy(length = length))
            val source = checkNotNull(flights.publish(request))
            if (length < 0) source.declared(4, System.nanoTime())
            val first = checkNotNull(flights.join(request, 4))
            val next = checkNotNull(flights.successor(request, 4))
            source.finish(bytes.copyOf(3), missing, "wifi")
            assertNull(first.take(100))
            assertNull(next.take(100))
        }
    }

    @Test fun provisionalBodiesNeverReachTheAttestedSubscriber() {
        for (reason in listOf("network", "replaced", "cancel", "epoch", "unknownEnd")) {
            val registry = ArchiveFragmentFlights()
            val source = checkNotNull(registry.publish(key()))
            val subscriber = checkNotNull(registry.join(key(), 4))
            source.prefix(bytes, 2, 20L)
            val observer = Prefix()
            val take = FutureTask { subscriber.takeIndexed(2_000, null, observer) }
            Thread(take).start()
            assertTrue(observer.first.await(1, TimeUnit.SECONDS))
            if (reason != "unknownEnd") source.prefix(bytes, 4, 30L)
            val replacement = byteArrayOf(9,8,7,6)
            when (reason) {
                "network" -> source.finish(bytes, missing, "cell")
                "replaced" -> source.finish(replacement, missing, "wifi")
                "cancel" -> source.close()
                "epoch" -> registry.clear()
                else -> source.finish(bytes, missing, "wifi")
            }
            val result = take.get(1, TimeUnit.SECONDS)
            when (reason) {
                "replaced" -> assertArrayEquals(replacement, result)
                "unknownEnd" -> assertArrayEquals(bytes, result)
                else -> assertNull(result)
            }
            assertEquals(1, observer.declines)
            assertArrayEquals(ByteArray(4), observer.target)
            assertEquals(listOf(Triple(0,2,20L)), observer.reads)
        }
    }

    @Test fun partialJoinDeadlineCancelsOnlyItsOwnObserver() {
        val source = checkNotNull(flights.publish(key()))
        val subscriber = checkNotNull(flights.join(key(), 4))
        val observer = Prefix()
        source.prefix(bytes, 2, 33L)
        var runway = 50L
        assertNull(subscriber.takeIndexed(1_000, { runway.also { runway = 0L } }, observer))
        assertEquals(1, observer.declines)
        assertArrayEquals(ByteArray(4), observer.target)
        val replacement = checkNotNull(flights.join(key(), 4))
        source.finish(bytes, missing, "wifi")
        assertArrayEquals(bytes, replacement.take(100))
    }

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
