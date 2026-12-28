package app.grandvisor

import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CameraHeaderSweepTest {
    @Test fun programmeOnlyPassBoundsTrafficAndRotatesTvCameras() {
        val roster = (1..23).toList()
        val phone = CameraHeaderSweep()
        fun attempt(at: Long) = phone.next(at,1,2,roster,false,10)
        assertEquals(listOf(1,2),attempt(0))
        assertTrue(attempt(100).isEmpty())
        assertEquals((3..22).toList(),(1..10).flatMap { attempt(400L*it) })
        assertTrue(attempt(48_999).isEmpty())
        assertEquals(listOf(23,1),attempt(49_000))
        val tv = CameraHeaderSweep()
        fun tvAt(at:Long) = tv.next(at,1,2,roster,true,10)
        assertEquals((1..5).toList(),(0..4).flatMap { tvAt(400L*it) })
        assertTrue(tvAt(2_000).isEmpty())
        assertEquals(listOf(6),tvAt(46_600))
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
