package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MapPoseDispatchTest {
    @Test fun nativeAcceptanceCannotRunTheOldSamplerPackerOrProjection() {
        for (sample in listOf(emptyList(),listOf(1,2))) {
            assertSame(sample,dispatchMapPose<List<Int>>({sample},{error("second interpolation")},
                {error("duplicate packet")},{error("duplicate projection")}))
            assertSame(sample,dispatchMapPose<List<Int>>({null},{sample},
                {true},{error("duplicate projection")}))
        }
    }

    @Test fun rejectionRunsOneReferenceAndMissingMotionRunsNeither() {
        val calls=mutableListOf<String>()
        assertNull(dispatchMapPose<Int>({null},{null},{error("missing")},{error("missing")}))
        val result=dispatchMapPose<Int>({calls.add("fused");null},{calls.add("sample");7},
            {calls.add("packet");false},{calls.add("project $it")})
        assertEquals(7,result)
        assertEquals(listOf("fused","sample","packet","project 7"),calls)
    }
}
