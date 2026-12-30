package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TowerRegionVisualKeysTest {
    private val driver = DriverInfo("44", "HAM", 0xFF00CCFF.toInt())
    private val state = CardState(
        position = 3,
        sectors = listOf(
            SectorCell("", Pace.NONE, listOf(2049, 0, 0)),
            SectorCell("28.035", Pace.GREEN, listOf(2048, 2049, 0)),
            null,
        ), lapSectors = emptyList(), runningMs = null,
        lastLap = SectorCell("1:23.900", Pace.GREEN),
        gap = "+1.500", inPit = false, toLeader = "+1.500",
        ahead = "+0.670", bestLap = SectorCell("1:22.100", Pace.PURPLE)
    )
    private val tyre = Tyre("SOFT", 4)
    @Test fun drawOnlyTelemetryPreservesCommandOrderAndInvalidatesStyleChanges() {
        val original = TowerRowText.prepare(driver.tla, state, 200, 4, Settings.KMH)
        for (split in listOf(false, true)) {
            val rows = TowerRowCommands(split)
            fun keys(text: TowerRowText = original, tyre: Tyre = this.tyre, selected: Boolean = false,
                     scale: Float = 1f, card: CardState = state) =
                rows.keys(driver, card, text, tyre, selected, 2f, scale)
            val initial = keys()
            assertSame(initial, keys(card = state.copy(runningMs = 500)))
            val speed = keys(original.copy(speed = "210", gearText = "5"))
            if (split) {
                for (i in initial.indices) if (i != 2) assertSame(initial[i], speed[i])
                assertSame(speed, keys(original.copy(speed = "210", gearText = "5")))
            }
            assertEquals(listOf(if (split) 2 else 0), initial.indices.filter { initial[it] != speed[it] })
            assertArrayEquals(initial, keys())
            val pit = keys(card = state.copy(inPit = true))
            assertFalse(initial.contentEquals(pit))
            assertFalse(initial.contentEquals(keys(selected = true)))
            assertFalse(initial.contentEquals(keys(scale = 1.5f)))
            assertFalse(initial.contentEquals(keys(tyre = Tyre("HARD", 2))))
            assertFalse(initial.contentEquals(keys(original.copy(sectors = emptyList()))))
        }
    }

    @Test fun unchangedWorkerSectorsAreReusedWithoutMutatingPreviousLapText() {
        val current = state.sectors
        val previous = current.toMutableList().also { it[0] = it[0]!!.copy(previousTime = "31.1") }
        val currentKey = TowerRegionVisualKeys.Sector(current, 2f, 1f)
        val previousKey = TowerRegionVisualKeys.Sector(previous, 2f, 1f)
        assertSame(current, currentKey.cells)
        assertSame(previous, previousKey.cells)
        assertEquals(currentKey, previousKey)
        val asset = Any()
        assertSame(asset, hashMapOf(currentKey to asset)[previousKey])
        assertNotEquals(currentKey, TowerRegionVisualKeys.Sector(previous, 2f, 1.2f))
        assertEquals("31.1", previous[0]?.previousTime)
    }

    @Test fun timingTowerStripeFollowsDisplaySlot() {
        assertEquals(androidx.compose.ui.graphics.Color(0xFF202020), towerStripeColor(0))
        assertEquals(androidx.compose.ui.graphics.Color.Black, towerStripeColor(1))
        assertEquals(towerStripeColor(0), towerStripeColor(20))
        assertEquals(towerStripeColor(1), towerStripeColor(21))
    }

    @Test fun retainedTowerReusesExactRowAndInvalidatesTelemetryPositionAndEvictedCells() {
        val cache=TowerSpriteCache(androidx.compose.ui.unit.Density(1f),androidx.compose.ui.unit.LayoutDirection.Ltr,true)
        fun frame(speed:Int,top:Int=0,who:String="44"):List<OverlaySpritePlacement> {
            val out=mutableListOf<OverlaySpritePlacement>()
            cache.beginFrame()
            cache.append(out,361,30,top,driver,who,state,tyre,speed,4,Settings.KMH,false,null)
            cache.endFrame()
            return out
        }
        val stable=frame(240)
        val repeat=frame(240)
        assertEquals(5,stable.size)
        stable.indices.forEach { assertSame(stable[it],repeat[it]) }
        val changed=frame(241)
        assertNotSame(stable[1].asset,changed[1].asset)
        for (i in listOf(0,2,3,4)) assertSame(stable[i].asset,changed[i].asset)
        val moved=frame(241,88)
        assertTrue(moved.all { it.y==88f })
        val repeated=frame(241,88)
        for (i in moved.indices) {
            assertSame(changed[i].asset,moved[i].asset)
            assertSame(moved[i],repeated[i])
            assertEquals(changed[i].clip?.copy(top=88f,bottom=118f),moved[i].clip)
        }
        // Exercise >128 distinct *rendered* speeds. MPH conversion would
        // coalesce these inputs and never reach this cache's capacity.
        for (speed in 300..450) frame(speed,22,"1")
        val hot=frame(451,22,"1")
        val unchanged=frame(451,22,"1")
        hot.indices.forEach { assertSame(hot[it],unchanged[it]) }
        val afterEviction=frame(241,88)
        assertNotSame(moved[1].asset,afterEviction[1].asset)
        assertEquals(5,afterEviction.size)
    }

    @Test fun towerReusesVisualKeysOnlyForTheSamePreparedTextAndStyle() {
        val cache = TowerSpriteCache(androidx.compose.ui.unit.Density(1f),androidx.compose.ui.unit.LayoutDirection.Ltr,false)
        val active = PlanA2ActivationEvidence.begin()
        fun append(state: CardState, tyre: Tyre?, highlight: Boolean = false, top: Int = 0) =
            mutableListOf<OverlaySpritePlacement>().also {
                cache.beginFrame()
                cache.append(it,361,30,top,driver,"44",state,tyre,240,4,Settings.KMH,highlight,null)
                cache.endFrame()
            }
        try {
            val initial = append(state,tyre)
            val moved = append(state.copy(runningMs=5000),tyre,top=88)
            assertTrue(initial.indices.all { initial[it].asset === moved[it].asset })
            val changedTyre = append(state,Tyre("MEDIUM",5))
            assertNotSame(initial.last().asset,changedTyre.last().asset)
            val highlighted = append(state,Tyre("MEDIUM",5),highlight=true)
            assertNotSame(changedTyre.first().asset,highlighted.first().asset)
            val pace = state.copy(bestLap=state.bestLap?.copy(pace=Pace.GREEN))
            val changedPace = append(pace,Tyre("MEDIUM",5),highlight=true)
            assertNotSame(highlighted.first().asset,changedPace.first().asset)
            assertEquals(1L, active.metrics.get(PlanA2ActivationEvidence.Metric.TOWER_VISUAL_KEYS_REUSED.ordinal))
            assertEquals(4L, active.metrics.get(PlanA2ActivationEvidence.Metric.TOWER_VISUAL_KEYS_BUILT.ordinal))
        } finally { PlanA2ActivationEvidence.end(active) }
    }

    private fun keys(
        state: CardState = this.state, tyre: Tyre? = this.tyre,
        speed: Int = 267, gear: Int = 7, highlighted: Boolean = false
    ): TowerRegionVisualKeys = towerRegionVisualKeys(
        driver, state,
        TowerRowText.prepare(driver.tla, state, speed, gear, Settings.KMH),
        tyre, highlighted, 2f, 1f
    )
    @Test fun retainedLocalAndReceiverTowerKeepTelemetryIndependentWithoutChangingBakedCapture() {
        for (tv in listOf(false, true)) for (offscreen in listOf(false, true)) {
            assertEquals(tv || offscreen, retainTowerFieldCommands(tv, offscreen, false, false))
            assertFalse(retainTowerFieldCommands(tv, offscreen, true, false))
            assertFalse(retainTowerFieldCommands(tv, offscreen, false, true))
        }
        val original = keys().commandGroups()
        val telemetry = keys(speed = 265, gear = 6).commandGroups()
        val selected = keys(highlighted = true).commandGroups()
        val lap = keys(state = state.copy(ahead = "+5.790")).commandGroups()
        val tyre = keys(tyre = Tyre("MEDIUM", 66)).commandGroups()
        for ((update, slot) in listOf(telemetry to 2, selected to 0, lap to 3, tyre to 5))
            assertEquals(listOf(slot), original.indices.filter { original[it] != update[it] })
    }

    @Test fun retainedCommandExperimentLimitsSpeedAndGearToTelemetry() {
        val original = keys().commandGroups()
        val telemetry = keys(speed = 271, gear = 8).commandGroups()
        assertEquals(listOf(2), original.indices.filter { original[it] != telemetry[it] })
        val selected = keys(highlighted = true).commandGroups()
        assertEquals(listOf(0), original.indices.filter { original[it] != selected[it] })
    }

    @Test fun speedAndGearChangesInvalidateOnlyTheBaseRegion() {
        val original = keys()
        val later = keys(speed = 271, gear = 8)
        assertNotEquals(original.base, later.base)
        assertEquals(original.sectors, later.sectors)
        assertEquals(original.tyre, later.tyre)
    }
    @Test fun miniSectorAndSectorColourChangesInvalidateOnlyTheSectorRegion() {
        val original = keys()
        val updated = keys(state.copy(sectors = listOf(
            SectorCell("", Pace.NONE, listOf(2049, 2048, 2048)),
            state.sectors[1], null
        )))
        assertEquals(original.base, updated.base)
        assertNotEquals(original.sectors, updated.sectors)
        assertEquals(original.tyre, updated.tyre)
    }
    @Test fun previousSectorTimeOnlyDoesNotInvalidateAnyVisibleRegion() {
        val original = keys()
        val later = keys(state.copy(sectors = state.sectors.map { it?.copy(previousTime = "27.100") }))
        assertEquals(original, later)
        val changed = keys(state.copy(sectors = state.sectors.map { it?.copy(time = "27.100") }))
        assertNotEquals(original.sectors, changed.sectors)
    }
    @Test fun tyreAgeAndCompoundDoNotReRecordOtherColumns() {
        val original = keys()
        val later = keys(tyre = Tyre("MEDIUM", 5))
        assertEquals(original.base, later.base)
        assertEquals(original.sectors, later.sectors)
        assertNotEquals(original.tyre, later.tyre)
    }
    @Test fun selectionAndPositionChangeCannotReuseStaleBaseLayer() {
        val original = keys()
        val selected = keys(highlighted = true)
        assertNotEquals(original.base, selected.base)
        val changedPlace = keys(state.copy(position = 2, positionChange = 1))
        assertNotEquals(original.base, changedPlace.base)
        assertEquals(original.sectors, changedPlace.sectors)
        assertEquals(original.tyre, changedPlace.tyre)
    }
    @Test fun actualRegionKeysRetainEqualSnapshotsWithoutNewIdentityTokens() {
        val first = keys()
        val fresh = keys(state.copy(sectors = state.sectors.toList()),
            tyre = Tyre("SOFT", 4))
        val validity = OverlayRecordingValidity()
        validity.markRecorded(first.base, 600, 45)
        assertFalse(validity.needsRecord(fresh.base, 600, 45))
        validity.markRecorded(first.sectors, 600, 45)
        assertFalse(validity.needsRecord(fresh.sectors, 600, 45))
        validity.markRecorded(first.tyre, 600, 45)
        assertFalse(validity.needsRecord(fresh.tyre, 600, 45))
    }
    @Test fun identicalNewObjectsReuseEveryRegionKey() {
        val first = keys()
        val other = keys(
            state.copy(sectors = state.sectors.toList()),
            tyre = Tyre("SOFT", 4),
        )
        assertEquals(first, other)
    }
}
