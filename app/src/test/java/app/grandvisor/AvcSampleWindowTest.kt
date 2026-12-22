package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class AvcSampleWindowTest {
    private fun lane(w: Int, h: Int, offset: Long = 0, count: Int = 25, duplicate: Boolean = false): AvcSampleWindow {
        val window = AvcSampleWindow()
        for (i in 0..count) {
            val slot = when (i) {
                1 -> 2
                2 -> if (duplicate) 2 else 1
                else -> i
            }
            window.sample(offset + slot * 20_000L, i == 0 || i == count, w, h)
        }
        return window
    }

    @Test fun measuresTheObservedCadenceAndMixedResolutionMemoryWithoutGrantingAdmission() {
        val windows = listOf(lane(1920,1080), lane(1280,720), lane(960,540), lane(1280,720))
        val summary = AvcSampleWindow.describe(windows.map { it.recent })
        assertTrue(summary.contains("sync=TIMESTAMPS_ONLY"))
        assertTrue(summary.contains("groupYuvBytes=166320000"))
        assertTrue(windows.all { it.recent.single().reordered })
        windows.first().sample(520000L, false, 640,360)
        assertTrue(windows.first().recent.isEmpty())
    }

    @Test fun noCreditForOffsetMissingOrOversizedWindows() {
        val valid = lane(640,360)
        fun compare(other: AvcSampleWindow) = AvcSampleWindow.describe(listOf(valid.recent,other.recent))
        assertTrue(compare(lane(640,360,1)).startsWith("sync=NO_COMMON_WINDOW"))
        assertTrue(compare(lane(640,360,duplicate=true)).startsWith("sync=UNSUPPORTED_WINDOW"))
        assertNull(lane(640,360,count=241).recent.single().cadenceUs)
        valid.reset()
        assertEquals("sync=INCOMPLETE", compare(valid))
    }
}
