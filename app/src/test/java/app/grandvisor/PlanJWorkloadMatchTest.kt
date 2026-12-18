package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanJWorkloadMatchTest {
    private val original="FEATURED|TRACK|true|1.0|1.0|false|audio=en|captions=false|softwareDrm=false|quality=P1080|map=1127.9194,0.13183594,788.7739,405.65616|tower=1740.6941,0.0,575.3059,1080.0|1000010453:1025:P1080:0.0,150.79169,1383.8518,778.4166:5.0:true|1000010453:1008:P480:1383.8518,238.9143,356.8423,200.72379:2.0:false|1000010453:1011:P540:1383.8518,439.6381,356.8423,200.72379:3.0:false|1000010453:1009:P540:1383.8518,640.3619,356.8423,200.72379:4.0:false"
    @Test fun real1048CounterDriftAndRestartAreEquivalent(){
        for(z in listOf(1,6,7))assertNull(PlanJWorkloadMatch.layoutDifference(original,original.replace(":5.0:true",":$z.0:true")))
        assertNull(PlanJWorkloadMatch.layoutDifference(original,original.replace("1127.9194","1128.0")))
        assertNotNull(PlanJWorkloadMatch.layoutDifference(original,original.replace("1127.9194","1130.0")))
        assertNotNull(PlanJWorkloadMatch.layoutDifference(original,original.replace(":P480:",":P540:")))
        assertNotNull(PlanJWorkloadMatch.layoutDifference(original,original.replace("1008:P480","1007:P480")))
        assertNotNull(PlanJWorkloadMatch.layoutDifference(original,original.replace("audio=en","audio=de")))
    }
    @Test fun overlappingOrderAndActualGeometryStillMatter(){
        val overlapped=original.replace("1383.8518,238.9143,356.8423","1300.0,238.9143,356.8423")
        assertNull(PlanJWorkloadMatch.layoutDifference(overlapped,overlapped.replace(":5.0:true",":7.0:true")))
        assertEquals("overlapping feed stacking order",PlanJWorkloadMatch.layoutDifference(overlapped,overlapped.replace(":5.0:true",":1.0:true")))
        assertNotNull(PlanJWorkloadMatch.layoutDifference(original,overlapped))
        assertEquals("environment display",PlanJWorkloadMatch.environmentDifference("display=0:2316x1080 brightness=82","display=0:1080x2316 brightness=82"))
        assertEquals("environment brightness",PlanJWorkloadMatch.environmentDifference("display=0:2316x1080 brightness=82","display=0:2316x1080 brightness=85"))
        assertNull(PlanJWorkloadMatch.environmentDifference("display=0:2316x1080 brightness=82","display=0:2316x1080 brightness=82"))
    }
    @Test fun routeComparisonToleratesOnlyGeometryNoise(){
        val route="J-MOB-00 actual= reason=none mapGeometry=1.0,2.0,3.0,4.0 towerGeometry=5.0,6.0,7.0,8.0 rustRequested=true|format=video/hevc:1920x2176:-1.0|decoders=1"
        assertTrue(PlanJWorkloadMatch.routeMatches(route,route.replace("1.0,2.0","1.5,2.0")))
        assertFalse(PlanJWorkloadMatch.routeMatches(route,route.replace("1920x2176","1920x1080")))
        assertFalse(PlanJWorkloadMatch.routeMatches(route,route.replace("1.0,2.0","3.0,2.0")))
    }
    @Test fun adaptiveBrightnessAndSavedQualityRecovery(){
        val a="display=0:2316x1080 brightness=82 autoBrightness=1 volume=0 plugged=0"
        val b=a.replace("brightness=82","brightness=95")
        assertNull(PlanJWorkloadMatch.collectionEnvironmentDifference(a,b))
        assertNotNull(PlanJWorkloadMatch.collectionEnvironmentDifference(a.replace("autoBrightness=1","autoBrightness=0"),b))
        assertNotNull(PlanJWorkloadMatch.collectionEnvironmentDifference(a,b.replace("volume=0","volume=1")))
        val desired=PlanJWorkloadMatch.savedQualitiesForSameLayout(original,original.replace(":P480:",":P540:"))
        assertEquals(VideoQuality.P480,desired?.get("1000010453:1008"))
        assertNull(PlanJWorkloadMatch.savedQualitiesForSameLayout(original,original.replace("1127.9194","1130.0")))
        assertNull(PlanJWorkloadMatch.savedQualitiesForSameLayout(original,original.replace("1008:P480","1007:P480")))
    }
    @Test fun preparedWindowCannotStartEarlyOrReuseStaleRelease(){
        val gate=PlanJPreparedWindowGate()
        assertFalse(gate.release())
        assertFalse(gate.released())
        gate.arm()
        assertTrue(gate.ready())
        assertFalse(gate.released())
        assertTrue(gate.release())
        assertTrue(gate.released())
        assertFalse(gate.ready())
        assertFalse(gate.release())
        gate.clear()
        assertFalse(gate.released())
        assertFalse(gate.release())
        gate.arm()
        assertTrue(gate.ready())
        gate.clear()
        assertFalse(gate.release())
    }
    @Test fun logProofCannotReadPastSealedPrefix(){
        val raw="record1\nrecord2\n".toByteArray()
        assertEquals("record1\n",PlanJBenchmarkSafety.prefixStream(raw.inputStream(),8L).use{it.readBytes().decodeToString()})
    }
}
