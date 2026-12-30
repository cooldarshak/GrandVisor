package app.grandvisor

import app.grandvisor.tiled.ArchiveFragmentFlights
import app.grandvisor.tiled.ArchiveResponseFreshness
import app.grandvisor.tiled.CameraRangeIndex
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.FutureTask
import app.grandvisor.tiled.PlanRRangeReader

class CameraDelivery184Test {
    @Test fun earlyBoundarySurvivesAnInitRaceButOnlyValidatedMediaCanComplete() {
        val body=ByteArray(128) { it.toByte() }
        val flights=ArchiveFragmentFlights()
        val media=FiniteArchiveMetadataReuse.FragmentKey("camera",0,128,"i",100,10,0)
        val key=ArchiveFragmentFlights.Key(media,"net","car",100L)
        val init=app.grandvisor.tiled.ArchiveCameraInit<String>()
        assertTrue(init.attach { flights.publish(key) })
        val read=init.prefixObserver()
        read.declaredBuffer(body,true)
        read.read(body,0,32,System.nanoTime())
        assertFalse(read.singleBody(120))
        assertTrue(read.singleBody(96))
        assertNull(flights.join(key,128))
        init.resolve("map")
        val (_,producer)=requireNotNull(init.await())
        val next=requireNotNull(flights.successor(key,128))
        val boundary=CountDownLatch(1)
        val sink=object:app.grandvisor.tiled.ProgressiveReadObserver {
            override fun buffer(bytes:ByteArray) {}
            override fun read(bytes:ByteArray,offset:Int,count:Int,arrivedAt:Long) {
                assertNotSame(body,bytes)
                assertArrayEquals(body.copyOfRange(offset,offset+count),bytes.copyOfRange(offset,offset+count))
            }
            override fun decline() {}
            override fun acceptsTail()=true
            override fun singleBody(end:Int):Boolean {
                assertEquals(96,end)
                boundary.countDown()
                return true
            }
        }
        val task=FutureTask { next.takeIndexed(3000,null,sink) }
        Thread(task).start()
        try {
            assertTrue(boundary.await(2,TimeUnit.SECONDS))
            assertFalse(task.isDone)
            read.read(body,32,96,System.nanoTime())
            producer.finish(body,ArchiveResponseFreshness.Outcome.FRESH,"net")
            assertArrayEquals(body,task.get(2,TimeUnit.SECONDS))
        } finally { init.close() }
    }

    @Test fun individualConfirmationKeepsMissingSidesAndUsesTheActualControllerClock() {
        val trial=CameraTrial(CameraTrial.Mode.OBSERVE,CameraOutput(CameraOutput.Route.PHONE,false,false,false),1L)
        val report=JSONObject("""{"id":1,"addedSources":["a","b"],"a7":{},
            "a6":{"controller":"DIRECTOR","detectionToTraceMs":25},
            "firstMovingFrameByFeed":{"a":{"tapToEglMs":400,"confirmationMs":435},
                "b":{"tapToEglMs":550,"confirmationMs":610}}}""")
        assertEquals(listOf(460.0,635.0),trial.laneMotion(report))
        report.getJSONObject("firstMovingFrameByFeed").remove("b")
        assertEquals(listOf(460.0,null),trial.laneMotion(report))
        trial.record(report,"1,2",0,true,null)
        val pick=JSONObject(trial.freeze().checkpoint().substringAfter(" ")).getJSONArray("picks").getJSONObject(0)
        assertTrue(pick.getJSONArray("laneConfirmationMs").isNull(1))
        report.getJSONObject("a6").put("controller","PICKER")
        assertTrue(trial.laneMotion(report).isEmpty())
        report.put("switchTiming",JSONObject("""{"pickerActivation":{"choiceToApplyMs":100,"applyToTraceMs":25}}"""))
        assertEquals(listOf(560.0,null),trial.laneMotion(report))
        report.getJSONObject("a7").put("senderOnly",true)
        assertTrue(trial.laneMotion(report).isEmpty())
    }

