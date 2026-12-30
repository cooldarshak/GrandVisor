package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class CameraReplayTest {
    @Test fun firstMismatchSurvivesSubsequentResults() {
        val replay = CameraReplay()
        replay.observe(longArrayOf(1,1,0,2,100,1,2,3,1,1,1,1))
        val actual = replay.row.copyOf()
        actual[7] = 123
        actual[11] = 1
        val first = replay.compare(1,0,actual)
        assertEquals(CameraReplay.Difference(1,7,-1,123),first)
        assertNull(replay.compare(2,2,actual))
        assertEquals(first,replay.first)
        replay.observe(longArrayOf(1,2,0,3,100,1,2,3,2,1,1,1))
        assertNull(replay.first)
        assertEquals(-1,replay.compare(1,-1,actual)!!.word)
    }

    @Test fun compareEveryWordWithProductionRust() {
        val exe = System.getenv("GRANDVISOR_CAMERA_REPLAY")
        org.junit.Assume.assumeNotNull(exe)
        val rust = ProcessBuilder(exe).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val out = rust.outputStream.bufferedWriter()
            val input = rust.inputStream.bufferedReader()
            val replay = CameraReplay()
            for (id in 1L..64L) {
                fun send(op: Long, vararg body: Long) {
                    val event = (longArrayOf(op,id,2,id,800_000_000) + body).copyOf(48)
                    out.write(event.joinToString(" "))
                    out.newLine()
                    out.flush()
                    replay.observe(event)
                    val actual = input.readLine().split(" ").map(String::toLong)
                    assertNull("owner=$id op=$op", replay.compare(op,actual.first().toInt(),
                        actual.drop(1).toLongArray()))
                }
                send(1,150_000_000,160_000_000,170_000_000,1,3,id%4,10)
                send(2,4000,id%5,1,id%2)
                fun plan(group: Long) = send(3,group,1000,500*(id%4+1),1100,2000,1,0,
                    id-2,1,10,10,300,0,1,4,1400000,1100,89000,Long.MAX_VALUE)
                plan(1)
                send(4,1,1,0,1,123)
                plan(1)
                send(4,1,1,1,1,123)
                send(4,1,2,0,1,123)
                send(5,1,2,1)
                send(5,1,2,2)
                plan(2)
                send(4,2,3,0,2,Long.MAX_VALUE)
                send(4,2,3,1,3,1)
                send(5,2,3,1)
                send(5,2,3,2)
                send(8,2,3,1100,1)
                send(8,2,3,89000,1)
                if (id%3==0L) send(7) else send(6,500_000_000,600_000_000,3,1,1)
                send(2,0,0,1,0)
            }
            out.close()
            assertEquals(0,rust.waitFor())
        } finally { rust.destroyForcibly() }
    }
}
