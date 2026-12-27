package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class StandbyGridTest {
    @Test fun onlyAnActualFillerWithUnchangedIncumbentCropsCanBeUsed() {
        val tiles = List(6) { index -> HevcTizenGridComposer.CellSelection(
            if (index > 3) 1 else 0, if (index > 3) 0 else index, index % 2, index / 2) }
        val main = HevcMixedArchiveAtlasPlan.SourceRect(0,0,1920,1080)
        val first = HevcMixedArchiveAtlasPlan.SourceRect(0,1088,960,540)
        val base = StandbyGrid(1920,1632,listOf("main","driver1"),tiles,setOf(5),listOf(main,first))
        val next = base.copy(labels=base.labels+"driver2",cells=tiles.take(5)+tiles.last().copy(feedIndex=2),
            filler=emptySet(),visible=base.visible+first.copy(x=960))
        assertTrue(base.admits(next))
        assertFalse(base.admits(next.copy(height=2176)))
        assertFalse(base.admits(next.copy(labels=listOf("main","stale","driver2"))))
        assertFalse(base.admits(next.copy(visible=listOf(main,first.copy(x=1),first))))
        assertFalse(base.admits(next.copy(cells=tiles)))
        assertFalse(base.admits(next.copy(filler=setOf(5))))
        assertFalse(base.copy(filler=emptySet()).admits(next))
    }
}