    @Test fun appliedLiveWindowRequiresTheSamePickerOwner() {
        val origin=Any()
        assertTrue(CameraDemand.ownsWindow(origin,origin,null))
        assertTrue(CameraDemand.ownsWindow(origin,null,origin))
        assertFalse(CameraDemand.ownsWindow(origin,null,null))
        assertFalse(CameraDemand.ownsWindow(origin,Any(),origin))
        assertFalse(CameraDemand.ownsWindow(origin,null,Any()))
    }

    @Test fun strongTagCanUseTheSameExactResponseWithoutAnExtraRequest() {
        val headers=mapOf("Content-Length" to listOf("128"),"ETag" to listOf("\"abc\""))
        assertTrue(PlanRRangeReader.singleBody(headers,128,200))
        assertFalse(PlanRRangeReader.singleBody(headers+("ETag" to listOf("W/\"abc\"")),128,200))
        assertFalse(PlanRRangeReader.singleBody(headers+("Transfer-Encoding" to listOf("chunked")),128,200))
    }

    @Test fun earlyStopMarksOnlyTheRunningPhaseAndRetainsTheReason() {
        val suite = CameraSuite(CameraOutput(CameraOutput.Route.PHONE,false,false,false),5)
        suite.record(CameraSuite.Phase.COLD,"OBSERVED","Four cold trials")
        suite.record(CameraSuite.Phase.RANGE,"RUNNING","Started")
        suite.interrupted("CONTINUITY_BREAK","Stopped after first request")
        val row = JSONObject(suite.checkpoint("STOPPED").substringAfter(" "))
        val steps = row.getJSONArray("steps")
        assertEquals("CONTINUITY_BREAK",row.getString("stopReason"))
        assertEquals("OBSERVED",steps.getJSONObject(0).getString("status"))
        assertEquals("INTERRUPTED",steps.getJSONObject(1).getString("status"))
        assertEquals("Stopped after first request",steps.getJSONObject(1).getString("detail"))
        assertEquals("NOT_RUN",steps.getJSONObject(2).getString("status"))
    }

    @Test fun allOwnersExerciseColdIntentWithoutForcingClearOnlyTechniques() {
        val phases=CameraSuite.Phase.entries
        assertEquals("COLD",phases.first().name)
        assertEquals(9,phases.size)
        assertEquals("DIRECTOR",phases.last().name)
        for (route in CameraOutput.Route.entries) for (live in listOf(true,false))
            for (secure in listOf(true,false)) for (remote in listOf(true,false)) {
                val suite=CameraSuite(CameraOutput(route,secure,live,remote),42)
                val allowed=phases.filter { suite.excluded(it)==null }
                if (live) assertEquals(listOf("COLD","METADATA","ORDINARY","GRID","MANUAL","DIRECTOR"),allowed.map { it.name })
                else if (secure || remote) assertEquals(listOf("COLD","ORDINARY","GRID","MANUAL","DIRECTOR"),allowed.map { it.name })
                else assertEquals(phases,allowed)
            }
    }

    @Test fun rotationRetainsColdAndAllChecksIncludingUnavailableAndInterruptedArms() {
        val owner=CameraOutput(CameraOutput.Route.PHONE,false,false,false)
        val history=DiagnosticHistory()
        val cold=CameraTrial(CameraTrial.Mode.COLD,owner,1)
        cold.failed("5","UNCONFIRMED",0)
        val suite=CameraSuite(owner,5)
        history.retain(cold.checkpoint())
        history.retain(suite.checkpoint("RUNNING"))
        suite.record(CameraSuite.Phase.COLD,"NO_SAMPLE","Not cold")
        suite.record(CameraSuite.Phase.RANGE,"INTERRUPTED","No proof")
        history.retain(suite.checkpoint("STOPPED",2,1))
        assertEquals(2,history.context().size)
        assertTrue(cold.checkpoint() in history.context())
        val result=JSONObject(history.context().single { it.startsWith("A7_SUITE ") }.substringAfter(" "))
        assertEquals(1,result.getInt("interruptions"))
        assertEquals("STOPPED",result.getString("state"))
        val steps=result.getJSONArray("steps")
        assertEquals(9,steps.length())
        assertEquals("NO_SAMPLE",steps.getJSONObject(0).getString("status"))
        assertEquals("NOT_RUN",steps.getJSONObject(8).getString("status"))
        assertTrue(cold.coverage("DIRECTOR").contains("No Director"))
        history.clear()
        assertTrue(history.context().isEmpty())
    }

