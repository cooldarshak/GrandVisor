package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MapLabelCacheTest {
    @Test fun lapChangesAndStopRingsDoNotDoubleChargeLabelBytes() {
        val cache=MapLabelCache<Any>{70L}
        val normal=cache.acquire("44",LapState.PUSH){Any()}
        assertSame(normal,cache.acquire("44",LapState.COOL_DOWN){error("duplicate raster")})
        assertSame(normal,cache.acquire("44",LapState.PUSH){error("stop ring invalidated label")})
        val dim=cache.acquire("44",LapState.PIT){Any()}
        assertSame(dim,cache.acquire("44",LapState.KNOCKED_OUT){error("duplicate dim label")})
        val other=cache.acquire("1",LapState.PUSH){Any()}
        assertNotSame(normal,dim)
        assertNotSame(other,normal)
        assertEquals(210L,cache.bytes)
        cache.release("44",LapState.COOL_DOWN,normal)
        cache.release("44",LapState.PIT,dim)
        cache.release("44",LapState.PUSH,normal)
        assertEquals(210L,cache.bytes)
        cache.release("44",LapState.PUSH,normal)
        cache.release("44",LapState.KNOCKED_OUT,dim)
        cache.release("1",LapState.PUSH,other)
        assertEquals(0L,cache.bytes)
        val replacement=cache.acquire("44",LapState.PUSH){Any()}
        assertNotSame(normal,replacement)
        assertThrows(IllegalStateException::class.java){cache.release("44",LapState.PUSH,normal)}
        cache.release("44",LapState.PUSH,replacement)
        assertEquals(0L,cache.bytes)
    }

    @Test fun allocationFailureDoesNotPinAnEntry() {
        val cache=MapLabelCache<Any>{19L}
        assertThrows(IllegalStateException::class.java){cache.acquire("16",LapState.PIT){error("failed")}}
        assertEquals(0L,cache.bytes)
        cache.release("16",LapState.PIT,cache.acquire("16",LapState.PIT){Any()})
        assertEquals(0L,cache.bytes)
    }
}
