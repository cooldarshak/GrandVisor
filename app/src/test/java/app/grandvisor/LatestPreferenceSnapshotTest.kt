package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Executor

class LatestPreferenceSnapshotTest {
    @Test fun coalescesPendingSnapshotsAndNeverOverwritesFinalFlush() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        val writer=LatestPreferenceSnapshot<Int>(Executor{queued.add(it)},Int::toString,{written.add(it)})
        writer.submit(1)
        writer.submit(2)
        writer.submit(3)
        assertEquals(1,queued.size)
        queued.removeFirst().run()
        assertEquals(listOf("3"),written)
        writer.submit(4)
        writer.flush(5,retire=true)
        queued.removeFirst().run()
        writer.submit(6)
        assertEquals(emptyList<Runnable>(),queued.toList())
        assertEquals(listOf("3","5"),written)
    }
    @Test fun suppressesExactRepeatSnapshotsButAllowsChangedValues() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        val writer=LatestPreferenceSnapshot<Int>(Executor{queued.add(it)},Int::toString,{written.add(it)})
        writer.submit(7)
        writer.submit(7)
        assertEquals(1,queued.size)
        queued.removeFirst().run()
        writer.submit(7)
        assertEquals(emptyList<Runnable>(),queued.toList())
        writer.submit(8)
        queued.removeFirst().run()
        assertEquals(listOf("7","8"),written)
    }
    @Test fun encodingFailureCannotStrandFutureSnapshots(){
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>();var failures=0
        val writer=LatestPreferenceSnapshot<Int>(Executor{queued.add(it)},
            { if(it==1)throw IllegalArgumentException();it.toString() },
            {written.add(it)}, {failures++})
        writer.submit(1)
        queued.removeFirst().run()
        writer.submit(2)
        queued.removeFirst().run()
        assertEquals(1,failures)
        assertEquals(listOf("2"),written)
    }
    @Test fun rejectedExecutorAndThrowingReporterAllowExactRetry() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        var reject=true
        val writer=LatestPreferenceSnapshot<Int>(Executor {
            if (reject) throw java.util.concurrent.RejectedExecutionException()
            queued.add(it)
        }, Int::toString, {written.add(it)}, {throw IllegalStateException()})
        writer.submit(1)
        reject=false
        writer.submit(1)
        queued.removeFirst().run()
        assertEquals(listOf("1"),written)
    }

    @Test fun failedPublicationAllowsExactRetryEvenIfReporterThrows() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        var reject=true
        val writer=LatestPreferenceSnapshot<Int>(Executor{queued.add(it)},Int::toString,{
            if(reject)throw IllegalStateException()
            written.add(it)
        },{throw IllegalStateException()})
        writer.submit(7)
        queued.removeFirst().run()
        reject=false
        writer.submit(7)
        queued.removeFirst().run()
        assertEquals(listOf("7"),written)
    }

    @Test fun failedExplicitFlushDoesNotSuppressAnExactRetry() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        var reject=true
        val writer=LatestPreferenceSnapshot<Int>(Executor{queued.add(it)},Int::toString,{
            if(reject)throw IllegalStateException()
            written.add(it)
        })
        org.junit.Assert.assertThrows(IllegalStateException::class.java){writer.flush(9)}
        reject=false
        writer.submit(9)
        queued.removeFirst().run()
        assertEquals(listOf("9"),written)
    }

    @Test fun retirementFencesSubmissionsBeforeEncoding() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        lateinit var writer:LatestPreferenceSnapshot<Int>
        writer=LatestPreferenceSnapshot(Executor{queued.add(it)},{
            writer.submit(3)
            it.toString()
        },{written.add(it)})
        writer.submit(1)
        writer.flush(2, retire=true)
        queued.removeFirst().run()
        assertEquals(listOf("2"),written)
    }

    @Test fun newerSnapshotPublishedWhileOldEncodingIsDiscarded() {
        val queued=ArrayDeque<Runnable>()
        val written=mutableListOf<String>()
        lateinit var writer:LatestPreferenceSnapshot<Int>
        writer=LatestPreferenceSnapshot(Executor{queued.add(it)},{
            if(it==1)writer.submit(2)
            it.toString()
        },{written.add(it)})
        writer.submit(1)
        queued.removeFirst().run()
        assertEquals(listOf("2"),written)
    }
}
