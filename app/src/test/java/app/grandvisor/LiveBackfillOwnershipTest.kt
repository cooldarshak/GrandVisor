package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class LiveBackfillOwnershipTest {
    @Test fun appendKeepsPublishedPrefixAndReusesSpareBacking() {
        val earlier = TrackBuilder()
        for (i in 0 until 1000) earlier.add(i * 100L, i.toFloat(), 0f)
        val live = TrackBuilder()
        live.add(100_000L, 1000f, 0f)
        val first = live.build(earlier)
        live.add(100_100L, 1001f, 0f)
        val second = live.build(earlier)
        live.add(100_200L, 1002f, 0f)
        val third = live.build(earlier)
        assertEquals(1001, first.n)
        assertEquals(1002, second.n)
        assertEquals(1003, third.n)
        assertSame(second.timeline.array, third.timeline.array)
        assertEquals(1000f, first.at(100_000L)!!.first, 0f)
        assertNull(first.at(100_100L))
        assertEquals(1002f, third.at(100_200L)!!.first, 0f)
    }

    @Test fun requestedNativeRollingRetainsExactFallbackAndOldPublication() {
        val earlier=TrackBuilder(true)
        for(i in 0 until 2050)earlier.add(i*100L,i.toFloat(),-i.toFloat())
        val live=TrackBuilder(true)
        live.add(204_900L,99.25f,-2f)
        val first=live.build(earlier)
        assertEquals(2050,first.n)
        assertEquals(99.25f,first.at(204_900L)!!.first,0f)
        live.add(205_000L,100.25f,-3f)
        val second=live.build(earlier)
        assertEquals(2051,second.n)
        assertNull(first.at(205_000L))
        assertEquals(100.25f,second.at(205_000L)!!.first,0f)
        live.forceJvm()
        assertEquals(100.25f,live.build(earlier,false).at(205_000L)!!.first,0f)
    }

    @Test fun nativeRequestedSpeedFallbackPreservesAsynchronousGearAndOldPrefix(){
        val builder=SpeedBuilder(true)
        builder.add(100L,200,null)
        builder.add(110L,null,5)
        val first=builder.build()
        builder.add(200L,210,6)
        val next=builder.build()
        assertEquals(200,first.kmhAt(200L))
        assertEquals(5,first.gearAt(200L))
        assertEquals(210,next.kmhAt(200L))
        assertEquals(6,next.gearAt(200L))
        builder.add(150L,999,2)
        assertEquals(210,builder.build(false).kmhAt(200L))
        assertEquals(6,builder.build(false).gearAt(200L))
    }

    @Test fun backfillReplacementDoesNotMutateEarlierPublication() {
        val first = TrackBuilder().apply { add(100, 1f, 2f) }
        val second = TrackBuilder().apply { add(100, 9f, 8f) }
        val live = TrackBuilder().apply { add(200, 3f, 4f) }
        val old = live.build(first)
        val next = live.build(second)
        assertEquals(1f, old.at(100)!!.first, 0f)
        assertEquals(9f, next.at(100)!!.first, 0f)
        assertEquals(3f, next.at(200)!!.first, 0f)
        assertNotSame(old.timeline.array, next.timeline.array)
    }
}
