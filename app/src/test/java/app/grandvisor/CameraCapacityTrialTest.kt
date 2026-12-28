package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class CameraCapacityTrialTest {
    private fun trial() = CameraCapacityTrial(9,0,
        MovingCameraPool.Output(MovingCameraPool.Route.TV,false,false,false),this,7,17,listOf(1))
    private fun at(t: Long, count: Int = 1) = CameraCapacityTrial.Evidence(t,count.toLong(),count,
        (t/20).toInt(),t*1000,t,0,0,0,0,1,1,50.0,1,true)

    @Test fun requiresEightSecondsAtEachDistinctInstalledCount() {
        val test = trial()
        var t = 0L
        for (n in 1..9) {
            repeat(32) {
                test.sample(at(t,n))
                t+=250
            }
            assertEquals(n-1,test.best)
            test.sample(at(t,n))
            assertEquals(n,test.best)
            t+=250
        }
        assertEquals("AVAILABLE_LIMIT",test.result)
    }

    @Test fun failsClosedOnBrokenAudioVideoOrDecoderEvidence() {
        val v = at(250)
        for ((change,reason) in listOf(v.copy(underruns=1) to "AUDIO",v.copy(audioErrors=1) to "AUDIO",
            v.copy(audible=false) to "PROGRAMME_AUDIO",v.copy(trackEvents=2) to "OWNER_CHANGED",
            v.copy(decoderEvents=2) to "OWNER_CHANGED",v.copy(decoderCount=2) to "DECODER_COUNT",
            v.copy(drops=1) to "FRAME_DROPS",v.copy(breaks=1) to "PRESENTATION_GAP",
            v.copy(generation=2) to "PREVIEW_LOST",v.copy(moving270=0) to "PREVIEW_LOST",
            v.copy(ptsUs=0) to "CLOCK_STALLED",v.copy(audioMs=0) to "CLOCK_STALLED",
            v.copy(frames=0) to "CLOCK_STALLED",v.copy(frames=-1) to "NO_COUNTERS",
            v.copy(now=2000) to "MISSING_SAMPLE")) {
            val test = trial()
            test.sample(at(0))
            test.sample(change)
            test.sample(at(500))
            assertEquals(reason,test.result)
            assertEquals(0,test.best)
        }
    }

    @Test fun timeoutsAndNetworkFailuresDoNotProveHardwareLimits() {
        val test = trial()
        repeat(33) { test.sample(at(it*250L)) }
        test.waitingFor="SOURCE_UNAVAILABLE"
        repeat(180) { test.sample(at(8250L+it*250L)) }
        assertEquals(1,test.best)
        assertEquals("SOURCE_UNAVAILABLE",test.result)
    }

    @Test fun lateArmedSecondCutGetsItsEntireHoldWithoutRenewableGrace() {
        val test = trial()
        repeat(33) { test.sample(at(it*250L)) }
        repeat(179) { test.sample(at(8250L+it*250L)) }
        test.armed(52831,2419)
        assertFalse(test.timedOut(53468))
        for (t in 53000L..55000L step 250) test.sample(at(t))
        for (t in 55250L..63000L step 250) test.sample(at(t,2))
        assertEquals(1,test.best)
        test.sample(at(63250,2))
        assertEquals(2,test.best)
        assertNull(test.result)
        assertTrue(test.timedOut(108250))
        val missing = trial()
        missing.armed(44831,2419)
        missing.armed(48000,8000)
        assertTrue(missing.timedOut(49250))
    }

    @Test fun continuousButSlowOutputCannotPass() {
        val test = trial()
        repeat(33) { test.sample(at(it*250L).copy(frames=it*5)) }
        assertEquals("BELOW_RATE",test.result)
        assertEquals(0,test.best)
    }
}
