package app.grandvisor.tiled

import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.CameraDecision
import app.grandvisor.ProgrammeRecovery
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.*

class RollingFeedPreparationTest {
    private val programme = F1DashFeedCapture.Feed("profile", "https://example.test/offer.mpd", 540,
        listOf("https://example.test/sibling.mpd"))
    private val network = DefaultNetworkEpochReducer.Snapshot(2, true, 11)
    private val transport = Any()
    private val authority = RollingFeedAuthority("ua", "account", "entitlement", transport)
    private val body = Any()
    private val window = PublishedMediaWindow(7_000, 10_000)

    private fun staged(responseExpiry: Long = 2_500, snapshot: DefaultNetworkEpochReducer.Snapshot = network) =
        RollingFeedHandoff(programme, authority, snapshot, 1_000, responseExpiry, window, body)

    @Test fun playbackClaimsAnExactOpenedReadOnceWithoutWaitingForAQueuedForecast() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val owner = this
        val opened = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val offer = object : RollingFeedPreparation {
            override val window = this@RollingFeedPreparationTest.window
            override fun reusable(nowMs: Long) = true
            override fun close() = Unit
        }
        val queued = programme.copy(preferredHeight = 720)
        pool.retain(listOf(programme, queued), 1_000L)
        val producer = async {
            pool.acquire(owner, programme, 2_500L) {
                opened.complete(Unit)
                release.await()
                offer
            }
        }
        withTimeout(1_000L) { opened.await() }
        val queuedProducer = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner, queued, 2_500L) { error("Retired forecast acquired the network permit") }
        }
        try {
            assertNull(pool.takeOpened(queued, 700L) { true })
            assertNull(pool.takeOpened(queued, 700L, retireQueued = true) { true })
            assertNull(queuedProducer.await())
            assertNull(pool.acquire(owner, queued, 2_500L) { error("Stale subscriber reopened the foreground input") })
            assertNull(pool.takeOpened(programme.copy(alternativeManifestUrls = emptyList()), 700L) { true })
            var retired = false
            val stale = async(start = CoroutineStart.UNDISPATCHED) { pool.takeOpened(programme, 700L) { !retired } }
            val current = async(start = CoroutineStart.UNDISPATCHED) {
                pool.takeOpened(programme.copy(label = "new slot"), 700L) { true }
            }
            assertFalse(current.isCompleted)
            retired = true
            release.complete(Unit)
            assertNull(stale.await())
            assertSame(offer, current.await())
            assertNull(pool.takeOpened(programme, 700L) { true })
            joinAll(producer, queuedProducer)
        } finally {
            release.complete(Unit)
            pool.close()
        }
    }

    @Test fun shortPlaybackDeadlineLeavesTheOriginalReadReusable() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val owner = this
        val opened = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val offer = object : RollingFeedPreparation {
            override val window = this@RollingFeedPreparationTest.window
            override fun reusable(nowMs: Long) = true
            override fun close() = Unit
        }
        pool.retain(listOf(programme), 1_000L)
        val producer = async {
            pool.acquire(owner, programme, 2_500L) {
                opened.complete(Unit)
                release.await()
                offer
            }
        }
        try {
            withTimeout(1_000L) { opened.await() }
            assertNull(pool.takeOpened(programme, 10L) { true })
            assertFalse(producer.isCompleted)
            release.complete(Unit)
            assertSame(window, producer.await())
            assertSame(offer, pool.takeReady(programme, 1_000L))
        } finally {
            release.complete(Unit)
            pool.close()
        }
    }

    @Test fun foregroundTakesOnlyACompletedExactForecastWithinItsOriginalLifetime() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var closed = 0
        fun newOffer() = object : RollingFeedPreparation {
            override val window = this@RollingFeedPreparationTest.window
            override fun reusable(nowMs: Long) = nowMs < 1_200L
            override fun close() { closed++ }
        }
        val offer = newOffer()
        val renamed = programme.copy(label = "replacement-slot")
        pool.retain(listOf(programme), 1_000L)
        val forecast = async {
            pool.acquire(this, programme, 2_500L) {
                started.complete(Unit)
                release.await()
                offer
            }
        }
        try {
            withTimeout(1_000L) { started.await() }
            assertNull(pool.takeReady(renamed, 1_050L))
        } finally { release.complete(Unit) }
        assertSame(window, forecast.await())
        assertNull(pool.takeReady(renamed.copy(preferredHeight = 720), 1_100L))
        assertNull(pool.takeReady(renamed.copy(alternativeManifestUrls = emptyList()), 1_100L))
        assertSame(offer, pool.takeReady(renamed, 1_100L))
        assertNull(pool.takeReady(renamed, 1_100L))
        assertEquals(0, closed)
        offer.close()
        assertSame(window, pool.acquire(this, programme, 2_500L) { newOffer() })
        assertNull(pool.takeReady(renamed, 1_200L))
        assertEquals(2, closed)
        pool.close()
        assertEquals(2, closed)
    }

    @Test fun detectedEventPromotesTheExactQueuedForecastAheadOfOtherSpeculation() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val other = programme.copy(label = "other", manifestUrl = "https://example.test/other.mpd")
        val owner = this
        val order = mutableListOf<String>()
        pool.retain(listOf(other, programme), 1_000L)
        pool.permits.acquire()
        suspend fun load(feed: F1DashFeedCapture.Feed): RollingFeedPreparation {
            order.add(feed.label)
            return object : RollingFeedPreparation {
                override val window = this@RollingFeedPreparationTest.window
                override fun reusable(nowMs: Long) = true
                override fun close() = Unit
            }
        }
        val unrelated = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner, other, 2_000L) { load(other) }
        }
        val forecast = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner, programme, 2_500L) { load(programme) }
        }
        yield()
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner, programme, 2_500L, CameraDecision.ReadPriority.DIRECTOR) {
                error("A detected event must join the existing forecast")
            }
        }
        pool.permits.release()
        withTimeout(1_000L) {
            assertSame(window, request.await())
            assertSame(window, forecast.await())
            assertSame(window, unrelated.await())
        }
        assertEquals(listOf(programme.label, other.label), order)
        pool.close()
    }

    @Test fun retainedReadinessStaysBoundToTheOriginalProbeAndExpiry() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val second = programme.copy(label = "other", manifestUrl = "https://example.test/other.mpd")
        val probe = object : RollingFeedPreparation {
            override val window = this@RollingFeedPreparationTest.window
            override fun reusable(nowMs: Long) = nowMs < 2_000L
            override fun close() = Unit
        }
        pool.retain(listOf(programme), 1_000)
        assertSame(window, pool.acquire(this, programme, 2_500) { probe })
        val proof = PublishedWindowProof(programme, probe, untilUtcMs = 9_000, expiresAtMs = 1_800)
        pool.retain(listOf(second, programme), 1_100)
        assertTrue(proof.covers(pool.ready, 9_000, 1_100))
        assertFalse(proof.covers(pool.ready, 9_001, 1_100))
        assertFalse(proof.covers(pool.ready, 9_000, 1_800))
        assertFalse(proof.covers(pool.ready, 9_000, 1_100, programme.copy(preferredHeight = 720)))
        assertFalse(PublishedWindowProof(programme, probe, 9_000, 3_000).covers(pool.ready, 9_000, 2_000))
        assertSame(probe, pool.ready.remove(programme))
        assertFalse(proof.covers(pool.ready, 9_000, 1_100))
        val replacement = object : RollingFeedPreparation by probe {}
        assertSame(window, pool.acquire(this, programme, 2_500) { replacement })
        assertFalse(proof.covers(pool.ready, 9_000, 1_100))
        pool.close()
    }

    @Test fun directorSharesManualPermitAndCannotRenameOrRetirePickerClaim() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1000L }
        val picker = listOf(programme)
        val duplicate = programme.copy(label = "director")
        val extra = programme.copy(label = "other", manifestUrl = "https://example.test/other.mpd")
        val owner = this
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var closed = 0
        fun offer() = object : RollingFeedPreparation {
            override val window = PublishedMediaWindow(7_000,10_000)
            override fun reusable(nowMs: Long) = true
            override fun close() { closed++ }
        }
        pool.retain(picker,1000)
        val manual = async {
            pool.acquire(owner,programme,2500) {
                started.complete(Unit)
                release.await()
                offer()
            }
        }
        withTimeout(2000) { started.await() }
        val added = pool.retainAlongside(picker,listOf(duplicate,extra,extra),1000)
        assertEquals(listOf(extra),added)
        val director = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,added.single(),2500) {
                check(release.isCompleted)
                offer()
            }
        }
        yield()
        assertFalse(director.isCompleted)
        release.complete(Unit)
        assertNotNull(manual.await())
        assertNotNull(director.await())
        assertEquals(setOf(programme,extra),pool.ready.keys)
        pool.retainAlongside(picker,emptyList(),1100)
        assertEquals(setOf(programme),pool.ready.keys)
        assertEquals(1,closed)
        pool.close()
        assertEquals(2,closed)
    }

    @Test fun successorJoinsOnePendingReadWithoutInheritingOldPresentation() = runBlocking<Unit> {
        val pool=PublishedReadPool(1) { 1000L }
        // The real handoff registers its target before dispatching a waiter.
        pool.retain(listOf(programme),1000L)
        var opened=0
        var closed=0
        val start=CompletableDeferred<Unit>()
        val resume=CompletableDeferred<Unit>()
        val owner=this
        val offer=object:RollingFeedPreparation {
            override val window=PublishedMediaWindow(7_000,10_000)
            override fun reusable(nowMs:Long)=true
            override fun close() { closed++ }
        }
        val first=launch {
            pool.acquire(owner,programme,2500) {
                opened++
                start.complete(Unit)
                resume.await()
                offer
            }
        }
        withTimeout(1000) { start.await() }
        first.cancelAndJoin()
        pool.retain(listOf(programme),1000)
        val second=async(start=CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,2500) { error("duplicate request") }
        }
        resume.complete(Unit)
        assertSame(offer.window,second.await())
        assertEquals(1,opened)
        pool.retain(listOf(programme.copy(preferredHeight=720)),1100)
        assertEquals(1,closed)
        pool.close()
        assertEquals(1,closed)
    }

    @Test fun lastIndependentWaiterRetiresReadButCannotReturnItsPermitEarly() = runBlocking<Unit> {
        val pool=PublishedReadPool(1) { 1000L }
        val owner=this
        val started=CompletableDeferred<Unit>()
        val retiring=CompletableDeferred<Unit>()
        val finish=CompletableDeferred<Unit>()
        val first=launch {
            pool.acquire(owner,programme,2500L) {
                try { started.complete(Unit); awaitCancellation() }
                finally { withContext(NonCancellable) { retiring.complete(Unit); finish.await() } }
            }
        }
        try {
            withTimeout(2000L) { started.await() }
            val second=launch(start=CoroutineStart.UNDISPATCHED) {
                pool.acquire(owner,programme,2500L) { error("duplicate") }
            }
            first.cancelAndJoin()
            assertFalse(retiring.isCompleted)
            second.cancelAndJoin()
            withTimeout(2000L) { retiring.await() }
            assertEquals(0,pool.permits.availablePermits)
        } finally { finish.complete(Unit); pool.close() }
        withTimeout(2000L) { while (pool.permits.availablePermits == 0) yield() }
        assertTrue(pool.ready.isEmpty())
    }

    @Test fun removedTargetCannotReopenAndExpiredCompletionIsDiscarded() = runBlocking<Unit> {
        val pool=PublishedReadPool(1) { 1500L }
        pool.retain(emptyList(),1000L)
        var opened=0
        assertNull(pool.acquire(this,programme,2500L) { opened++; null })
        assertEquals(0,opened)
        pool.retain(listOf(programme),1000L)
        var closed=0
        assertNull(pool.acquire(this,programme,2500L) {
            object:RollingFeedPreparation {
                override val window=PublishedMediaWindow(7_000,10_000)
                override fun reusable(nowMs:Long)=nowMs<1500L
                override fun close() { closed++ }
            }
        })
        assertEquals(1,closed)
        assertTrue(pool.ready.isEmpty())
        pool.close()
    }

    @Test fun reducedCapacityRetainsRenamedReadAndHonoursTheShorterSubscriberDeadline() = runBlocking<Unit> {
        val pool = PublishedReadPool(3) { 1_010L }
        val owner = this
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val renamed = programme.copy(label = "slot-2")
        val offer = object : RollingFeedPreparation {
            override val window = PublishedMediaWindow(7_000,10_000)
            override fun reusable(nowMs: Long) = nowMs < 1_200L
            override fun close() = Unit
        }
        val first = async {
            pool.acquire(owner,programme,2_500) {
                started.complete(Unit)
                release.await()
                offer
            }
        }
        withTimeout(1_000) { started.await() }
        pool.resize(1)
        pool.retain(listOf(renamed),1_000)
        assertEquals(0,pool.permits.availablePermits)
        assertNull(withTimeout(1_000) {
            pool.acquire(owner,renamed,25) { error("duplicate request") }
        })
        assertTrue(first.isActive)
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,renamed,1_000) { error("duplicate request") }
        }
        release.complete(Unit)
        assertSame(offer.window,second.await())
        assertSame(offer.window,first.await())
        assertSame(offer,pool.ready[renamed])
        assertNull(pool.ready[programme])
        pool.retain(listOf(programme),1_010)
        assertSame(offer.window,pool.acquire(owner,programme,1_000) { error("reopened fresh offer") })
        pool.retain(listOf(programme),1_200)
        assertTrue(pool.ready.isEmpty())
        pool.close()
    }

    @Test fun capacityChangesDrainOwnersAndCancellationReturnsOnlyGrantedSlots() = runBlocking<Unit> {
        val slots = PublishedReadPermits(2)
        slots.acquire()
        slots.acquire()
        slots.resize(1)
        val cancelled = launch(start = CoroutineStart.UNDISPATCHED) { slots.acquire() }
        cancelled.cancelAndJoin()
        slots.release()
        assertEquals(0,slots.availablePermits)
        val granted = launch(start = CoroutineStart.UNDISPATCHED) {
            slots.acquire()
            try { awaitCancellation() } finally { slots.release() }
        }
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            slots.acquire()
            slots.release()
        }
        slots.resize(2)
        granted.cancelAndJoin()
        withTimeout(1_000) { waiting.await() }
        assertEquals(1,slots.availablePermits)
        slots.release()
        assertEquals(2,slots.availablePermits)
    }

    @Test fun expiredQueuedProducerCannotOpenAfterAJoinOrBlockTheNextLane() = runBlocking<Unit> {
        var now = 1_000L
        val pool = PublishedReadPool(1) { now }
        val owner = this
        var opened = 0
        pool.permits.acquire()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,2_500L) { opened++; null }
        }
        yield()
        now = 3_400L
        val join = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,2_500L) { opened++; null }
        }
        now = 3_500L
        pool.permits.release()
        assertNull(first.await())
        assertNull(join.await())
        assertEquals(0,opened)
        pool.acquire(owner,programme,2_500L) { opened++; null }
        assertEquals(1,opened)
        assertEquals(1,pool.permits.availablePermits)
        pool.close()
    }

    @Test fun programmeWaitKeepsTheSharedProducerWithoutHoldingAPermit() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val owner = this
        val waiting = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        var opened = 0
        val first = async {
            pool.acquire(owner,programme,2_500L,beforeOpen={
                waiting.complete(Unit)
                resume.await()
                true
            }) {
                opened++
                object : RollingFeedPreparation {
                    override val window = this@RollingFeedPreparationTest.window
                    override fun reusable(nowMs: Long) = true
                    override fun close() = Unit
                }
            }
        }
        withTimeout(1_000) { waiting.await() }
        assertEquals(1,pool.permits.availablePermits)
        val joined = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,2_500L,beforeOpen={ error("unexpected second waiter") }) {
                error("duplicate request")
            }
        }
        assertEquals(0,opened)
        resume.complete(Unit)
        assertSame(window,first.await())
        assertSame(window,joined.await())
        assertEquals(1,opened)
        pool.close()
    }

    @Test fun programmeWaitDoesNotExtendTheOriginalProbeDeadline() = runBlocking<Unit> {
        var now = 1_000L
        val pool = PublishedReadPool(1) { now }
        val expired = pool.acquire(this,programme,500L,beforeOpen={
            now += 500L
            true
        }) { error("expired probe reached the network") }
        assertNull(expired)
        assertEquals(1,pool.permits.availablePermits)
        pool.close()
    }

    @Test fun programmeRefillDuringPermitWaitKeepsTheOriginalManifestRequestAndItsSubscribers() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val initiallyAdmitted = CompletableDeferred<Unit>()
        val deferredForRefill = CompletableDeferred<Unit>()
        val refillFinished = CompletableDeferred<Unit>()
        var busy = false
        var opens = 0
        val owner = this
        pool.permits.acquire()
        val automatic = async {
            pool.acquire(owner, programme, 2_500L, CameraDecision.ReadPriority.DIRECTOR, beforeOpen = {
                if (busy) {
                    deferredForRefill.complete(Unit)
                    refillFinished.await()
                } else initiallyAdmitted.complete(Unit)
                true
            }, programmeBusy = { busy }) {
                opens++
                object : RollingFeedPreparation {
                    override val window = this@RollingFeedPreparationTest.window
                    override fun reusable(nowMs: Long) = true
                    override fun close() = Unit
                }
            }
        }
        withTimeout(1_000L) { initiallyAdmitted.await() }
        busy = true
        pool.permits.release()
        withTimeout(1_000L) { deferredForRefill.await() }
        assertEquals(1, pool.permits.availablePermits)
        assertEquals(0, opens)
        val manual = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner, programme, 2_000L, CameraDecision.ReadPriority.MANUAL) {
                error("The same manifest must keep its existing producer")
            }
        }
        busy = false
        refillFinished.complete(Unit)
        assertSame(window, automatic.await())
        assertSame(window, manual.await())
        assertEquals(1, opens)
        assertEquals(1, pool.permits.availablePermits)
        pool.close()
    }

    @Test fun newRefillAfterIdleWakeCannotOpenOrExtendAnExpiredManifestRequest() = runBlocking<Unit> {
        var now = 1_000L
        val pool = PublishedReadPool(1) { now }
        val priorRead = CompletableDeferred<Unit>()
        val followingRead = CompletableDeferred<Unit>()
        val waitingAgain = CompletableDeferred<Unit>()
        var busy = true
        var waits = 0
        val owner = this
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner, programme, 2_500L, beforeOpen = {
                if (waits++ == 0) {
                    priorRead.await()
                    // Simulate another read starting before the idle
                    // notification returns through the admission callback.
                    busy = true
                } else {
                    waitingAgain.complete(Unit)
                    followingRead.await()
                }
                true
            }, programmeBusy = { busy }) {
                error("A producer cannot open after its original deadline")
            }
        }
        busy = false
        priorRead.complete(Unit)
        withTimeout(1_000L) { waitingAgain.await() }
        assertEquals(1, pool.permits.availablePermits)
        now = 3_500L
        busy = false
        followingRead.complete(Unit)
        assertNull(request.await())
        assertEquals(2, waits)
        assertTrue(pool.ready.isEmpty())
        assertEquals(1, pool.permits.availablePermits)
        pool.close()
    }

    @Test fun pcmRecoveryWakesTheExactQueuedManifestWithinItsOriginalDeadline() = runBlocking<Unit> {
        for (expire in listOf(false, true)) {
            var now = 1_000L
            val recovery = ProgrammeRecovery()
            recovery.underrun(now, 500L)
            val pool = PublishedReadPool(1) { now }
            val waiting = CompletableDeferred<Unit>()
            val owner = this
            var opened = 0
            val automatic = async {
                pool.acquire(owner, programme, if (expire) 1_400L else 2_300L,
                    CameraDecision.ReadPriority.DIRECTOR, beforeOpen = {
                        waiting.complete(Unit)
                        recovery.awaitReady { now }
                        true
                    }, programmeBusy = { recovery.active(now) }) {
                    opened++
                    object : RollingFeedPreparation {
                        override val window = this@RollingFeedPreparationTest.window
                        override fun reusable(nowMs: Long) = true
                        override fun close() = Unit
                    }
                }
            }
            withTimeout(1_000L) { waiting.await() }
            val manual = async(start = CoroutineStart.UNDISPATCHED) {
                pool.acquire(owner, programme, 2_500L, CameraDecision.ReadPriority.MANUAL) {
                    error("The manual subscriber must join the original queued manifest")
                }
            }
            assertEquals(1, pool.permits.availablePermits)
            assertEquals(0, opened)

            now = 1_900L
            recovery.pcmWritten(100_000L, now)
            recovery.position(100_000L, now)
            recovery.pcmWritten(101_000L, now + 1L)
            now = 2_400L
            recovery.position(600_000L, now)
            withTimeout(1_000L) {
                val expected = if (expire) null else window
                assertSame(expected, automatic.await())
                assertSame(expected, manual.await())
            }
            assertEquals(if (expire) 0 else 1, opened)
            assertEquals(1, pool.permits.availablePermits)
            pool.close()
        }
    }

    @Test fun waitingReadsUsePriorityThenDeadlineThenArrivalOrder() = runBlocking<Unit> {
        val permits = PublishedReadPermits(1)
        val opened = mutableListOf<String>()
        permits.acquire()
        fun request(label: String, priority: CameraDecision.ReadPriority, deadlineMs: Long) =
            launch(start = CoroutineStart.UNDISPATCHED) {
                val order = CameraDecision.readOrder(priority,0L,deadlineMs)
                permits.acquire { order }
                opened.add(label)
                permits.release()
            }
        val speculation = request("speculation",CameraDecision.ReadPriority.SPECULATIVE,500L)
        val director = request("director",CameraDecision.ReadPriority.DIRECTOR,700L)
        val later = request("later manual",CameraDecision.ReadPriority.MANUAL,1_200L)
        val first = request("first manual",CameraDecision.ReadPriority.MANUAL,1_000L)
        val tied = request("second manual",CameraDecision.ReadPriority.MANUAL,1_000L)
        assertTrue(opened.isEmpty())
        permits.release()
        joinAll(speculation,director,later,first,tied)
        assertEquals(listOf("first manual","second manual","later manual","director","speculation"),opened)
        assertEquals(1,permits.availablePermits)
    }

    @Test fun manualJoinPromotesAnExactPendingManifestWithoutAnotherRead() = runBlocking<Unit> {
        val pool = PublishedReadPool(1) { 1_000L }
        val owner = this
        val director = programme.copy(label="other", manifestUrl="https://example.test/other.mpd")
        val opened = mutableListOf<String>()
        fun offer(label: String) = object : RollingFeedPreparation {
            override val window = this@RollingFeedPreparationTest.window
            override fun reusable(nowMs: Long) = true
            override fun close() = Unit
            init { opened.add(label) }
        }
        pool.permits.acquire()
        val waitingDirector = CompletableDeferred<Unit>()
        val waitingMatch = CompletableDeferred<Unit>()
        val automatic = async {
            pool.acquire(owner,director,2_000L,CameraDecision.ReadPriority.DIRECTOR,beforeOpen={
                waitingDirector.complete(Unit)
                true
            }) { offer("director") }
        }
        val speculative = async {
            pool.acquire(owner,programme,2_500L,beforeOpen={
                waitingMatch.complete(Unit)
                true
            }) { offer("matched") }
        }
        withTimeout(1_000L) { waitingDirector.await(); waitingMatch.await() }
        val manual = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,700L,CameraDecision.ReadPriority.MANUAL) { error("duplicate request") }
        }
        assertTrue(opened.isEmpty())
        pool.permits.release()
        assertSame(window,manual.await())
        assertSame(window,speculative.await())
        assertSame(window,automatic.await())
        assertEquals(listOf("matched","director"),opened)
        pool.close()
    }

    @Test fun producerCannotPublishLateEvenWhenTheManifestRemainsReusable() = runBlocking<Unit> {
        var now = 1_000L
        var closed = 0
        val pool = PublishedReadPool(1) { now }
        pool.retain(listOf(programme),now)
        assertNull(pool.acquire(this,programme,2_500L) {
            now = 3_500L
            object : RollingFeedPreparation {
                override val window = PublishedMediaWindow(7_000,10_000)
                override fun reusable(nowMs: Long) = true
                override fun close() { closed++ }
            }
        })
        assertEquals(1,closed)
        assertTrue(pool.ready.isEmpty())
        assertEquals(1,pool.permits.availablePermits)
        pool.close()
    }

    @Test fun subscriberDeadlineDoesNotDiscardAnotherSubscribersOffer() = runBlocking<Unit> {
        var now = 1_000L
        val owner = this
        val pool = PublishedReadPool(1) { now }
        val resume = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,2_500L) {
                resume.await()
                object : RollingFeedPreparation {
                    override val window = PublishedMediaWindow(7_000,10_000)
                    override fun reusable(nowMs: Long) = true
                    override fun close() = Unit
                }
            }
        }
        val second = async(start = CoroutineStart.UNDISPATCHED) {
            pool.acquire(owner,programme,1_000L) { error("duplicate") }
        }
        now = 2_000L
        resume.complete(Unit)
        assertNotNull(first.await())
        assertNull(second.await())
        assertNotNull(pool.ready[programme])
        pool.close()
    }

    @Test fun retirementDuringManifestLoadReleasesPermitAndClosesResult() = runBlocking<Unit> {
        val pool=PublishedReadPool(1) { 1_000L }
        val start=CompletableDeferred<Unit>()
        val resume=CompletableDeferred<Unit>()
        var closed=false
        val owner=this
        val first=async {
            pool.acquire(owner,programme,2500) {
                withContext(NonCancellable) {
                    start.complete(Unit)
                    resume.await()
                }
                object:RollingFeedPreparation {
                    override val window=PublishedMediaWindow(7_000,10_000)
                    override fun reusable(nowMs:Long)=true
                    override fun close() { closed=true }
                }
            }
        }
        withTimeout(1000) { start.await() }
        pool.close()
        resume.complete(Unit)
        assertNull(first.await())
        assertTrue(closed)
        assertEquals(1,pool.permits.availablePermits)
        assertTrue(pool.ready.isEmpty())
    }

    @Test fun oneFreshMatchingSelectionCanCarryTheExactPublishedWindow() {
        val handoff = staged()
        assertNull(handoff.take(programme.copy(preferredHeight = 270), authority, network, 1_200))
        assertNull(handoff.take(programme.copy(manifestUrl = "https://example.test/other.mpd"), authority, network, 1_200))
        assertNull(handoff.take(programme.copy(alternativeManifestUrls = emptyList()), authority, network, 1_200))
        assertNull(handoff.take(programme, RollingFeedAuthority("ua", "other", "entitlement", transport), network, 1_200))
        assertNull(handoff.take(programme, RollingFeedAuthority("ua", "account", "entitlement", Any()), network, 1_200))
        assertNull(handoff.take(programme, authority, network, 1_200, 10_000))
        assertSame(body, handoff.take(programme.copy(label = "successor"), authority, network, 1_200, 7_000))
        assertNull(handoff.take(programme, authority, network, 1_200))
    }

    @Test fun expirationRevocationAndNetworkTransitionsRequireANewRead() {
        assertNull(staged(0).take(programme, authority, network, 1_200))
        assertNull(staged().take(programme, authority, network, 2_500))
        assertNull(staged(9_000).take(programme, authority, network, 3_500))
        assertNull(staged().apply { clear() }.take(programme, authority, network, 1_200))
        assertNull(staged(snapshot = network.copy(known = false)).take(programme, authority, network, 1_200))
        val changed = staged()
        assertNull(changed.take(programme, authority, network.copy(generation = 3), 1_200))
        assertNull(changed.take(programme, authority, network, 1_300))
    }

    @Test fun extendingASelectionPreservesOnlyExactUnclaimedInputs() {
        var epoch=network
        val owner=RollingFeedAuthority("ua","account","entitlement",transport) { epoch }
        val receipt=RollingFeedHandoff(programme,owner,network,1000,2200,window,body)
        val probe=object:RollingFeedPreparation {
            override val window=receipt.window
            override fun reusable(nowMs:Long)=receipt.reusable(nowMs)
            override fun close()=receipt.clear()
        }
        val previous=mutableMapOf<F1DashFeedCapture.Feed,RollingFeedPreparation>(programme to probe)
        val next=mutableMapOf<F1DashFeedCapture.Feed,RollingFeedPreparation>()
        fun move(feed:F1DashFeedCapture.Feed=programme, at:Long=1100, same:Boolean=true)=
            PublishedProbeReuse.move(previous,next,listOf(feed),at,same)
        assertEquals(0,move(same=false))
        assertEquals(0,move(programme.copy(preferredHeight=720)))
        assertEquals(0,move(programme.copy(manifestUrl="https://example.test/new.mpd")))
        assertEquals(0,move(at=999))
        epoch=network.copy(generation=9)
        assertEquals(0,move())
        epoch=network
        assertEquals(1,move())
        assertTrue(previous.isEmpty())
        assertSame(probe,next[programme])
        assertTrue(probe.reusable(2199))
        assertFalse(probe.reusable(2200))
        assertSame(body,receipt.take(programme,owner,network,2199))
        assertFalse(probe.reusable(2199))
    }

    @Test fun failedManifestIsRetriedWithoutRestartingActiveOrReadyWork() {
        assertTrue(PublishedProbeReuse.skipLookup(false,199,false))
        assertFalse(PublishedProbeReuse.skipLookup(false,200,false))
        assertTrue(PublishedProbeReuse.skipLookup(true,500,false))
        assertTrue(PublishedProbeReuse.skipLookup(false,500,true))
        assertFalse(PublishedProbeReuse.skipLookup(true,2500,true))
        assertFalse(PublishedProbeReuse.skipLookup(true,-1,true))
    }
}
