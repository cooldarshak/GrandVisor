package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanROverlayEvidenceTest {
    @Test fun liteRetainsExactCountsFreshnessAndLargestGapButOmitsOptionalHistogram(){
        val window=PlanROverlayEvidence.Window(0,0,detailed=false)
        val id=Any()
        val entry=checkNotNull(window.entry(id,"map"))
        assertSame(entry,window.entry(id,"map"))
        window.record(entry,1_000,20,18,100,10)
        window.record(entry,1_000,20,1,100,20)
        window.record(entry,2_000,20,19,120,30)
        val row=window.finish(100).getJSONArray("owners").getJSONObject(0)
        assertEquals(3L,row.getLong("samples"))
        assertEquals(60L,row.getLong("entities"))
        assertEquals(38L,row.getLong("changedEntities"))
        assertEquals(2L,row.getLong("freshMediaSamples"))
        assertEquals(20L,row.getLong("maxFreshGapMs"))
        assertTrue(row.isNull("bins"))
        assertTrue(row.isNull("p95BucketUpperUs"))
        assertNull(window.entry(Any(),"late"))
        window.record(entry,3_000,1,1,130,40) // sealed
        assertEquals(3L,entry.samples)
    }

    @Test fun fullRetainsHistogramAndSeparatesProbeOwners(){
        val window=PlanROverlayEvidence.Window(0,0)
        val a=checkNotNull(window.entry(Any(),"tower"))
        val b=checkNotNull(window.entry(Any(),"tower"))
        window.record(a,100_000L,1,1,null,1)
        window.record(b,8_000_000L,1,1,null,2)
        val rows=window.finish(100).getJSONArray("owners")
        assertEquals(2,rows.length())
        assertEquals(250L,rows.getJSONObject(0).getLong("p95BucketUpperUs"))
        assertEquals(16000L,rows.getJSONObject(1).getLong("p95BucketUpperUs"))
    }
}
