package app.grandvisor

import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CameraHeaderSweepTest {
    @Test fun nextEditCanPrepareDuringTheExactActiveHandoffOnly() {
        data class Capture(val content: Int)
        val live = Capture(30)
        val stale = live.copy()
        assertTrue(CameraDemand.canOverlapPublication(true,live,live,null))
        assertFalse(CameraDemand.canOverlapPublication(true,live,stale,null))
        assertFalse(CameraDemand.canOverlapPublication(true,null,null,null))
        assertFalse(CameraDemand.canOverlapPublication(false,live,live,null))
        assertFalse(CameraDemand.canOverlapPublication(true,live,live,live))
        assertFalse(CameraDemand.canOverlapPublication(true,live,live,stale))
    }

    @Test fun recoverOnlyMeasuredNewOnboardsBelowTheirEffectiveTarget() {
        fun eligible(height:Int?=360, requested:Int?=540, director:Int?=null, driver:Boolean=true,
                     incumbent:Boolean=false, pinned:Boolean=false) =
            CameraDemand.recoverableAddition(driver,incumbent,pinned,requested,height,director)
        assertTrue(eligible())
        assertTrue(eligible(270,540,360))
        assertFalse(eligible(null))
        assertFalse(eligible(540,1080))
        assertFalse(eligible(requested=0))
        assertFalse(eligible(director=360))
        assertFalse(eligible(driver=false))
        assertFalse(eligible(incumbent=true))
        assertFalse(eligible(pinned=true))
    }

    @Test fun prioritizeEligibleDirectorDriversWithoutRepeatingThemOrOpeningExtraSlots() {
        val sweep = CameraHeaderSweep()
        val roster = listOf("1","2","3","4")
        val priority = listOf("99","4","4","2")
        val first = sweep.next(0,roster,false,2,priority)
        assertEquals(listOf("4","2"), first.map { it.driver })
        assertTrue(sweep.next(500,roster,false,2,priority).isEmpty())
        first.forEach { sweep.finish(it,false,600) }
        assertEquals(listOf("3","1"),sweep.next(700,roster,false,2,priority).map { it.driver })
        val levels = CameraLevel.MOVING
        assertEquals(CameraLevel.OFF,CameraDemand.pendingLevel(levels,levels,5999L,false))
        assertEquals(CameraLevel.METADATA,CameraDemand.pendingLevel(levels,levels,6000L,false))
        assertEquals(CameraLevel.METADATA,CameraDemand.pendingLevel(levels,levels,18000L,true))
        assertEquals(CameraLevel.COMPRESSED,CameraDemand.pendingLevel(levels,levels,12000L,false))
        assertEquals(CameraLevel.OFF,CameraDemand.pendingLevel(levels,CameraLevel.OFF,12000L,false))
    }

    @Test fun foregroundYieldRestoresTheHigherUpgradeWithoutResettingSiblingFailures() {
        val attempts = mutableMapOf("x" to 1,"y" to 2)
        val offers = listOf(640 to 360,960 to 540,1920 to 1080)
        CameraDemand.refundUpgrade(attempts,"x")
        assertEquals(540,CameraDemand.upgradeHeight(270,offers,1080,6,attempts["x"] ?: 0))
        assertEquals(2,attempts["y"])
        assertNull(CameraDemand.upgradeHeight(270,offers,1080,6,attempts.getValue("y")))
    }

    @Test fun programmeOnlyPassBoundsTrafficAndRotatesTvCameras() {
        val roster = (1..23).map { it.toString() }
        val phone = CameraHeaderSweep()
        fun attempt(at: Long) = phone.next(at,roster,false,10).map {
            phone.finish(it,false,at)
            it.driver.toInt()
        }
        assertEquals(listOf(1,2),attempt(0))
        assertTrue(attempt(100).isEmpty())
        assertEquals((3..22).toList(),(1..10).flatMap { attempt(400L*it) })
        assertTrue(attempt(4_400).isEmpty())
        assertTrue(attempt(49_399).isEmpty())
        assertEquals(listOf(23,1),attempt(49_400))
        val tv = CameraHeaderSweep()
        fun tvAt(at:Long) = tv.next(at,roster,true,10).map {
            tv.finish(it,false,at)
            it.driver.toInt()
        }
        assertEquals((1..5).toList(),(0..4).flatMap { tvAt(400L*it) })
        assertTrue(tvAt(2_000).isEmpty())
        assertEquals(listOf(6),tvAt(47_000))
    }

    @Test fun gaslyIsNotLostAfterReopenCancellationOrWorkerRefusal() {
        val headers = CameraHeaderSweep()
        val first = Any()
        val second = Any()
        val roster = listOf("10","30","55")
        assertTrue(headers.bind(7,9,1,first))
        val previous = headers.next(0,roster,false,2)
        headers.finish(previous.last(),false,100)
        assertFalse(headers.bind(7,9,1,first))
        assertTrue(headers.bind(7,9,1,second))
        val reopened = headers.next(101,roster,false,2)
        assertEquals(listOf("10","30"),reopened.map { it.driver })
        headers.finish(previous.first(),false,110)
        assertTrue(headers.next(600,roster,false,2).isEmpty())
        headers.release(reopened.last())
        val single = headers.next(601,roster,false,2).single()
        assertEquals("55",single.driver)
        headers.finish(single,false,650)
        headers.cancel(700)
        val refunded = headers.next(1100,roster,false,2).single()
        assertEquals("30",refunded.driver)
        headers.finish(refunded,false,1200)
        assertTrue(headers.next(3000,roster,false,2).isEmpty())
        val retry = headers.next(3400,roster,false,2).single()
        assertTrue(retry.retry)
        assertEquals("10",retry.driver)
        headers.finish(retry,true,3500)
        assertTrue(headers.next(4000,roster,false,2).isEmpty())
        assertTrue(headers.next(5000,roster,false,2).isEmpty())
        assertTrue(headers.bind(7,9,2,second))
        assertEquals("10",headers.next(5001,roster,false,1).single().driver)
        assertTrue(headers.bind(7,11,2,second))
        assertEquals("10",headers.next(5002,roster,false,1).single().driver)
    }

    @Test fun lawsonForegroundRereadCarriesExactProvenanceWithoutAdvertisingAnEarlyRead() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=true) { 10L }
        val scope = cache.scope("ua","token","entitlement")
        val ticket = scope.fragmentTicket()!!
        val trace = A4SwitchTiming(0L) { 4_000_000L }
        val read = trace.Read(A4SwitchTiming.Role.VIDEO,378,2)
        val key = FiniteArchiveMetadataReuse.FragmentKey("https://fixture/378",0,100,"init",0,5760000,0)
        assertNull(read.foregroundReceipt(ticket,100))
        read.finish(100,183)
        assertNull(read.foregroundReceipt(ticket,99))
        val receipt = requireNotNull(read.foregroundReceipt(ticket,100))
        assertTrue(receipt.timingOnly)
        assertFalse(scope.rememberReplayFragment(key,ByteArray(99),1000,1024,ticket,"wifi",false,early=receipt))
        assertTrue(scope.rememberReplayFragment(key,ByteArray(100),1000,1024,ticket,"wifi",false,early=receipt))
        assertNull(scope.fragmentHit(key,1024,"mobile",requireNetworkScope=true))
        val hit = requireNotNull(scope.fragmentHit(key,1024,"wifi",requireNetworkScope=true))
        assertSame(receipt,hit.usage.early)
        scope.consumedSources(arrayOf(hit.usage))
        assertFalse(receipt.inspected)
        trace.reused(378,2,0,0,100,false,early=hit.usage.early)
        val timing = trace.snapshot()
            .put("atIntent",JSONObject("""{"incomingCount":1,"incomingAlreadyInstalled":0,"pendingPreviouslySelected":0,"visibleCount":2}"""))
            .put("pickerActivation",JSONObject("""{"freshOnboardAtChoice":true,"predecodeAtApply":"NONE"}"""))
            .put("verifiedReadinessAtActivation",JSONObject("""{"incomingSupply":["VIDEO"]}"""))
        val report = JSONObject("""{"addedSources":["driver"]}""").put("switchTiming",timing)
        assertEquals("FRESH_NETWORK",A7PhoneEvidence.category(report))
        val other = A4SwitchTiming(0L) { 5_000_000L }
        other.reused(378,2,0,0,100,true,early=hit.usage.early)
        assertFalse(other.snapshot().getJSONArray("reads").getJSONObject(0).has("earlyRequestId"))
        timing.getJSONArray("reads").getJSONObject(1).remove("earlyRequestId")
        assertEquals("UNVERIFIED",A7PhoneEvidence.category(report))
        assertEquals("VIDEO",A7PhoneEvidence.summarize(report).getString("missingAtApply"))
        cache.clear()
    }

    @Test fun idleHeadersCannotDisplaceProgrammeOrEscapeTheirNetworkAndDeadline() {
        var now = 100L
        val cache = FiniteArchiveMetadataReuse(replaySnapshots=true) { now }
        val scope = cache.scope("ua","token","entitlement")
        fun key(i:Int) = FiniteArchiveMetadataReuse.InitKey("https://fixture/init?id=$i",0,-1)
        fun hit(i:Int, network:String="wifi") =
            scope.initializationHit(key(i),networkScope=network,requireNetworkScope=true)?.bytes
        (1..8).forEach { assertTrue(scope.rememberInit(key(it),byteArrayOf(4),200,networkScope="wifi")) }
        val (warm, receipt) = scope.withIdleHeaders(true)
        assertTrue(warm.headersOnly)
        assertFalse(warm.rememberInit(key(3),byteArrayOf(2),100,true,"wifi"))
        assertFalse(warm.rememberInit(key(9),"pssh".toByteArray(),100,true,"wifi"))
        assertFalse(warm.rememberInit(key(9),byteArrayOf(2),100,true))
        (9..13).forEach { assertTrue(warm.rememberInit(key(it),byteArrayOf(2),100,true,"wifi")) }
        assertFalse(warm.rememberInit(key(14),byteArrayOf(2),100,true,"wifi"))
        receipt.retireReads()
        (1..8).forEach { assertArrayEquals(byteArrayOf(4),hit(it)) }
        assertNull(hit(9,"mobile"))
        assertArrayEquals(byteArrayOf(2),scope.initializationHit(key(9),false,"wifi")?.bytes)
        assertNull(scope.initialization(key(9)))
        hit(9)!!.fill(0)
        assertArrayEquals(byteArrayOf(2),hit(9))
        now = 200
        assertNull(hit(9))
        assertTrue(scope.withIdleHeaders(false).first.rememberInit(key(14),byteArrayOf(2),100,true,"wifi"))
        cache.scope("ua","other-token","entitlement")
        assertNull(hit(14))
    }

    @Test fun headerCoverageNeverSubstitutesForVideoEvidence() {
        val report=JSONObject("""{"addedSources":["driver"],"switchTiming":{
            "atIntent":{"incomingCount":1,"incomingAlreadyInstalled":0,"pendingPreviouslySelected":0,"visibleCount":1},
            "pickerActivation":{"freshOnboardAtChoice":true,"predecodeAtApply":"NONE"},
            "verifiedReadinessAtActivation":{"incomingSupply":["VIDEO"]},
            "reads":[{"role":"VIDEO","requestId":1,"lane":1,"bytes":100,"completed":true,"beginMs":5}]}}""")
        fun state() = A7PhoneEvidence.summarize(report).getString("freshMetadataAtApply")
        assertEquals("METADATA_ONLY",state())
        val timing=report.getJSONObject("switchTiming")
        timing.getJSONObject("verifiedReadinessAtActivation").getJSONArray("incomingSupply").put(0,"MASTER")
        assertEquals("COLD_MASTER",state())
        timing.getJSONArray("reads").getJSONObject(0).put("beginMs",-1)
        assertEquals("UNQUALIFIED",state())
    }
}
