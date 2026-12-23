package app.grandvisor.tiled

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ArchiveLaneCandidateTest {
    private class Model(private val failClaim:Boolean=false,private val closedPoll:Int?=null) {
        var active:Long?=null
        val queue=ArrayDeque<Long>()
        var closed=false
        var retired=0
        val events=java.util.concurrent.CopyOnWriteArrayList<String>()
        var enabled=true
        val lane=ArchiveLaneCandidate(1,{enabled},{1L},{_,op,ticket->
            with(ArchiveLaneCandidate){
                when(op){
                    ENTER->if(closed)CLOSED else if(active==null&&queue.isEmpty()){
                        active=ticket;ACTIVE
                    }else if(queue.size==1)FULL else{queue.addLast(ticket);QUEUED}
                    TRY_CLAIM->when {
                        closed -> closedPoll ?: CLOSED
                        active!=null || queue.firstOrNull()!=ticket -> WAIT
                        failClaim -> 0
                        else -> { queue.removeFirst(); active=ticket; ACTIVE }
                    }
                    POLL->if(closed)closedPoll?:CLOSED else if(active==null&&queue.firstOrNull()==ticket)READY else WAIT
                    CLAIM->if(failClaim)0 else{
                        check(active==null&&queue.removeFirst()==ticket);active=ticket;ACTIVE
                    }
                    CANCEL->{check(queue.remove(ticket));OK}
                    RELEASE->{check(active==ticket);active=null;OK}
                    CLOSE->{closed=true;OK}
                    else->0
                }
            }
        },{retired++;1},{events.add(it)})
    }
    private fun waitQueued(admission:ArchiveWorkAdmission) {
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
        while(admission.queued()==0&&System.nanoTime()<deadline)Thread.sleep(5)
        assertEquals(1,admission.queued())
    }
    @Test fun matchedNativeQueueActuallyGrantsTheNextCallableAndRetires() {
        val model=Model()
        val admission=ArchiveWorkAdmission(1,model.lane)
        val pool=Executors.newFixedThreadPool(2)
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val timeout=TimeUnit.SECONDS.toNanos(5)
        try{
            val first=pool.submit<Int>{admission.run(timeout){entered.countDown();check(release.await(5,TimeUnit.SECONDS));1}}
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val next=pool.submit<Int>{admission.run(timeout){2}}
            waitQueued(admission)
            assertFalse(next.isDone)
            release.countDown()
            assertEquals(1,first.get(5,TimeUnit.SECONDS))
            assertEquals(2,next.get(5,TimeUnit.SECONDS))
            admission.close()
            assertEquals(1,model.retired)
            assertTrue(model.events.any{it.contains("op=7")&&it.contains("verdict=APPLIED")})
        }finally{release.countDown();admission.close();pool.shutdownNow()}
    }
    @Test fun invalidNativeClaimRetiresModelAndAppliesKotlinWorkOnce() {
        val model=Model(failClaim=true)
        val replacement=Model()
        val admission=ArchiveWorkAdmission(1,model.lane, enabled={true}, openLane={replacement.lane})
        val pool=Executors.newFixedThreadPool(2)
        val entered=CountDownLatch(1)
        val release=CountDownLatch(1)
        val calls=java.util.concurrent.atomic.AtomicInteger()
        val timeout=TimeUnit.SECONDS.toNanos(5)
        try{
            val first=pool.submit<Int>{admission.run(timeout){entered.countDown();check(release.await(5,TimeUnit.SECONDS));1}}
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val next=pool.submit<Int>{admission.run(timeout){calls.incrementAndGet()}}
            waitQueued(admission)
            release.countDown()
            first.get(5,TimeUnit.SECONDS)
            assertEquals(1,next.get(5,TimeUnit.SECONDS))
            assertEquals(1,calls.get())
            assertEquals(2,admission.run(timeout){calls.incrementAndGet()})
            assertTrue(replacement.events.any { "op=1 " in it && "verdict=APPLIED" in it })
            admission.close()
            assertEquals(1,model.retired)
            assertEquals(1,replacement.retired)
            assertTrue(model.events.any{it.contains("op=7")&&it.contains("verdict=FALLBACK")})
        }finally{release.countDown();admission.close();pool.shutdownNow()}
    }
    @Test fun reenabledLaneWaitsForIdleBeforeOpeningAnotherModel() {
        val first = Model()
        val replacement = Model()
        var opens = 0
        ArchiveWorkAdmission(1, first.lane, enabled = { first.enabled }, openLane = {
            opens++
            replacement.lane
        }).use { admission ->
            admission.run(1L) { first.enabled = false }
            assertEquals(1, first.retired)
            admission.run(1L) {
                first.enabled = true
                // A reentrant caller must join the existing local lane and time
                // out. A fresh model here would not know about the incumbent.
                val failure = runCatching { admission.run(1L) { error("overtook incumbent") } }.exceptionOrNull()
                assertTrue(failure is ArchiveVodMediaException && failure.retryable)
                assertEquals(0, opens)
            }
            admission.run(1L) { assertEquals(1, opens) }
            assertTrue(replacement.events.any { "op=1 " in it && "verdict=APPLIED" in it })
        }
        assertEquals(1, replacement.retired)
    }

    @Test fun unavailableOpenRetriesOncePerIdleAdmission() {
        val replacement = Model()
        var opens = 0
        var calls = 0
        ArchiveWorkAdmission(1, enabled = { true }, openLane = {
            if (++opens == 1) ArchiveLaneCandidate(1, { true }, { 0L }, report = {})
            else replacement.lane
        }).use { admission ->
            repeat(3) { admission.run(1L) { calls++ } }
        }
        assertEquals(3, calls)
        assertEquals(2, opens)
        assertEquals(2, replacement.events.count { "op=1 " in it && "verdict=APPLIED" in it })
        assertEquals(1, replacement.retired)
    }
    @Test fun malformedReadyOrWaitAfterCloseCannotStartQueuedWork() {
        for(wrong in listOf(ArchiveLaneCandidate.ACTIVE,ArchiveLaneCandidate.WAIT)) {
            val model=Model(closedPoll=wrong)
            val admission=ArchiveWorkAdmission(1,model.lane)
            val pool=Executors.newFixedThreadPool(2)
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val calls=java.util.concurrent.atomic.AtomicInteger()
            val timeout=TimeUnit.SECONDS.toNanos(5)
            try {
                val first=pool.submit<Int>{admission.run(timeout){entered.countDown();check(release.await(5,TimeUnit.SECONDS));1}}
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                val next=pool.submit<Int>{admission.run(timeout){calls.incrementAndGet()}}
                waitQueued(admission)
                admission.close()
                val cause=runCatching{next.get(5,TimeUnit.SECONDS)}.exceptionOrNull()
                assertTrue(cause is java.util.concurrent.ExecutionException)
                assertTrue(cause!!.cause is java.io.IOException)
                assertEquals(0,calls.get())
                val claims = model.events.filter { it.contains("op=7") }
                assertTrue(claims.last().contains("verdict=FALLBACK authority=KOTLIN reason=LOCK_STATE"))
                assertEquals(claims.size, claims.map { it.substringAfter("seq=").substringBefore(' ') }.distinct().size)
                release.countDown();assertEquals(1,first.get(5,TimeUnit.SECONDS))
                assertEquals(1,model.retired)
            } finally {release.countDown();admission.close();pool.shutdownNow()}
        }
    }

    @Test fun sustainedLaneKeepsOneAuthorityBeyondFourThousandEvents() {
        val model = Model()
        val timeout = TimeUnit.SECONDS.toNanos(5)
        ArchiveWorkAdmission(1, model.lane).use { admission ->
            repeat(2_060) { index -> assertEquals(index, admission.run(timeout) { index }) }
            assertEquals(0, model.retired)
            assertTrue(model.events.any { it.contains("seq=4120 op=") && it.contains("verdict=APPLIED") })
        }
        assertEquals(1, model.retired)
    }
}
