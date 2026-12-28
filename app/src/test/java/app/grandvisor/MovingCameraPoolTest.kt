package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class MovingCameraPoolTest {
    private val phone = MovingCameraPool.Output(MovingCameraPool.Route.PHONE,false,false,false)
    private val owner = Any()
    private val pool = MovingCameraPool()

    @Test fun growsOnlyAfterMeasuredMotionAndBacksOffOnDrops() {
        var t = 0L
        fun sample(count: Int, drops: Int = 0) =
            pool.sample(t,owner,1,phone,count,true,false,owner,(t/20).toInt(),drops,9).also { t += 250L }
        repeat(28) { sample(0) }
        assertEquals(1,pool.target)
        repeat(180) { sample(pool.target) }
        assertEquals(9,pool.target)
        assertEquals(9,pool.capacity(1,23,30000,true,false,0))
        assertEquals(4,pool.capacity(6,18,30000,true,false,0))
        assertTrue(sample(9,1))
        assertEquals(4,pool.target)
        repeat(40) { sample(4,1) }
        assertEquals(4,pool.target)
        assertEquals(0,pool.capacity(1,9,1000,true,false,0))
        assertEquals(0,pool.capacity(1,9,30000,true,true,0))
        assertEquals(1,pool.capacity(1,9,30000,true,true,3))
    }

    @Test fun separatesRoutesProtectionAndSeeksWithoutBorrowingProof() {
        for (route in MovingCameraPool.Route.entries) for (secure in listOf(true,false)) {
            val output = MovingCameraPool.Output(route,secure,false,route == MovingCameraPool.Route.GRANDVISOR)
            pool.sample(0L,owner,2,output,1,true,false,owner,0,0,9)
            assertEquals(1,pool.target)
            repeat(30) { pool.sample(250L+it*250L,owner,2,output,1,true,false,owner,it+1,0,9) }
            assertEquals(2,pool.target)
            pool.sample(8000L,owner,2,output.copy(live=true),1,true,false,owner,31,0,9)
            assertEquals(1,pool.target)
            pool.proved(6)
            pool.sample(8250L,owner,3,output.copy(live=true),1,true,false,owner,32,0,9)
            assertEquals(1,pool.target)
        }
    }

    @Test fun staleOrFrozenCountersCannotProveHeadroom() {
        repeat(40) { pool.sample(it*250L,owner,1,phone,1,true,false,owner,0,0,9) }
        assertEquals(1,pool.target)
        repeat(16) { pool.sample(it*2000L,owner,1,phone,1,true,false,owner,it,0,9) }
        assertEquals(1,pool.target)
    }

    @Test fun prioritizeWholePairsAndPitApproachesThenKeepAnIdleRotation() {
        val order = MovingCameraPool.priorities(
            listOf(DirectorShot(DirectorView.BATTLE_PAIR,listOf("81","4"),50)),
            listOf(DirectorPitVisit("12",55)),
            listOf(DirectorShot(DirectorView.CLOSE_BATTLES,listOf("16","81"),120),
                DirectorShot(DirectorView.PIT_STOPS,listOf("6"),300),
                DirectorShot(DirectorView.OVERTAKES,listOf("1","3"),6000)),
            DirectorView.entries.toSet(),100)
        assertEquals(listOf("12","81","4","6","16"),order)
        assertEquals(listOf("b","c","a"),A7PreviewPool.rankedChannels(listOf("a","b","c"),
            emptyList(),emptySet(),1) { it })
    }
}
