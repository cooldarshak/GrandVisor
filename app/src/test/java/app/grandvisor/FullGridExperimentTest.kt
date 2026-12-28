package app.grandvisor

import app.grandvisor.FullGridExperiment.Mode
import app.grandvisor.FullGridExperiment.Scope
import org.junit.Assert.*
import org.junit.Test

class FullGridExperimentTest {
    private val roster = (1..22).map { it.toString() }.toSet()
    private val programme = 1920 to 1080
    private val onboard = 480 to 270
    private fun grid(mode:Mode = Mode.CLEAR_RAMP, scope:Scope = Scope.DEVICE, max:Int = 22,
                     installed: Map<Int,String> = emptyMap()) =
        FullGridExperiment.Plan(mode,scope,roster,max,"main",programme,installed)
    private fun trial(plan: FullGridExperiment.Plan, route:MovingCameraPool.Route = MovingCameraPool.Route.PHONE,
                      secure:Boolean = false, live:Boolean = false) =
        CameraCapacityTrial(plan.limit,0,MovingCameraPool.Output(route,secure,live,plan.scope == Scope.RECEIVER),
            this,1,1,listOf(1)+plan.installed.keys,plan)
    private fun at(t:Long,n:Int, ids:Set<String> = roster.take(n).toSet()) =
        CameraCapacityTrial.Evidence(t,n.toLong(),n,(t/20).toInt(),t*1000,t,0,0,0,0,1,1,50.0,1,true,
            ids,3840,1920)

    @Test fun exactMaskAndObservedSourceRenditionsRequired() {
        val plan = grid()
        val labels = listOf("a","main","b")
        fun hidden(ids: Map<String,String> = mapOf("a" to "1","b" to "2"),
                   shown: List<Int> = listOf(1), main:Pair<Int,Int> = programme,
                   camera:Pair<Int,Int>? = onboard) =
            plan.drivers(labels,ids,shown) { if (it == "main") main else camera }
        assertEquals(setOf("1","2"),hidden())
        assertTrue(hidden(shown=listOf(0)).isEmpty())
        assertTrue(hidden(shown=listOf(1,2)).isEmpty())
        assertTrue(hidden(main=640 to 360).isEmpty())
        assertTrue(hidden(camera=960 to 544).isEmpty())
        assertTrue(hidden(camera=null).isEmpty())
        assertTrue(hidden(mapOf("a" to "1","b" to "1")).isEmpty())
        assertTrue(hidden(mapOf("a" to "1","b" to "999")).isEmpty())
        assertTrue(hidden(mapOf("a" to "1")).isEmpty())
    }

    @Test fun fullTwentyTwoStepsWithOneDecoderRequireDistinctRetainedDriversAndUnbrokenAudio() {
        for (route in MovingCameraPool.Route.entries) {
            val plan = grid(scope=if (route == MovingCameraPool.Route.PHONE || route == MovingCameraPool.Route.TV)
                Scope.DEVICE else Scope.SENDER)
            val trial = trial(plan,route)
            var t=0L
            for (n in 1..22) {
                repeat(32) { trial.sample(at(t,n)); t+=250 }
                assertEquals(n-1,trial.best)
                trial.sample(at(t,n))
                t+=250
                assertEquals(n,trial.best)
            }
            assertEquals(roster,trial.verifiedDrivers)
            assertEquals("FULL_ROSTER",trial.result)
        }
    }

    @Test fun retainedReceiverAndInstalledSetHaveDifferentMeasuredLimits() {
        for (live in listOf(true,false)) for (secure in listOf(true,false)) {
            val preloaded = mapOf(2 to "1",3 to "2")
            val paired = trial(grid(Mode.PAIRED_RAMP,Scope.RECEIVER,7,preloaded),
                MovingCameraPool.Route.GRANDVISOR,secure,live)
            val fixed = trial(grid(Mode.INSTALLED_SET,Scope.DEVICE,2,preloaded),
                MovingCameraPool.Route.TV,secure,live)
            var t=0L
            for (n in 2..7) repeat(33) {
                if (n==2) fixed.sample(at(t,n))
                paired.sample(at(t,n))
                t+=250
            }
            assertEquals("INSTALLED_SET_ONLY",fixed.result)
            assertEquals(2,fixed.best)
            assertEquals("RECEIVER_LIMIT",paired.result)
            assertEquals(7,paired.best)
        }
    }

    @Test fun noFalsePassFromRotationDuringHoldOrBetweenSteps() {
        val changed = trial(grid())
        changed.sample(at(0,1))
        changed.sample(at(250,1,setOf("2")))
        assertEquals("SOURCE_CHANGED",changed.result)
        val next = trial(grid())
        repeat(33) { next.sample(at(it*250L,1)) }
        next.sample(at(8250,2,setOf("2","3")))
        assertEquals("ROSTER_CHANGED",next.result)
        assertEquals(setOf("1"),next.verifiedDrivers)
        val missing = trial(grid())
        missing.sample(at(0,1, emptySet()))
        assertEquals("UNVERIFIED_ROSTER",missing.result)
    }

    @Test fun audioAndDecoderContinuityCheckedWhileWaitingForNextCamera() {
        for (bad in listOf(at(8250,1).copy(audioMs=8000),at(8250,1).copy(decoderCount=2),
            at(8250,1).copy(underruns=1),at(8250,1).copy(trackEvents=2),at(8250,1).copy(drops=1))) {
            val trial = trial(grid())
            repeat(33) { trial.sample(at(it*250L,1)) }
            trial.sample(bad)
            assertNotNull(trial.result)
            assertEquals(1,trial.best)
        }
    }

    @Test fun measuredIncumbentIsChargedOnceAndEveryNewCameraIsReserved() {
        val mib=1024L*1024
        assertEquals(38*mib,FullGridExperiment.charge(4*mib,4*mib,1,20*mib))
        assertEquals(50*mib,FullGridExperiment.charge(4*mib,4*mib,2,20*mib))
        assertEquals(68*mib,FullGridExperiment.charge(0,0,2,20*mib))
        assertNull(FullGridExperiment.charge(Int.MAX_VALUE.toLong(),1,1,20*mib))
    }
}
