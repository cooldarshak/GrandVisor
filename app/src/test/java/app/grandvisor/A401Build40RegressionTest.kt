package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class A401Build40RegressionTest {
    @Test fun freshTransfersCanUseEarlierGroupWithoutOverridingSlowOrUnknownNetwork() {
        assertEquals(5700L, ArchiveCameraChange.forecastMs(8,4,1,0))
        assertEquals(3300L, ArchiveCameraChange.forecastMs(8,4,1,800))
        assertEquals(6000L, ArchiveCameraChange.forecastMs(8,4,1,1750))
        assertEquals(0L, ArchiveCameraChange.forecastMs(8,8,1,1750))
    }

    @Test fun chargeOnlyOtherMetadataBatchesAndAllProgrammeSockets() {
        assertEquals(2, ArchiveCameraChange.competingReads(2, 2, 2))
        assertEquals(3, ArchiveCameraChange.competingReads(1, 4, 2))
        assertEquals(1, ArchiveCameraChange.competingReads(1, 1, 2))
        assertEquals(2868L, ArchiveCameraChange.forecastMs(8, 4, 1, 692))
    }

    @Test fun probeRequiresRealReadReserveAndQueuedInternalBoundary() {
        assertTrue(ArchiveCameraChange.canMeasureEarlierGroup(4704,1500,22333,1f,true))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(4704,1500,22333,1f,false))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(4704,0,22333,1f,true))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(4704,1500,6000,1f,true))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(4704,5100,22333,1f,true))
    }

    @Test fun nearMissCanMeasureOnlyWithinOneFrameAndWithPlaybackReserve() {
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(1331,1333,22_333,1f,true))
        assertTrue(ArchiveCameraChange.canMeasureEarlierGroup(1331,1333,22_333,1f,true,20))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(1331,1351,22_333,1f,true,20))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(1331,1333,5_330,1f,true,20))
        assertFalse(ArchiveCameraChange.canMeasureEarlierGroup(1331,1333,22_333,1f,false,20))
    }

    @Test fun doNotAttributeAnotherGroupsFetchToASkippedCandidate() {
        var ns = 0L
        val trace = A4SwitchTiming(0L) { ns }
        trace.forecast(446,4,8,1,5700,4704,true)
        ns = 1_251_000_000L
        trace.group(447,1127,67,4,emptyList())
        fun result() = trace.snapshot().getJSONArray("forecastObservations").getJSONObject(0)
        assertEquals("NO_MATCHING_COMPLETION",result().getString("status"))
        trace.group(446,1100,77,5,emptyList())
        assertEquals(1251.0,result().getDouble("decisionToReadyMs"),0.01)
        assertEquals(1100L,result().getLong("fetchWallMs"))
        trace.group(446,1050,34,1,emptyList())
        assertEquals("AMBIGUOUS",result().getString("status"))
        assertFalse(result().has("decisionToReadyMs"))
    }

    @Test fun sharedMissRequiresExactOwnerAndExpires() {
        val hint = ArchiveOfferHint()
        val token = "test"
        fun match(time:Long=100, key:String=token, network:Long=4, id:Long=1) =
            hint.matches(id,1025,network,"HLS",time,key,"plan")
        fun record(status:Int, code:String) = hint.rememberAfterSuccess(
            F1TvHttpException(status,"CONTENT/PLAY",code),1,1025,4,"HLS",100,token,"plan")
        record(500,"ACN_1006")
        assertFalse(match())
        record(403,"ACN_1005")
        assertFalse(match())
        record(404,"ACN_1005")
        assertTrue(match())
        assertFalse(match(99))
        assertFalse(match(60100))
        assertFalse(match(key=String(token.toCharArray())))
        assertFalse(match(network=5))
        assertFalse(match(id=2))
        hint.clear()
        assertFalse(match())
    }

    @Test fun anExplicitReselectionCanUseAvailableReserveButCannotRenewIt() {
        val owner = Any()
        val r = RetainedArchiveProjection.PickerReservation(owner) { true }
        fun left(age:Long, reserve:Long, pressure:Boolean=false) =
            r.remainingMs(owner,10000+age,10000,10000,reserve,1f,pressure)
        assertEquals(1000L,left(2000,12000))
        assertEquals(0L,left(2000,6000))
        assertEquals(0L,left(3000,17000))
        assertEquals(0L,left(2000,17000,true))
    }

    @Test fun removalsCannotMaskSlowNewFeeds() {
        fun row(action:String, installed:Boolean=false, slow:Boolean=false)=JSONObject()
            .put("operation",action).put("installedProjectionVerified",installed)
            .put("verdict",if(slow)"SLOW" else "WITHIN_INTERNAL_LIMIT")
        val rows=JSONArray().put(row("REMOVE")).put(row("ADD",true))
            .put(row("REPLACE",slow=true)).put(row("ADD",slow=true))
        assertEquals("new/replace 0/2 · installed 1/1 · remove 1/1",A401EditEvidence.operationSummary(rows))
    }
}
