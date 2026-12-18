package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlanA31DeviceEvidenceTest {
    @Test fun fieldsIgnoreChildrenAndEmbeddedParentheses() {
        val row="412 (worker ) io) R 1 2 3 4 5 6 7 8 9 10 300 41 82 71 1 2 3 4 700"
        assertEquals(PlanA31DeviceEvidence.Counters(700,341),PlanA31DeviceEvidence.counters(row,412))
        assertNull(PlanA31DeviceEvidence.counters(row,413))
        assertNull(PlanA31DeviceEvidence.counters(row.replace("300","-1"),412))
        assertNull(PlanA31DeviceEvidence.counters(row.replace("300",Long.MAX_VALUE.toString()),412))
        assertNull(PlanA31DeviceEvidence.counters("412 (short) R 1",412))
    }

    @Test fun powerRequiresConsistentDischargeAtAllSamples() {
        fun status(vararg energy:Long,plug:Int=0):String {
            val data=JSONArray()
            for ((i,n) in energy.withIndex()) data.put(JSONObject().put("energyNwh",n)
                .put("deviceEvidence",JSONObject().put("batteryPlugged",if(i==1) plug else 0)))
            return PlanA31DeviceEvidence.powerStatus(data)
        }
        assertEquals("NO_RESOLVABLE_DISCHARGE",status(3,3,3))
        assertEquals("COUNTER_INCREASED",status(5,1,2))
        assertEquals("ENERGY_COUNTER_UNAVAILABLE",status(3,-1,1))
        assertEquals("CHARGING_OR_UNKNOWN",status(3,2,1,plug=1))
        assertEquals("DEVICE_DISCHARGE_NOT_APP_ATTRIBUTION",status(5,5,3))
    }
}
