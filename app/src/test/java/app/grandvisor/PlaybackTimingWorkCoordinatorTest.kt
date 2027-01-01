package app.grandvisor

import app.grandvisor.TimingWorkCoordinator.ArchiveIssue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class PlaybackTimingWorkCoordinatorTest {
    @Test fun oldArchiveRefusalsAndMappingFailuresAreDistinctFromPublicationLag() {
        val now = java.time.Instant.parse("2026-07-01T14:00:00Z").toEpochMilli()
        val past = SessionRef(2021, 1, 2, 3, "fixture", "Race")
        val recent = past.copy(year = 2026, sessionStartUtcMs = now - 90_000L)
        fun issue(error: Exception, ref: SessionRef = past) = TimingWorkCoordinator.archiveIssue(error, ref, now)
        fun response(status: Int) = TimingArchiveHttpException(status, "Index.json")
        for (status in listOf(401, 403)) assertEquals(ArchiveIssue.ACCESS, issue(response(status)))
        for (status in listOf(404, 410)) assertEquals(ArchiveIssue.ABSENT, issue(response(status)))
        for (status in listOf(408, 429, 503)) assertEquals(ArchiveIssue.TRANSIENT, issue(response(status)))
        assertEquals(ArchiveIssue.REFUSED, issue(response(400)))
        assertEquals(ArchiveIssue.TRANSIENT, issue(response(404), recent))
        assertEquals(ArchiveIssue.ABSENT, issue(response(410), recent))
        assertEquals(ArchiveIssue.MAPPING, issue(TimingSessionMappingException(ambiguous = false)))
        assertEquals(ArchiveIssue.MAPPING, issue(TimingSessionMappingException(ambiguous = true), recent))
        assertEquals(ArchiveIssue.TRANSIENT, issue(TimingSessionMappingException(false, awaitingClock = true)))
        assertEquals(ArchiveIssue.PARSE, issue(org.json.JSONException("fixture")))
    }

    @Test fun malformedReplayTopicsStopWhileEmptyPublicationAndTransportHaveDifferentRetryBudgets() {
        val now = java.time.Instant.parse("2026-07-01T14:00:00Z").toEpochMilli()
        val old = SessionRef(2021, 1, 2, 3, "fixture", "Race")
        val undated = old.copy(year = 2026)
        val publishing = undated.copy(sessionStartUtcMs = now - 60_000L)
        for (topic in TimingArchiveTopic.values()) {
            val empty = topic.unindexed(hasRecords = false)
            val malformed = topic.unindexed(hasRecords = true)
            assertEquals(ArchiveIssue.PARSE, TimingWorkCoordinator.archiveIssue(malformed, old, now))
            assertEquals(ArchiveIssue.PARSE, TimingWorkCoordinator.archiveIssue(malformed, publishing, now))
            assertEquals(ArchiveIssue.ABSENT, TimingWorkCoordinator.archiveIssue(empty, old, now))
            assertEquals(ArchiveIssue.TRANSIENT, TimingWorkCoordinator.archiveIssue(empty, publishing, now))
            assertEquals(ArchiveIssue.TRANSIENT, TimingWorkCoordinator.archiveIssue(empty, undated, now, 2))
            assertEquals(ArchiveIssue.ABSENT, TimingWorkCoordinator.archiveIssue(empty, undated, now, 3))
        }
        assertEquals(ArchiveIssue.TRANSIENT,
            TimingWorkCoordinator.archiveIssue(java.net.SocketTimeoutException(), old, now, 3))
    }

    @Test fun undatedPublicationRetriesStopBeforeTheMinuteLoop() {
        val now = java.time.Instant.parse("2026-07-01T14:00:00Z").toEpochMilli()
        val undated = SessionRef(2026, 1, 2, 3, "fixture", "Race")
        fun issue(error: Exception, retries: Int) = TimingWorkCoordinator.archiveIssue(error, undated, now, retries)
        val missing = TimingArchiveHttpException(404, "Index.json")
        val unresolved = TimingSessionMappingException(ambiguous = false, awaitingClock = true)
        for (retries in 0..2) {
            assertEquals(ArchiveIssue.TRANSIENT, issue(missing, retries))
            assertEquals(ArchiveIssue.TRANSIENT, issue(unresolved, retries))
        }
        assertEquals(ArchiveIssue.ABSENT, issue(missing, 3))
        assertEquals(ArchiveIssue.MAPPING, issue(unresolved, 3))
        assertEquals(ArchiveIssue.TRANSIENT, issue(TimingArchiveHttpException(503, "Index.json"), 3))
    }

    @Test fun timingAccessWaitsForReplacementCredentialsWithoutReplacingTheSession() = runBlocking {
        val work = TimingWorkCoordinator()
        val session = SessionRef(2021, 1, 2, 3, "fixture", "Race")
        var credential = "refused"
        val calls = mutableListOf<String>()
        work.load(this, 42L, target = { TimingWorkCoordinator.Target(session, credential, false) },
            probeLive = { error("known archive") }, report = { _, _ -> }, diagnostic = {},
            live = { _, _, _ -> error("known archive") },
            replay = { _, _, token, _ ->
                calls += token
                if (token == "refused") throw TimingArchiveHttpException(403, "Index.json")
            })
        try {
            yield()
            assertEquals(listOf("refused"), calls)
            assertTrue(requireNotNull(work.timingJob).isActive)
            credential = "replacement"
            withTimeout(3_000) { requireNotNull(work.timingJob).join() }
            assertEquals(listOf("refused", "replacement"), calls)
        } finally { work.close() }
    }

    @Test fun correctedReferenceWakesSameOwnerWithoutClearingIndependentSpeedOwner() = runBlocking {
        val work = TimingWorkCoordinator()
        var session = SessionRef(2021, 1, 2, 3, "fixture", "Race")
        val calls = mutableListOf<Int?>()
        work.load(this, 42L, target = { TimingWorkCoordinator.Target(session, "token", false) },
            probeLive = { error("known archive") }, report = { _, _ -> }, diagnostic = {},
            live = { _, _, _ -> error("known archive") }, replay = { _, ref, _, attempt ->
                assertEquals(0, attempt)
                calls += ref.sessionKey
                if (ref.sessionKey == 2) {
                    work.beginSpeed("fixture")
                    throw TimingArchiveHttpException(404, "Position.z.jsonStream")
                }
            })
        try {
            val owner = work.sessionOwner
            yield()
            assertTrue(requireNotNull(work.timingJob).isActive)
            session = session.copy(sessionKey = 4)
            withTimeout(3_000) { requireNotNull(work.timingJob).join() }
            assertEquals(listOf(2, 4), calls)
            assertSame(owner, work.sessionOwner)
            assertEquals("fixture", work.speedsFor)
        } finally { work.close() }
    }

    @Test fun partialReplayWithResolvedPathCanLoadCarDataIndependently() {
        assertTrue(TimingWorkCoordinator.canRequestArchiveSpeeds(false, "https://example.invalid/archive/"))
        assertFalse(TimingWorkCoordinator.canRequestArchiveSpeeds(true, "https://example.invalid/archive/"))
        assertFalse(TimingWorkCoordinator.canRequestArchiveSpeeds(false, ""))
    }

    @Test fun reopeningSameContentInvalidatesTimingAndSpeedOwners() {
        val work = TimingWorkCoordinator()
        val first = work.begin(42)
        assertSame(first, work.sessionOwner)
        val timing = Job()
        val speed = Job()
        work.timingJob = timing
        val request = requireNotNull(work.beginSpeed("race"))
        work.speedJob = speed
        val second = work.begin(42)
        assertSame(second, work.sessionOwner)
        assertNotSame(first, second)
        assertFalse(work.owns(first))
        assertTrue(work.owns(second))
        assertTrue(timing.isCancelled)
        assertTrue(speed.isCancelled)
        val current = requireNotNull(work.beginSpeed("race"))
        assertFalse(work.completeSpeed(request, emptyMap()))
        assertFalse(work.failSpeed(request))
        assertEquals("race", work.speedsFor)
        assertTrue(work.completeSpeed(current, emptyMap()))
        work.close()
        assertFalse(work.owns(second))
        assertNull(work.contentId)
        assertNull(work.sessionOwner)
        assertNull(work.speedsFor)
    }
    @Test fun cancellationReentryCannotReplaceNewerTimingOwner() {
        val work=TimingWorkCoordinator()
        work.begin(1)
        val old=Job()
        work.timingJob=old
        old.invokeOnCompletion { work.begin(3) }
        val superseded=work.begin(2)
        assertEquals(3L,work.contentId)
        assertFalse(work.owns(superseded))
    }
    @Test fun offerCancellationReentryCannotOverwriteLatestOwner() = runBlocking {
        val scope=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined+Job())
        try {
            val work=PlaybackWorkCoordinator(scope)
            val latest=CompletableDeferred<Unit>()
            val old=work.launchOffer(scope){awaitCancellation()}
            old.invokeOnCompletion { work.launchOffer(scope){latest.complete(Unit)} }
            val superseded=work.launchOffer(scope){error("superseded offer ran")}
            withTimeout(1000){latest.await()}
            assertTrue(superseded.isCancelled)
        }finally{scope.coroutineContext[Job]?.cancel()}
    }
    @Test fun failedSpeedLoadCanRetryButDuplicateCannot() {
        val work = TimingWorkCoordinator()
        work.begin(7)
        val first = requireNotNull(work.beginSpeed("race"))
        assertNull(work.beginSpeed("race"))
        assertTrue(work.failSpeed(first))
        val second = requireNotNull(work.beginSpeed("race"))
        assertFalse(work.completeSpeed(first, emptyMap()))
        assertTrue(work.completeSpeed(second, emptyMap()))
    }
    @Test fun cancelSeekClearsTheLatestTargetAndStillAllowsAReplacementSeek() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val cancelled = CompletableDeferred<Long>()
        work.coalesceSeek(this, 5000) { cancelled.complete(it) }
        work.scheduleCastRestart(this) { cancelled.complete(0) }
        work.cancelControlSeek()
        assertNull(work.pendingSeek.targetMs)
        assertNull(work.castRestartJob)
        val result = CompletableDeferred<Long>()
        work.coalesceSeek(this, 6000) { error("Superseded owner must not receive the latest seek") }
        work.coalesceSeek(this, 7001) { result.complete(it) }
        assertEquals(7001L, withTimeout(1500) { result.await() })
        assertFalse(cancelled.isCompleted)
    }

    @Test fun latestSeekUsesLatestOwner() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val result = CompletableDeferred<Pair<String, Long>>()
        work.coalesceSeek(this, 1000) { result.complete("old" to it) }
        kotlinx.coroutines.delay(30)
        work.coalesceSeek(this, 2200) { result.complete("new" to it) }
        assertEquals("new" to 2200L, withTimeout(500) { result.await() })
    }

    @Test fun latestSeekRemainsPendingDuringHandoffAndCommitsOnce() = runBlocking {
        val work=PlaybackWorkCoordinator(this)
        var ready=false
        val committed=mutableListOf<Long>()
        val complete=CompletableDeferred<Unit>()
        work.coalesceSeek(this,1000,canCommit={ready}) { committed += it }
        kotlinx.coroutines.delay(120)
        assertEquals(1000L,requireNotNull(work.pendingSeek.targetMs))
        work.coalesceSeek(this,2000,canCommit={ready}) { committed += it;complete.complete(Unit) }
        assertEquals(2000L,requireNotNull(work.pendingSeek.targetMs))
        ready=true
        withTimeout(1500) { complete.await() }
        assertEquals(listOf(2000L),committed)
        assertNull(work.pendingSeek.targetMs)
    }

    @Test fun blockedHandoffTimesOutWithoutDispatchingSeek() = runBlocking {
        val clock=java.util.concurrent.atomic.AtomicLong(0L)
        val work=PlaybackWorkCoordinator(this,seekClockNs={clock.get()})
        val timedOut=CompletableDeferred<Unit>()
        val dispatched=CompletableDeferred<Long>()
        work.coalesceSeek(this,3000,canCommit={false},onTimeout={timedOut.complete(Unit)}) { dispatched.complete(it) }
        kotlinx.coroutines.delay(120)
        clock.set(36_000_000_000L)
        withTimeout(1500) { timedOut.await() }
        assertFalse(dispatched.isCompleted)
        assertNull(work.pendingSeek.targetMs)
    }

    @Test fun seekOwnerRequiresExactInstalledSceneAndRouteIdentities() {
        val leader = Any(); val feed = Any(); val host = Any(); val atlas = Any()
        val nativeOwner = Any(); val preparing = Any(); val baked = Any()
        fun owner(l: Any = leader, f: Any = feed, h: Any = host, a: Any = atlas,
                  n: Any = nativeOwner, p: Any = preparing, b: Any = baked) =
            ControlSeekOwner(l, f, h, a, n, p, b)
        val original = owner()
        assertTrue(original.matches(owner()))
        assertFalse(original.matches(owner(l = Any())))
        assertFalse(original.matches(owner(f = Any())))
        assertFalse(original.matches(owner(h = Any())))
        assertFalse(original.matches(owner(a = Any())))
        assertFalse(original.matches(owner(n = Any())))
        assertFalse(original.matches(owner(p = Any())))
        assertFalse(original.matches(owner(b = Any())))
    }

    @Test fun rollingSeekSurvivesOnlyTheSameLocalProgrammeAndProducer() {
        val leader = Any()
        val feed = Any()
        val host = Any()
        val producer = Any()
        fun owner(h: Any? = host, a: Any? = Any(), f: Any = feed, cast: Any? = null) =
            ControlSeekOwner(leader,f,h,a,cast,null,null)
        fun accepted(before: ControlSeekOwner = owner(), after: ControlSeekOwner = owner(),
                     active: Any? = producer, handoff: Any? = producer, installed: Any? = host,
                     selected: Boolean = true) =
            before.followsRollingPublication(after,producer,active,handoff,installed,selected)
        assertTrue(accepted())
        assertTrue(accepted(before=owner(null,null),handoff=null))
        assertFalse(accepted(active=Any()))
        assertFalse(accepted(active=null))
        assertFalse(accepted(handoff=Any()))
        assertFalse(accepted(installed=Any()))
        assertFalse(accepted(selected=false))
        assertFalse(accepted(before=owner(h=Any())))
        assertFalse(accepted(after=owner(f=Any())))
        assertFalse(accepted(after=owner(a=null)))
        assertFalse(accepted(after=owner(cast=Any())))
        assertFalse(accepted(before=owner(cast=Any())))
    }

    @Test fun rapidQualityChoicesUseOnlyTheLatestCallbackAndStopCancelsPending() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val committed = mutableListOf<Int>()
        val result = CompletableDeferred<Unit>()
        work.coalesceQualityRestart(this) { committed += 1080 }
        work.coalesceQualityRestart(this) { committed += 540 }
        work.coalesceQualityRestart(this) { committed += 720; result.complete(Unit) }
        repeat(3) { kotlinx.coroutines.yield() }
        assertTrue(result.isCompleted)
        assertEquals(listOf(720), committed)
        work.coalesceQualityRestart(this) { committed += 360 }
        work.cancelQualityRestart()
        kotlinx.coroutines.delay(200)
        assertEquals(listOf(720), committed)
    }

    @Test fun replacingOfferWaitsForCancelledIoFinally() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val started = CompletableDeferred<Unit>()
        val drain = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val replacement = CompletableDeferred<Unit>()
        work.launchOffer(this) {
            started.complete(Unit)
            try { awaitCancellation() } finally {
                withContext(NonCancellable) { drain.await(); finished.complete(Unit) }
            }
        }
        started.await()
        work.launchOffer(this) { error("superseded offer ran") }
        work.launchOffer(this) { assertTrue(finished.isCompleted); replacement.complete(Unit) }
        yield()
        assertFalse(replacement.isCompleted)
        drain.complete(Unit)
        withTimeout(1500) { replacement.await() }
    }

    @Test fun reentrantCaptureRetirementCannotReplaceOrLaunchTheNewestOwner() = runBlocking {
        val work=PlaybackWorkCoordinator(this)
        val resets=mutableListOf<String>()
        fun source(label:String)=object:app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset(){resets+=label}
        }
        val first=source("first");val second=source("second");val third=source("third")
        val unconfined=kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined+kotlinx.coroutines.SupervisorJob())
        val firstTicket=work.prepareCapture(first)
        check(work.launchCapture(unconfined,firstTicket){awaitCancellation()})
        var thirdTicket:PlaybackWorkCoordinator.CaptureTicket?=null
        requireNotNull(work.captureJob).invokeOnCompletion{thirdTicket=work.prepareCapture(third)}
        val secondTicket=work.prepareCapture(second)
        val newest=requireNotNull(thirdTicket)
        assertSame(third,work.capture)
        assertFalse(work.ownsCapture(secondTicket))
        assertFalse(work.launchCapture(this,secondTicket){error("stale work launched")})
        val ran=CompletableDeferred<Unit>()
        assertTrue(work.launchCapture(this,newest){ran.complete(Unit)})
        withTimeout(1500){ran.await()}
        assertEquals(listOf("first","second"),resets.take(2))
        work.cancelCapture()
        unconfined.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        Unit
    }

    @Test fun failedRetirementBlocksReplacementButRunsIndependentCleanup() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val extra = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        val nextReset = CompletableDeferred<Unit>()
        val first = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() { error("vendor failed to retire") }
        }
        val second = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() { nextReset.complete(Unit) }
        }
        work.prepareCapture(first) { extra.complete(Unit) }
        val ticket=work.prepareCapture(second)
        work.launchCapture(this,ticket, onRetirementFailure = { blocked.complete(Unit) }) {
            error("replacement ran before verified retirement")
        }
        withTimeout(1500) { blocked.await(); extra.await(); nextReset.await() }
    }

    @Test fun rollingRefreshStopsAndDrainsBeforeVideoTransfer() = runBlocking {
        for (failure in listOf(false,true)) {
            val work=PlaybackWorkCoordinator(this)
            val history=mutableListOf<String>()
            val started=CompletableDeferred<Unit>()
            fun source(name:String)=object:app.grandvisor.tiled.CmafCaptureLifecycle{
                override fun reset(){
                    history += "reset-$name"
                    if (failure && name=="old") error("failed retirement")
                }
            }
            val old=source("old")
            val first=work.prepareCapture(old)
            work.launchCapture(this,first) {
                work.allowRollingRefresh(first)
                started.complete(Unit)
                try { awaitCancellation() } finally {
                    assertFalse(work.refreshing(old))
                    history += "stopped"
                }
            }
            started.await()
            val next=work.prepareCapture(source("new"),refreshInstalled=true)
            work.launchCapture(this,next) {
                assertTrue(work.refreshing(old))
                history += "prepared"
                try {
                    work.drainRollingRefresh(next)
                    history += "transfer"
                } catch (error:IllegalStateException) {
                    assertTrue(failure)
                    history += "blocked"
                }
            }
            withTimeout(2000L) { while("reset-new" !in history) yield() }
            assertEquals(listOf("prepared","stopped","reset-old",if(failure)"blocked" else "transfer","reset-new"),history)
        }
    }

    @Test fun cancellationBeforeFirstDispatchDrainsBothProducers() = runBlocking {
        val work=PlaybackWorkCoordinator(this)
        val history=mutableListOf<String>()
        fun source(name:String)=object:app.grandvisor.tiled.CmafCaptureLifecycle{
            override fun reset() { history += name }
        }
        val first=work.prepareCapture(source("first"))
        val ready=CompletableDeferred<Unit>()
        work.launchCapture(this,first) {
            work.allowRollingRefresh(first)
            ready.complete(Unit)
            awaitCancellation()
        }
        ready.await()
        val second=work.prepareCapture(source("second"),refreshInstalled=true)
        work.launchCapture(this,second) { fail("must not run") }
        requireNotNull(work.captureJob).cancel()
        withTimeout(2000L) { while("second" !in history) yield() }
        assertEquals(listOf("first","second"),history)
        work.cancelCapture()
    }

    @Test fun retainedInstallPublishesBeforeRetirementButBlocksAnotherOverlap() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val ready = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        val published = CompletableDeferred<Unit>()
        val refreshable = CompletableDeferred<Unit>()
        fun source() = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() = Unit
        }
        val incumbent = source()
        val first = work.prepareCapture(incumbent)
        work.launchCapture(this,first) {
            work.allowRollingRefresh(first)
            ready.complete(Unit)
            try { awaitCancellation() }
            finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { allowDrain.await() } }
        }
        try {
            withTimeout(2000L) { ready.await() }
            val candidate = source()
            assertNull(work.prepareRetainedCameraCapture(source(), candidate))
            val next = requireNotNull(work.prepareRetainedCameraCapture(incumbent, candidate))
            work.launchCapture(this,next) {
                assertTrue(work.refreshing(incumbent))
                work.claimCameraHandoff(next)
                assertFalse(work.restoreRollingRefresh(next))
                val retiring = requireNotNull(work.beginRollingRefreshRetirement(next))
                assertFalse(retiring.isCompleted)
                published.complete(Unit)
                assertTrue(retiring.await())
                work.allowRollingRefresh(next)
                refreshable.complete(Unit)
                awaitCancellation()
            }
            withTimeout(2000L) { published.await() }
            assertTrue(work.ownsCapture(next))
            assertFalse(work.canRefreshInstalled())
            val later = source()
            assertNull(work.prepareRetainedCameraCapture(candidate, later))
            assertTrue(work.ownsCapture(next))
            allowDrain.complete(Unit)
            withTimeout(2000L) { refreshable.await() }
            assertTrue(work.canRefreshInstalled())
            assertNotNull(work.prepareRetainedCameraCapture(candidate, later))
            assertTrue(work.refreshing(candidate))
        } finally {
            allowDrain.complete(Unit)
            work.cancelCapture()
        }
    }

    @Test fun rejectedRollingCandidateRestoresTheRunningProducerAndReleasesItsOwnStorage() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val ready = CompletableDeferred<Unit>()
        val candidateReleased = CompletableDeferred<Unit>()
        val incumbentReleased = CompletableDeferred<Unit>()
        val incumbent = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() { incumbentReleased.complete(Unit) }
        }
        val candidate = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() { candidateReleased.complete(Unit) }
        }
        val polls = kotlinx.coroutines.channels.Channel<Unit>()
        val first = work.prepareCapture(incumbent)
        work.launchCapture(this, first) {
            work.allowRollingRefresh(first)
            ready.complete(Unit)
            while (true) polls.send(Unit)
        }
        withTimeout(2_000L) { ready.await() }
        try {
            val replacement = work.prepareCapture(candidate, refreshInstalled = true)
            work.launchCapture(this, replacement) {
                assertTrue(work.refreshing(incumbent))
                withTimeout(2000L) { repeat(3) { polls.receive() } }
                assertTrue(work.restoreRollingRefresh(replacement))
            }
            withTimeout(2_000L) { candidateReleased.await() }
            assertTrue(work.ownsCapture(first))
            withTimeout(2000L) { polls.receive() }
            assertFalse(incumbentReleased.isCompleted)
        } finally {
            work.cancelCapture()
        }
        withTimeout(2_000L) { incumbentReleased.await() }
    }

    @Test fun thirdRequestCannotNestRollingRefreshOrSkipEitherRetirement() = runBlocking {
        val work=PlaybackWorkCoordinator(this)
        val history=mutableListOf<String>()
        fun source(name:String)=object:app.grandvisor.tiled.CmafCaptureLifecycle{
            override fun reset() { history += name }
        }
        val old=source("old")
        val next=source("next")
        suspend fun start(item:app.grandvisor.tiled.CmafCaptureLifecycle) {
            val started=CompletableDeferred<Unit>()
            val ticket=work.prepareCapture(item,refreshInstalled=true)
            work.launchCapture(this@runBlocking,ticket) {
                work.allowRollingRefresh(ticket)
                started.complete(Unit)
                awaitCancellation()
            }
            started.await()
        }
        start(old)
        start(next)
        assertTrue(work.refreshing(old))
        val last=work.prepareCapture(source("last"),refreshInstalled=true)
        assertFalse(work.refreshing(old))
        assertFalse(work.refreshing(next))
        work.launchCapture(this,last) { history += "installed" }
        withTimeout(2000L) { while("last" !in history) yield() }
        assertEquals(listOf("old","next","installed","last"),history)
    }

    @Test fun reselectDuringRetirementPreflightRevokesOnlyThatOwnerAndDrainsBeforeReuse() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val projection = PlaybackWorkCoordinator.CameraRetirement()
        val started = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        fun source(name: String) = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() { events += "reset $name" }
        }
        val ticket = work.prepareCapture(source("prune"))
        work.markCameraRetirement(ticket, projection)
        work.launchCapture(this, ticket) {
            started.complete(Unit)
            try { awaitCancellation() } finally {
                withContext(NonCancellable) { allowDrain.await(); events += "drain" }
            }
        }
        started.await()
        assertTrue(work.ownsCameraRetirement(projection))
        assertFalse(work.yieldCameraRetirement(PlaybackWorkCoordinator.CameraRetirement()) { fail() })
        assertTrue(work.yieldCameraRetirement(projection) { events += "revoke" })
        assertNull(work.capture)
        assertFalse(work.yieldCameraRetirement(projection) { fail() })
        val successor = work.prepareCapture(source("next"))
        work.launchCapture(this, successor) { events += "install" }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) { work.claimCameraHandoff(ticket) }
        yield()
        assertEquals(listOf("revoke"), events)
        allowDrain.complete(Unit)
        withTimeout(2000) { while ("reset next" !in events) yield() }
        assertEquals(listOf("revoke", "drain", "reset prune", "install", "reset next"), events)
    }

    @Test fun selectionCannotRevokeOrdinaryWorkOrClaimedRetirementEvenWithSameCameras() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val projection = PlaybackWorkCoordinator.CameraRetirement()
        fun source() = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() = Unit
        }
        val ordinary = work.prepareCapture(source())
        work.launchCapture(this, ordinary) { awaitCancellation() }
        assertFalse(work.yieldCameraRetirement(projection) { fail() })
        assertTrue(work.ownsCapture(ordinary))
        val ticket = work.prepareCapture(source())
        work.markCameraRetirement(ticket, projection)
        val claimed = CompletableDeferred<Unit>()
        work.launchCapture(this, ticket) {
            work.claimCameraHandoff(ticket)
            claimed.complete(Unit)
            awaitCancellation()
        }
        withTimeout(2000) { claimed.await() }
        assertTrue(work.ownsCameraRetirement(projection))
        assertFalse(work.yieldCameraRetirement(projection) { fail() })
        assertTrue(work.ownsCapture(ticket))
        work.cancelCapture()
        assertFalse(work.ownsCameraRetirement(projection))
    }

    @Test fun captureIsRetiredOnlyAfterItsOldWorkerStopsAndReplacementWaits() = runBlocking {
        val work = PlaybackWorkCoordinator(this)
        val firstStarted = CompletableDeferred<Unit>()
        val firstFinished = CompletableDeferred<Unit>()
        val allowDrain = CompletableDeferred<Unit>()
        val firstErased = CompletableDeferred<Unit>()
        val replacementStarted = CompletableDeferred<Unit>()
        val first = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() { assertTrue(firstFinished.isCompleted); firstErased.complete(Unit) }
        }
        val second = object : app.grandvisor.tiled.CmafCaptureLifecycle {
            override fun reset() = Unit
        }
        val firstTicket=work.prepareCapture(first)
        work.launchCapture(this,firstTicket) {
            firstStarted.complete(Unit)
            try { awaitCancellation() } finally {
                withContext(NonCancellable) { allowDrain.await(); firstFinished.complete(Unit) }
            }
        }
        firstStarted.await()
        val secondTicket=work.prepareCapture(second)
        work.launchCapture(this,secondTicket) { replacementStarted.complete(Unit) }
        yield()
        assertSame(second, work.capture)
        assertFalse(firstErased.isCompleted)
        assertFalse(replacementStarted.isCompleted)
        allowDrain.complete(Unit)
        withTimeout(1500) { replacementStarted.await() }
        assertTrue(firstErased.isCompleted)
    }
}
