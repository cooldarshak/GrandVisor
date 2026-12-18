package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

/** Shared vectors replay against the actual authoritative Kotlin reducer.
 * Rust consumes the identical checked-in fixture in its host suite. */
class PlanA2SessionCoreParityTest {
    @Test fun authoritativeSelectionMatchesSharedVectors() {
        val source = checkNotNull(javaClass.getResourceAsStream("/a2-session-core-v1.csv"))
        val coordinator = SelectionTransitionCoordinator<Long,Long>()
        var lastEpoch = 0L
        source.bufferedReader().useLines { lines ->
            lines.filterNot { it.startsWith("#") }.forEach { line ->
                val v=line.split(',')
                fun n(i:Int)=v[i].toLong()
                val effect=when(v[0]) {
                    "begin" -> {
                        lastEpoch=coordinator.begin(n(1).takeUnless{it==0L},n(2))
                        "began"
                    }
                    "accept" -> if(coordinator.accept(n(1))) "accepted" else "ignored"
                    "cancel" -> {
                        val owned=coordinator.isPending(n(1))
                        coordinator.cancel(n(1))
                        if(owned)"cancelled" else "ignored"
                    }
                    "publish" -> {
                        coordinator.publishInstalled(n(1).takeUnless{it==0L})
                        "published"
                    }
                    else -> error("Unknown event $line")
                }
                assertEquals(line,v[3],effect)
                assertEquals(line,n(4),lastEpoch)
                assertEquals(line,n(5),coordinator.installed?:0L)
                assertEquals(line,n(6),coordinator.pending?.epoch?:0L)
                assertEquals(line,n(7),coordinator.pending?.request?:0L)
            }
        }
    }
}
