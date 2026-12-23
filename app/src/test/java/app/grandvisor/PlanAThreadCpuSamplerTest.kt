package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanAThreadCpuSamplerTest {
    @Test fun knownHudThreadRolesFitKernelNameAndNeverExportArbitraryNames() {
        val source=PlanAThreadCpuSampler
        for(role in listOf("map","tower","combined","arbitrary-account-name"))
            for(raw in listOf(false,true))assertTrue(source.hudThreadName(role,raw).length<=15)
        for (name in listOf("map", "track", "edge", "pit")) {
            assertEquals(PlanAThreadCpuSampler.Role.HUD_GL_MAP,source.roleFor(source.hudThreadName(name,false)))
            assertEquals(PlanAThreadCpuSampler.Role.HUD_RAW_MAP,source.roleFor(source.hudThreadName("$name-full-raw",true)))
        }
        assertEquals(PlanAThreadCpuSampler.Role.HUD_RAW_TOWER,source.roleFor(source.hudThreadName("tower",true)))
        assertEquals(PlanAThreadCpuSampler.Role.VIDEO_GL,source.roleFor("GrandVisorSingl"))
        assertEquals(PlanAThreadCpuSampler.Role.VIDEO_TEXTURE_LATCH,source.roleFor("PitwallTextureL"))
        assertEquals(PlanAThreadCpuSampler.Role.OTHER,source.roleFor("arbitrary-private-name"))
        val before=PlanAThreadCpuSampler.Snapshot(mapOf(1 to PlanAThreadCpuSampler.ThreadSample(1,2,10,5,PlanAThreadCpuSampler.Role.HUD_GL_MAP)),1,0,0)
        val after=PlanAThreadCpuSampler.Snapshot(mapOf(1 to PlanAThreadCpuSampler.ThreadSample(1,2,40,8,PlanAThreadCpuSampler.Role.HUD_GL_MAP)),1,0,0)
        val row=source.compare(before,after,"NO_FOREGROUND_TRANSITION_OBSERVED")
        val role=row.getJSONArray("roleTotalsMatchedOnly").getJSONObject(0)
        assertEquals("HUD_GL_MAP",role.getString("role"))
        assertEquals(30L,role.getLong("cpuNs"))
        assertEquals("UNKNOWN",row.getString("gpu"))
    }

    @Test fun statParserHandlesSpacesAndParentheses(){
        val fields=(3..22).map { if(it==22) "1234" else "0" }.joinToString(" ")
        assertEquals(1234L,PlanAThreadCpuSampler.startTicks("9 (name ) with spaces) $fields"))
        assertNull(PlanAThreadCpuSampler.startTicks("invalid"))
    }
    @Test fun reusedTidResetAndForegroundUnknownNeverQualify(){
        fun snapshot(start:Long,cpu:Long)=PlanAThreadCpuSampler.Snapshot(mapOf(8 to PlanAThreadCpuSampler.ThreadSample(8,start,cpu,5)),1,0,0)
        val good=PlanAThreadCpuSampler.compare(snapshot(1,10),snapshot(1,20),"NO_FOREGROUND_TRANSITION_OBSERVED")
        assertEquals("COMPLETE_ENDPOINTS",good.getString("status"));assertEquals(10L,good.getJSONArray("threads").getJSONObject(0).getLong("cpuNs"))
        assertEquals("PARTIAL_OR_UNKNOWN",PlanAThreadCpuSampler.compare(snapshot(1,10),snapshot(2,20),"NO_FOREGROUND_TRANSITION_OBSERVED").getString("status"))
        assertEquals("PARTIAL_OR_UNKNOWN",PlanAThreadCpuSampler.compare(snapshot(1,10),snapshot(1,9),"NO_FOREGROUND_TRANSITION_OBSERVED").getString("status"))
        assertEquals("PARTIAL_OR_UNKNOWN",PlanAThreadCpuSampler.compare(snapshot(1,10),snapshot(1,20),"FOREGROUND_UNKNOWN_OR_INACTIVE").getString("status"))
    }
    @Test fun emptyInventoryCannotQualify(){
        val empty=PlanAThreadCpuSampler.Snapshot(emptyMap(),0,0,0)
        assertEquals("PARTIAL_OR_UNKNOWN",PlanAThreadCpuSampler.compare(empty,empty,"NO_FOREGROUND_TRANSITION_OBSERVED").getString("status"))
    }
    @Test fun backgroundRevisionAndSuspendDoNotQualify(){
        val a=PlanAForegroundFence.Edge(true,1,100,100)
        assertEquals("NO_FOREGROUND_TRANSITION_OBSERVED",PlanAForegroundFence.verdict(a,PlanAForegroundFence.Edge(true,1,200,200)))
        assertEquals("LIFECYCLE_CHANGED",PlanAForegroundFence.verdict(a,PlanAForegroundFence.Edge(true,2,200,200)))
        assertEquals("SUSPEND_OBSERVED",PlanAForegroundFence.verdict(a,PlanAForegroundFence.Edge(true,1,300,200)))
        assertEquals("FOREGROUND_UNKNOWN_OR_INACTIVE",PlanAForegroundFence.verdict(a,PlanAForegroundFence.Edge(null,1,200,200)))
    }
}
