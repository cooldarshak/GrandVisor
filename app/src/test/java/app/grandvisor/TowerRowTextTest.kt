package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TowerRowTextTest {
    @Test fun unchangedVisibleCopyRetainsExactPreparedTextAndChangedFieldsRebuild() {
        val cache=TowerVisibleTextCache()
        val state=CardState(1,listOf(null,null,null),listOf(null,null,null),100L,null,null,false)
        cache.beginFrame()
        val first=cache.prepare("1","VER",state,201,7,Settings.KMH,null)
        org.junit.Assert.assertSame(first,cache.prepare("1","VER",state.copy(),201,7,Settings.KMH,null))
        val changed=state.copy(positionChange=2)
        org.junit.Assert.assertNotSame(first,cache.prepare("1","VER",changed,201,7,Settings.KMH,null))
        cache.endFrame()
    }

    @Test fun visiblePreparationReusesOnlyEqualTextAndEvictsOffscreenRows() {
        val cache = TowerVisibleTextCache(maxRows = 2)
        val state = CardState(1, listOf(null, null, null), listOf(null, null, null),
            100L, null, null, false)
        cache.beginFrame()
        val original = cache.prepare("1", "VER", state, 200, 8, Settings.KMH, null)
        cache.endFrame()
        cache.beginFrame()
        org.junit.Assert.assertSame(original, cache.prepare("1", "VER", state.copy(runningMs = 500L), 200, 8, Settings.KMH, null))
        val changed = cache.prepare("1", "VER", state, 201, 7, Settings.KMH, null)
        assertEquals(TowerRowText.prepare("VER", state, 201, 7, Settings.KMH), changed)
        org.junit.Assert.assertNotSame(original, changed)
        val sectors = listOf(SectorCell("28.123", Pace.GREEN), null, null)
        val sectorChanged = cache.prepare("1", "VER", state, 201, 7, Settings.KMH, sectors)
        assertEquals(TowerRowText.prepare("VER", state, 201, 7, Settings.KMH, sectors), sectorChanged)
        cache.endFrame()
        cache.beginFrame()
        cache.prepare("2", "LEC", state, 190, 7, Settings.KMH, null)
        cache.endFrame()
        cache.beginFrame()
        val reentered = cache.prepare("1", "VER", state, 201, 7, Settings.KMH, sectors)
        org.junit.Assert.assertNotSame(sectorChanged, reentered)
        assertEquals(sectorChanged, reentered)
    }


    @Test fun publishesTheSameRowWhenRawTimingChangesToTheSameVisibleText() {
        val state = CardState(position = 1, sectors = emptyList(), lapSectors = emptyList(),
            runningMs = null, lastLap = null, gap = null, inPit = false)
        val cache = TowerVisibleTextCache()
        cache.beginFrame()
        val first = cache.prepare("1", "VER", state, 200, 8, Settings.KMH, null)
        cache.endFrame()
        cache.beginFrame()
        val visuallyEqual = cache.prepare("1", "VER", state.copy(ahead = "–"), 200, 8, Settings.KMH, null)
        org.junit.Assert.assertSame(first, visuallyEqual)
        val changed = cache.prepare("1", "VER", state.copy(ahead = "+0.348"), 200, 8, Settings.KMH, null)
        org.junit.Assert.assertNotSame(first, changed)
        assertEquals("+0.348", changed.interval)
    }

    @Test fun preparesStableVisualAndAccessibilityTextWithoutChangingSpeedUnits() {
        val state = CardState(position = 1, sectors = listOf(null, null, null),
            lapSectors = listOf(null, null, null), runningMs = null, lastLap = null,
            gap = null, inPit = true)
        val first = TowerRowText.prepare("VER", state, 200, 8, Settings.KMH)
        val second = TowerRowText.prepare("VER", state, 200, 8, Settings.KMH)
        assertEquals(first, second)
        assertEquals("PIT", first.lastLap)
        assertEquals("200", first.speed)
        assertEquals("8", first.gearText)
        // The same visible speed/gear values must not force high-rate TalkBack updates.
        val accessible = TowerAccessibilitySummary.prepare("VER", state, null)
        assertTrue(accessible.contains("Position 1, VER"))
        assertTrue(accessible.contains("In pit"))
        assertTrue(!accessible.contains("200"))
    }
    @Test fun qualifyingAndPracticeKeepLastLapWhilePitStatusRemainsAvailable(){
        val state=CardState(1,listOf(null,null,null),listOf(null,null,null),null,
            SectorCell("1:24.544",Pace.GREEN),null,true)
        assertEquals("PIT",TowerRowText.prepare("VER",state,0,0,Settings.KMH).lastLap)
        assertEquals("1:24.544",TowerRowText.prepare("VER",state,0,0,Settings.KMH,showPitInLast=false).lastLap)
        assertEquals("–",TowerRowText.prepare("VER",state.copy(lastLap=null),0,0,Settings.KMH,showPitInLast=false).lastLap)
        val cache=TowerVisibleTextCache(showPitInLast=false)
        cache.beginFrame()
        assertEquals("1:24.544",cache.prepare("1","VER",state,0,0,Settings.KMH,null).lastLap)
        cache.endFrame()
        assertTrue(TowerAccessibilitySummary.prepare("VER",state,null).contains("In pit"))
    }
    @Test fun nonRaceDoesNotShowRaceGainsOrImplausibleLastLap(){
        val state=CardState(3,emptyList(),emptyList(),null,SectorCell("7:20.210",Pace.YELLOW),null,false,
            bestLap=SectorCell("1:24.980",Pace.GREEN),positionChange=2)
        val qualifying=TowerRowText.prepare("LEC",state,0,0,Settings.KMH,showPitInLast=false)
        assertEquals("–",qualifying.lastLap)
        assertEquals("1:24.980",qualifying.bestLap)
        assertEquals(null,qualifying.positionChange)
        val race=TowerRowText.prepare("LEC",state,0,0,Settings.KMH)
        assertEquals("7:20.210",race.lastLap)
        assertEquals(2,race.positionChange)
        assertTrue(TowerTimedLapPolicy.plausible(SectorCell("1:24.980",Pace.GREEN)))
        assertTrue(TowerTimedLapPolicy.plausible(SectorCell("84.980",Pace.GREEN)))
        assertTrue(!TowerTimedLapPolicy.plausible(SectorCell("7:20.210",Pace.YELLOW)))
        assertTrue(!TowerTimedLapPolicy.plausible(SectorCell("1:99.000",Pace.YELLOW)))
    }
}
