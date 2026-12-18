package app.grandvisor.cast
import org.junit.Assert.*
import org.junit.Test
class PreparedCastClockTest{
    @Test fun exactExclusiveExtent(){
        assertFalse(PreparedCastClock.covers(2_000_000,5_000_000,1999,10000))
        assertTrue(PreparedCastClock.covers(2_000_000,5_000_000,2000,10000))
        assertTrue(PreparedCastClock.covers(2_000_000,5_000_000,4999,10000))
        assertFalse(PreparedCastClock.covers(2_000_000,5_000_000,5000,10000))
        assertFalse(PreparedCastClock.covers(0,Long.MAX_VALUE,Long.MAX_VALUE,0))
        assertFalse(PreparedCastClock.covers(0,10_000_000,9000,9000))
    }
}
