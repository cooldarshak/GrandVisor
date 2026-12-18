package app.grandvisor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanVTransportPendingExportsTest {
    @Test fun discoversOldFingerprintEvenWhenCurrentConditionsChange(){
        val old=JSONObject().put("run",7).put("pendingExport","plan-v-transport-7-0.json").put("pendingExportIndex",0)
        val current=JSONObject().put("run",8)
        val found=PlanVTransportPendingExports.find(mapOf("checkpoint-old" to old.toString(),"checkpoint-new" to current.toString()),"checkpoint-new",current)
        assertEquals(1,found.size)
        assertEquals("checkpoint-old",found.single().first)
        assertEquals(7L,found.single().second.getLong("run"))
    }
    @Test fun ignoresCompletedAndNonCheckpointEntries(){
        val current=JSONObject().put("run",8)
        assertTrue(PlanVTransportPendingExports.find(mapOf("checkpoint-current" to current.toString(),"other" to "{}"),"checkpoint-current",current).isEmpty())
    }
}
