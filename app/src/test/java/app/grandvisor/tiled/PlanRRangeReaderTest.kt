package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class PlanRRangeReaderTest {
    @Test fun exactRangeRequiresValidBoundsAndStrongIdentity(){
        assertEquals(PlanRRangeReader.Extent(0,65535,262144),PlanRRangeReader.extent("bytes 0-65535/262144"))
        for(value in listOf("bytes 0-65535/*","bytes 2-1/3","bytes 0-4/4","bytes 0-4/0","bytes -1-4/5","bytes 0-999999999999999999999/5","bytes 0-1/3, bytes 2-2/3"))
            assertNull(value,PlanRRangeReader.extent(value))
        assertEquals("\"exact\"",PlanRRangeReader.strongTag("\"exact\""))
        for(tag in listOf("W/\"exact\"","*","exact","\"space here\"","\"nested\"quote\""))
            assertNull(tag,PlanRRangeReader.strongTag(tag))
    }
}