    @Test fun independentLayoutSuccessorsShareOneFlightAndCannotReadEachOthersCopy() {
        val flights=ArchiveFragmentFlights()
        val m=FiniteArchiveMetadataReuse.FragmentKey("camera",0,4,"i",100,10,0)
        val key=ArchiveFragmentFlights.Key(m,"n","car",100L)
        val producer=requireNotNull(flights.publish(key))
        val first=requireNotNull(flights.join(key,4))
        assertNull(flights.join(key,4))
        val next=requireNotNull(flights.successor(key,4))
        assertNull(flights.successor(key,4))
        assertNull(flights.successor(ArchiveFragmentFlights.Key(m,"other","car",100L),4))
        val bytes=byteArrayOf(4,3,2,1)
        producer.finish(bytes,ArchiveResponseFreshness.Outcome.FRESH,"n")
        val a=requireNotNull(first.take(200))
        a.fill(0)
        assertArrayEquals(bytes,next.take(200))
        assertNull(flights.successor(key,4))
        val producer2=requireNotNull(flights.publish(key))
        val stale=requireNotNull(flights.successor(key,4))
        val stale2=requireNotNull(flights.successor(key,4))
        producer2.finish(bytes,ArchiveResponseFreshness.Outcome.FRESH,"n")
        flights.clear()
        assertNull(stale.take(200))
        assertNull(stale2.take(200))
    }

    @Test fun selectionIdentityCoversRouteQualitySessionAndWindowButDoesNotLogLocator() {
        val request=CameraRequest(9L,Channel("Driver",3,racingNumber=44),false,1,2,3,4,
            "network","scope","secret",540,55,22)
        assertEquals(request,request.copy())
        assertFalse(request.toString().contains("secret"))
        val changes=listOf(request.copy(epoch=9),request.copy(cast=9),request.copy(display=9),
            request.copy(permission=9),request.copy(height=720),request.copy(parentUs=99),
            request.copy(network="different"),request.copy(locator="other"))
        assertTrue(changes.none { it==request })
        assertEquals(setOf(0,8,9),CameraDemand.rollingBatch(10))
        assertTrue(CameraDemand.rollingBatch(3).isEmpty())
    }

    @Test fun diagnosticSeparatesEntryPairAndContinuationAndRejectsFalseSync() {
        fun prefix(depends:Boolean=false,reordered:Boolean=false) = ByteBuffer.allocate(108).apply {
            putInt(100).putInt(0x6d6f6f66)
            putInt(92).putInt(0x74726166)
            putInt(16).putInt(0x74666864).putInt(0x020000).putInt(1)
            putInt(68).putInt(0x7472756e).putInt(0xe01).putInt(4).putInt(108)
            repeat(4) {
                putInt(100).putInt(if (depends && it==0) 0x01000000 else (it%2)*65536)
                putInt(if (reordered && it==1) 100 else 0)
            }
            putInt(408).putInt(0x6d646174)
        }.array()
        val probe=requireNotNull(CameraRangeIndex.probe(prefix(),508,0,4000))
        assertEquals(208,probe.firstEnd)
        assertEquals(308,probe.pairEnd)
        assertEquals(2,probe.nextSync)
        assertNull(CameraRangeIndex.probe(prefix(true),508,0,4000))
        assertNull(CameraRangeIndex.probe(prefix(reordered=true),508,0,4000))
    }
}
