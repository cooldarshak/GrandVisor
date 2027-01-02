package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class A13SelectionCoverageTest {
    @Test fun missingOwnerAndAmbiguousLanesNeverClaimHits() {
        val held = setOf("a")
        for (labels in listOf(emptyList(), listOf(null), listOf("a","a"))) {
            assertFalse(A13SelectionCoverage.capture(labels,held to held).known)
        }
        assertFalse(A13SelectionCoverage.capture(listOf("a"),null).known)
    }

    @Test fun currentAndSuccessorAreIndependentAndMatchOriginalOrder() {
        val result=A13SelectionCoverage.capture(listOf("b","a","c"),
            setOf("a","c","b") to setOf("a","b","d"))
        assertEquals(7,result.currentMask)
        assertEquals(3,result.nextMask)
        assertTrue(result.allCurrent)
        assertFalse(result.allUpcoming)
    }

    @Test fun onlyUnexpiredDemandMovesAheadOfRotatingRoster() {
        val queue=A13Demand()
        val roster=listOf("x","y","z")
        queue.request(setOf("z","y"),10)
        assertEquals(listOf("y","z","x"),queue.order(roster,709) { it })
        assertEquals(roster,queue.order(roster,710) { it })
        queue.request(emptySet(),20)
        assertEquals(roster,queue.order(roster,21) { it })
    }
}
