package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class HudPresentationProbeTest {
    @Test fun sceneDefersAccessAndOnlyAttributesTheOriginalFrame() {
        var now = 100L
        val seen = mutableListOf<Long>()
        val probe = HudPresentationProbe(1, { 7L }, { id ->
            seen.add(id)
            if (seen.size == 1) -0x13002L else now
        }, { now }, {}, deferSceneQueries = true)
        probe.afterSwap(probe.beforeSwap(), null)
        assertTrue(seen.isEmpty())
        now += 32_000_000L
        probe.poll()
        assertEquals(0L, probe.take().presentCompleted)
        now += 32_000_000L
        probe.poll()
        assertEquals(listOf(7L, 7L), seen)
        assertEquals(1L, probe.take().presentCompleted)
    }

    @Test fun persistentAccessDenialCannotQualifyPresentation() {
        var now = 100L
        var id = 0L
        val probe = HudPresentationProbe(1, { ++id }, { -0x13002L }, { now }, {}, deferSceneQueries = true)
        repeat(3) {
            probe.afterSwap(probe.beforeSwap(), null)
            repeat(3) { now += 32_000_000L; probe.poll() }
        }
        assertNull(probe.beforeSwap())
        val proof = probe.take()
        assertEquals(3L, proof.presentQueryFailed)
        assertEquals(0L, proof.presentCompleted)
    }

    @Test fun missingCurrentEglContextIsRetryableAndDoesNotBecomeCapabilityProof() {
        var now=100L; var calls=0
        val probe=HudPresentationProbe(17,{ if(calls++==0) -8L else 1L },{ now+1L },{now},{})
        assertNull(probe.beforeSwap())
        assertTrue(probe.counters().contains("id_no_current_egl_context:1"))
        assertFalse(probe.counters().contains("capability=UNSUPPORTED"))
        now+=50_000_000L
        val id=probe.beforeSwap()
        assertEquals(1L,id)
        probe.afterSwap(id,null)
        assertEquals(1L,probe.take().presentCompleted)
    }
    @Test fun failedTimestampQueriesBackOffWithoutPretendingPresentation(){
        var now=100L;var ids=0L;var result=-3L
        val probe=HudPresentationProbe(1,{++ids},{result},{now},{})
        repeat(3){probe.afterSwap(probe.beforeSwap(),null)}
        assertEquals(3L,probe.take().presentQueryFailed)
        assertNull(probe.beforeSwap())
        now+=100_000_000L
        result=now+1L
        probe.afterSwap(probe.beforeSwap(),null)
        assertEquals(1L,probe.take().presentCompleted)
        assertNotNull(probe.beforeSwap())
    }
    @Test fun unsupportedIsTerminalForThisOwner(){
        var ids=0; var queries=0
        val probe=HudPresentationProbe(7,{ids++; 1},{queries++; -4},{100},{})
        probe.afterSwap(probe.beforeSwap(),null)
        repeat(10) { assertNull(probe.beforeSwap()); probe.poll() }
        assertEquals(1,ids); assertEquals(1,queries)
        assertTrue(probe.counters().contains("capability=UNSUPPORTED"))
        assertEquals(0L,probe.take().presentSupported)
    }
    @Test fun unsupportedIdIsTerminalWithoutQuery(){
        var ids=0; var queries=0
        val probe=HudPresentationProbe(8,{ids++; -4},{queries++; 0},{100},{})
        repeat(10) { assertNull(probe.beforeSwap()) }
        assertEquals(1,ids); assertEquals(0,queries)
        assertTrue(probe.counters().contains("capability=UNSUPPORTED"))
    }
    @Test fun unsupportedCapabilityDoesNotLeakToAnotherOwner(){
        val unsupported=HudPresentationProbe(1,{-4},{-4},{100},{})
        assertNull(unsupported.beforeSwap())
        var observed=0
        val supported=HudPresentationProbe(2,{1},{101},{100},{}, { _,_ -> observed++ })
        supported.afterSwap(supported.beforeSwap(),null)
        assertEquals(1,observed)
        assertEquals(1L,supported.take().presentCompleted)
    }
    @Test fun pendingInvalidAndCompletedAreSeparate(){
        var now=100L
        var next=0L
        val values=mutableMapOf<Long,Long>()
        val traces=mutableListOf<String>()
        val probe=HudPresentationProbe(7,{next++},{values[it]?:-2L},{now},{traces+=it})
        val stamp=HudFrameStamp(1,1000,2,3000)
        probe.afterSwap(probe.beforeSwap(),stamp)
        assertEquals(1L,probe.take().presentRequested)
        values[0]=140;now=150
        probe.poll()
        val done=probe.take()
        assertEquals(1L,done.presentCompleted)
        assertEquals(40L,done.maxPresentDelayNs)
        assertTrue(traces.single().contains("mediaTimeMs=3000"))
        probe.afterSwap(probe.beforeSwap(),stamp)
        values[1]=-1
        probe.poll()
        assertEquals(1L,probe.take().presentInvalid)
    }
    @Test fun queueAndFinalWaitAreBounded(){
        var now=1L
        var next=0L
        val probe=HudPresentationProbe(1,{next++},{-2},{now},{})
        repeat(12){probe.afterSwap(probe.beforeSwap(),null)}
        assertEquals(0L,probe.take().presentExpired)
        assertTrue(probe.counters().contains("backlogSkipped=4"))
        assertEquals(8L,next)
        now+=500_000_000
        probe.poll()
        assertEquals(8L,probe.take().presentExpired)
        assertFalse(probe.hasPending())
        probe.beforeSwap();probe.failedSwap()
        assertEquals(0L,probe.take().presentRequested)
        probe.close()
    }
    @Test fun cumulativeTypedErrorsAndAbandonmentSurviveIntervalReset(){
        var now=100L
        var result=-0x13002L
        var queries=0
        val traces=mutableListOf<String>()
        val probe=HudPresentationProbe(42,{1},{queries++;result},{now},{traces+=it})
        probe.afterSwap(probe.beforeSwap(),null)
        assertEquals(1L,probe.take().presentQueryFailed)
        result=-2L
        probe.afterSwap(probe.beforeSwap(),null)
        val before=queries
        probe.abandon()
        assertEquals(before,queries)
        val final=traces.last()
        assertTrue(final.contains("totalRequested=2"))
        assertTrue(final.contains("totalQueryFailed=1"))
        assertTrue(final.contains("query_egl_0x3002:1"))
        assertTrue(final.contains("abandoned=1"))
        assertTrue(final.contains("totalCompleted=0"))
    }
    @Test fun unknownAndInconsistentTimesNeverBecomeCompleted(){
        var result=-3L
        val probe=HudPresentationProbe(1,{1},{result},{100},{})
        probe.afterSwap(probe.beforeSwap(),null)
        assertEquals(1L,probe.take().presentQueryFailed)
        result=99L
        probe.afterSwap(probe.beforeSwap(),null)
        assertEquals(1L,probe.take().presentQueryFailed)
    }
}
