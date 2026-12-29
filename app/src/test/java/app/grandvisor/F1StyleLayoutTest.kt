package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class F1StyleLayoutTest {
    @Test fun expandedMapWrapHasOneContinuousPictureWithNoInternalBars() {
        // Match the 1280 x 597 capture and the original 2316 x 1080 surface,
        // then exercise TV, resizable windows, portrait and the receiver origin.
        for ((width,height) in listOf(1280f to 597f,2316f to 1080f,1920f to 1080f,
            3840f to 2160f,853f to 481f,1080f to 2316f)) {
            for (tower in listOf(0f,0.27363f,0.34f)) for (count in listOf(5,6,7,8,9,7,5)) {
                val mode=LayoutMode.F1_MAP_WRAP
                val plan=Layouts.withF1Panels(mode,count+1,width,height,tower>0f,true,tower*width,100f)
                val slots=plan.slots
                val main=slots.first()
                assertEquals(0f,main.y,0.001f)
                assertEquals(Layouts.logoMapOver(main),plan.map)
                assertEquals(slots,Layouts.place(mode,count+1,plan.feeds.w,plan.feeds.h))
                val viewport=plan.feeds.copy(x=13f,y=7f)
                val receiver=Layouts.pairedRail(mode,count+1,count,viewport,true,null)
                assertEquals(slots.map { it.copy(x=it.x+13f,y=it.y+7f) },receiver)
                assertTrue(Layouts.restoredSlotsFit(receiver,viewport,emptyList()))
                val rail=slots.drop(1).takeWhile { it.x >= main.x+main.w-0.01f }
                val row=slots.drop(rail.size+1)
                assertTrue(rail.isNotEmpty() && row.isNotEmpty())
                assertEquals(main.x+main.w,rail.first().x,0.01f)
                assertEquals(main.x,row.first().x,0.01f)
                assertEquals(main.h,row.first().y,0.01f)
                rail.zipWithNext { a,b -> assertEquals(a.y+a.h,b.y,0.01f) }
                row.zipWithNext { a,b -> assertEquals(a.x+a.w,b.x,0.01f) }
                val right=slots.maxOf { it.x+it.w }
                val bottom=slots.maxOf { it.y+it.h }
                val envelope=(right-main.x)*bottom
                val covered=slots.sumOf { (it.w*it.h).toDouble() }
                assertEquals(envelope.toDouble(),covered,envelope*0.00001)
                assertTrue(kotlin.math.abs(right-main.x-plan.feeds.w)<0.01f ||
                    kotlin.math.abs(bottom-plan.feeds.h)<0.01f)
            }
        }
    }

    @Test fun reservedTowerStartupHeightIsClampedAndRoundTripsWithoutInflatingEmptySlots() {
        assertNull(Layouts.reservedTowerHeightShare(100f, 0f, 100f))
        assertNull(Layouts.reservedTowerHeightShare(Float.NaN, 500f, 100f))
        assertNull(Layouts.reservedTowerHeightShare(100f, Float.POSITIVE_INFINITY, 100f))
        assertEquals(0.2f, requireNotNull(Layouts.reservedTowerHeightShare(10f, 500f, 100f)), 0.001f)
        assertEquals(1f, requireNotNull(Layouts.reservedTowerHeightShare(10f, 80f, 100f)), 0.001f)
        assertEquals(1f, requireNotNull(Layouts.reservedTowerHeightShare(900f, 500f, 100f)), 0.001f)
        assertEquals(0f, Layouts.reservedTowerPanel(Area(0f, 0f, 0f, 0f), 0.5f, 100f).h, 0f)
        assertEquals(0.5f, Layouts.reservedTowerPanel(Area(0f, 0f, 100f, 0.5f), 0.5f, 100f).h, 0f)
        val slot = Area(40f, 10f, 180f, 500f)
        val share = requireNotNull(Layouts.reservedTowerHeightShare(25f, slot.h, 100f))
        assertEquals(100f, Layouts.reservedTowerPanel(slot, share, 100f).h, 0.001f)
    }

    @Test fun reservedTowerHeightDoesNotChangeWidthOrFeedAndMapReservations() {
        for (mode in listOf(LayoutMode.TV, LayoutMode.FEATURED, LayoutMode.GRID, LayoutMode.F1_STACK)) {
            for ((w, h) in listOf(1920f to 1080f, 2316f to 1080f, 1080f to 2400f, 1280f to 720f)) {
                val plan = if (mode.isF1Style) Layouts.withF1Panels(mode, 4, w, h, true, true, w * 0.34f, 100f)
                    else Layouts.withCombinedOverlays(mode, 4, w, h, OverlayLayoutMode.DOCKED)
                val shortened = Layouts.reservedTowerPanel(plan.tower, 0.5f, 100f)
                assertEquals(plan.tower.x, shortened.x, 0f)
                assertEquals(plan.tower.y, shortened.y, 0f)
                assertEquals(plan.tower.w, shortened.w, 0f)
                assertTrue(shortened.h <= plan.tower.h)
                assertTrue(shortened.h >= minOf(100f, plan.tower.h))
                assertTrue(plan.slots.none { shortened.overlaps(it) })
                assertFalse(shortened.overlaps(plan.map))
                assertEquals(plan.tower, Layouts.reservedTowerPanel(plan.tower, 1f, 100f))
            }
        }
    }

    @Test fun presetGeometryUsesOnlyRequestedFeedsAndVisiblePanels() {
        for (mode in LayoutMode.entries.filter { it.isF1Style })
            for ((w, h) in listOf(1920f to 1080f, 2316f to 1080f, 1080f to 2400f, 1280f to 720f))
                for (n in 1..8) for (tower in listOf(false, true)) for (map in listOf(false, true)) {
                    val plan = Layouts.withF1Panels(mode, n, w, h, tower, map, w * 0.25f, 100f)
                    assertEquals(n, plan.slots.size)
                    assertTrue("$mode $n $w x $h main not largest", plan.slots.drop(1).all { it.w < plan.slots.first().w })
                    if (!tower) assertEquals(0f, plan.tower.w, 0f)
                    if (!map) assertEquals(0f, plan.map.w, 0f)
                    if (!tower) assertEquals(w * h, plan.feeds.w * plan.feeds.h, 1f)
                    assertTrue(plan.slots.all { s -> s.w > 0f && s.x >= -0.1f && s.y >= -0.1f &&
                        s.x + s.w <= plan.feeds.w + 0.1f && s.y + s.h <= plan.feeds.h + 0.1f })
                    plan.slots.forEachIndexed { i, s ->
                        assertFalse(plan.tower.overlaps(s))
                        if (map && mode.usesMapSlot) assertFalse(plan.map.overlaps(s))
                        assertTrue(plan.slots.drop(i+1).none { Area(s.x,s.y,s.w,s.h).overlaps(it) })
                    }
                }
    }
    @Test fun adaptiveOnboardLayoutsPutTrackOverProgrammeLogoWithoutMovingAnyFeed() {
        for (mode in listOf(LayoutMode.F1_MAP_WRAP, LayoutMode.F1_MAP_COLUMNS)) {
            assertTrue(mode.adaptiveRail)
            assertFalse(mode.usesMapSlot)
            for ((w, h) in listOf(1280f to 597f, 1920f to 1080f, 1080f to 2316f))
                for (tower in listOf(false, true)) for (dedicated in listOf(false, true)) for (n in 1..10) {
                    fun plan(track: Boolean) = Layouts.withF1Panels(mode, n, w, h, tower, track,
                        w * 0.27f, 100f, dedicatedMapAllowed = dedicated)
                    val off = plan(false)
                    val on = plan(true)
                    val main = off.slots.first()
                    assertEquals(Area(0f, 0f, 0f, 0f), off.map)
                    assertEquals(off.copy(map = Layouts.logoMapOver(main)), on)
                    assertTrue(on.map.overlaps(main))
                    assertFalse(on.map.overlaps(on.tower))
                    assertTrue(on.slots.drop(1).none { on.map.overlaps(it) })
                }
        }
        assertTrue(LayoutMode.F1_STACK.usesMapSlot)
        assertTrue(LayoutMode.F1_MAP_GRID.usesMapSlot)
    }

    @Test fun mapLayoutsExpandOnlyAtTheFifthVisibleOnboardAndCollapseAtFour() {
        for ((width,height) in listOf(1280f to 597f,1280f to 720f,1920f to 1080f,1080f to 2316f)) {
            for (count in listOf(1,2,3,4,5,6,7,8,9,5,4)) {
                for (tower in listOf(false,true)) for (map in listOf(false,true)) {
                    fun plan(mode: LayoutMode) = Layouts.withF1Panels(mode,count+1,width,height,tower,map,
                        width * 0.27f,100f)
                    val wrap = plan(LayoutMode.F1_MAP_WRAP)
                    val columns = plan(LayoutMode.F1_MAP_COLUMNS)
                    val side = columns.slots.drop(1)
                    assertEquals(if (count > 4) 2 else 1,side.map { it.x }.distinct().size)
                    val main = wrap.slots.first()
                    val bottom = wrap.slots.drop(1).filter { it.y >= main.y + main.h && it.x < main.x + main.w }
                    if (count <= 4) assertEquals(wrap,columns) else assertTrue(bottom.isNotEmpty())
                    for (layout in listOf(wrap,columns)) {
                        assertEquals(count+1,layout.slots.size)
                        layout.slots.forEachIndexed { i, slot ->
                            assertFalse(layout.tower.overlaps(slot))
                            assertEquals(map && i == 0,layout.map.overlaps(slot))
                            assertTrue(slot.w > 0 && slot.x >= -0.01f && slot.y >= -0.01f)
                            assertTrue(slot.x+slot.w <= layout.feeds.w+0.01f && slot.y+slot.h <= layout.feeds.h+0.01f)
                            assertTrue(layout.slots.drop(i+1).none { Area(slot.x,slot.y,slot.w,slot.h).overlaps(it) })
                        }
                    }
                }
            }
        }
        assertEquals(LayoutMode.FEATURED,Layouts.directorLayout(LayoutMode.FEATURED,4,true))
        assertEquals(LayoutMode.F1_MAP_COLUMNS,Layouts.directorLayout(LayoutMode.FEATURED,5,true))
        assertEquals(LayoutMode.TV,Layouts.directorLayout(LayoutMode.TV,5,false))
        assertEquals(LayoutMode.F1_MAP_WRAP,Layouts.directorLayout(LayoutMode.F1_MAP_WRAP,9,true))
    }

    @Test fun pairedTrackOverlayLeavesTheRailIntactWithAuxiliaryFeeds() {
        val area = Area(5f, 7f, 1344f, 1080f)
        for (mode in listOf(LayoutMode.F1_MAP_WRAP, LayoutMode.F1_MAP_COLUMNS)) {
            for (count in listOf(0, 1, 4, 5, 8, 4)) {
                val total = count + 2 // Programme and an auxiliary feed do not count as onboards.
                val off = Layouts.pairedRail(mode, total, count, area, false, null)
                val on = Layouts.pairedRail(mode, total, count, area, true, null)
                assertEquals(off, on)
                assertEquals(total, on.size)
                assertTrue(Layouts.restoredSlotsFit(on, area, emptyList()))
                assertEquals(count <= 4, on.drop(1).map { it.x }.distinct().size == 1)
            }
        }
    }

    @Test fun fifthOnboardThresholdExcludesProgrammeAuxiliaryFeedsAndFixedReceiverPitMap() {
        val area = Area(5f,7f,1344f,1080f)
        val map = Area(990f,7f,359f,210f)
        for (mode in listOf(LayoutMode.F1_MAP_WRAP,LayoutMode.F1_MAP_COLUMNS)) {
            for (count in listOf(4,5,9,5,4)) {
                val slots = Layouts.pairedRail(mode,count + 2,count,area,true,map)
                assertEquals(count + 2,slots.size)
                assertTrue(Layouts.restoredSlotsFit(slots,area,listOf(map)))
                val side = slots.drop(1)
                assertEquals(count <= 4,side.map { it.x }.distinct().size == 1)
                val main = slots.first()
                val below = side.any { it.y >= main.y + main.h && it.x < main.x + main.w }
                assertEquals(count > 4 && mode == LayoutMode.F1_MAP_WRAP,below)
            }
        }
    }

    @Test fun presetTopologiesRemainDistinctWithEightFeeds() {
        val stack = Layouts.place(LayoutMode.F1_STACK, 8, 1210f, 720f)
        val wrap = Layouts.place(LayoutMode.F1_WRAP_SEVEN, 8, 1210f, 720f)
        val columns = Layouts.place(LayoutMode.F1_DOUBLE_SEVEN, 8, 1210f, 720f)
        assertNotEquals(stack, wrap)
        assertNotEquals(wrap, columns)
        assertNotEquals(stack, columns)
        for (slots in listOf(stack, wrap, columns)) {
            assertTrue(slots.drop(1).all { it.w <= slots.first().w * 0.85f + 0.01f })
        }
    }
    @Test fun disablingEitherTvPanelReclaimsItsSpace() {
        for ((w,h) in listOf(1080f to 2400f, 1920f to 1080f)) {
            val both = Layouts.withCombinedOverlays(LayoutMode.TV, 4, w,h,OverlayLayoutMode.DOCKED)
            val none = Layouts.withCombinedOverlays(LayoutMode.TV, 4, w,h,OverlayLayoutMode.DOCKED,
                towerVisible=false, mapVisible=false)
            assertEquals(w*h,none.feeds.w*none.feeds.h,1f)
            val onlyMap = Layouts.withCombinedOverlays(LayoutMode.TV, 4, w,h,OverlayLayoutMode.DOCKED,
                towerVisible=false)
            val onlyTower = Layouts.withCombinedOverlays(LayoutMode.TV, 4, w,h,OverlayLayoutMode.DOCKED,
                mapVisible=false)
            assertTrue(onlyMap.feeds.w*onlyMap.feeds.h >= both.feeds.w*both.feeds.h)
            assertTrue(onlyTower.feeds.w*onlyTower.feeds.h >= both.feeds.w*both.feeds.h)
            assertEquals(0f,onlyMap.tower.w,0f)
            assertEquals(0f,onlyTower.map.w,0f)
        }
    }
    @Test fun radioDockReservesOnlyOneResponsiveBand() {
        for ((w,h) in listOf(1080f to 2400f, 1920f to 1080f)) {
            val (content,radio) = Layouts.radioDock(w,h,0.25f)
            assertFalse(content.overlaps(radio))
            assertEquals(w*h,content.w*content.h+radio.w*radio.h,1f)
            assertTrue(if(w>h) radio.x==content.w else radio.y==content.h)
        }
    }
    @Test fun radioIndexKeepsEntireHistoryWithoutCopyingIt() {
        val times = listOf(5L, 8L, 8L, 19L, 99L)
        assertEquals(0, RadioUiPolicy.heardCount(times, 0L) { it })
        assertEquals(3, RadioUiPolicy.heardCount(times, 8L) { it })
        assertEquals(5, RadioUiPolicy.heardCount(times, 99L) { it })
        assertEquals(1, RadioUiPolicy.heardCount(times, 5L) { it })
        assertEquals(19L, RadioUiPolicy.nearestEligible(times, 17L, { it }) { it != 8L } ?: -1L)
        assertNull(RadioUiPolicy.nearestEligible(times, 17L, { it }) { false })
        assertEquals(0.25f, RadioUiPolicy.dockShare(Float.NaN), 0f)
        assertEquals(0.42f, RadioUiPolicy.dockShare(1f), 0f)
    }
    @Test fun landscapeDockDoesNotTurnTowerIntoPortraitBand() {
        val (space, radio) = Layouts.radioDock(1920f, 1080f, 0.42f)
        for (mode in LayoutMode.entries.filter { it.isF1Style }) {
            val plan = Layouts.withF1Panels(mode, 8, space.w, space.h, true, true, 300f, 100f, landscape = true)
            assertEquals(0f, plan.tower.y, 0f)
            assertEquals(space.h, plan.tower.h, 0f)
            assertTrue(plan.slots.none { radio.overlaps(it) || plan.tower.overlaps(it) })
            assertFalse(radio.overlaps(plan.tower))
        }
    }
    @Test fun settingsNumericFormatsAcceptValues() {
        assertEquals("12", String.format(java.util.Locale.US, "%.0f", 12f))
        assertEquals("2.5", String.format(java.util.Locale.US, "%.1f", 2.5f))
        assertEquals("+2", String.format(java.util.Locale.US, "%+.0f", 2f))
    }
    @Test fun savedPositionsAreRestoredOnlyWhenTheyFitActiveReservations() {
        val left = Slot(0f, 0f, 800f)
        val right = Slot(1440f, 0f, 400f)
        val radio = Area(1440f, 0f, 480f, 1080f)
        assertTrue(Layouts.savedSlotsFit(listOf(left), 1920f, 1080f, radio, null, null))
        assertFalse(Layouts.savedSlotsFit(listOf(left, right), 1920f, 1080f, radio, null, null))
        assertFalse(Layouts.savedSlotsFit(listOf(Slot(0f, 0f, 2000f)), 1920f, 1080f, null, null, null))
        assertTrue(Layouts.savedSlotsFit(listOf(left, right), 1920f, 1080f, null, null, null))
    }
    @Test fun dedicatedPitMapAndLegacyComposedHostUseCorrectSlots() {
        val pit = Layouts.withF1Panels(LayoutMode.F1_GRID_FOUR, 5, 1920f, 1080f, false, true, 300f, 100f,
            forceMapSlot = true)
        assertEquals(5, pit.slots.size)
        assertTrue(pit.map.w > 0f && pit.slots.none { pit.map.overlaps(it) })
        val host = Layouts.withF1Panels(LayoutMode.F1_MAP_GRID, 1, 1920f, 1080f, false, true, 300f, 100f,
            dedicatedMapAllowed = false)
        assertEquals(1920f, host.slots.single().w, 0.1f)
    }
    @Test fun towerWidthRangePreservesMinimumAndCapsAgainstRemainingWidth() {
        val (space, radio) = Layouts.radioDock(1920f, 1080f, 0.25f)
        val range = Layouts.tvTowerWidthRange(space.w, 100f)
        assertEquals(100f, range.start, 0.01f)
        assertEquals(864f, range.endInclusive, 0.01f)
        assertEquals(1152f, Layouts.tvTowerWidthRange(1920f, 100f).endInclusive, 0.01f)
        val plan = Layouts.withF1Panels(LayoutMode.F1_STACK, 4, space.w, space.h,
            true, true, 1152f, 100f, landscape = true)
        assertEquals(range.endInclusive, plan.tower.w, 0.01f)
        assertEquals(radio.x, plan.tower.x + plan.tower.w, 0.01f)
        assertTrue(plan.slots.none { radio.overlaps(it) || plan.tower.overlaps(it) })
    }
    @Test fun explicitF1MapReservationRemainsReadableAcrossScreenShapes() {
        val screens = listOf(1890f to 1960f, 2208f to 1840f, 1840f to 2208f,
            720f to 1600f, 1080f to 2400f, 1280f to 720f, 1920f to 1080f, 2316f to 1080f)
        for (mode in LayoutMode.entries.filter { it.isF1Style })
            for ((w, h) in screens) for (n in 1..8) {
                val reserved = Layouts.withMap(mode, n, w, h)
                val map = requireNotNull(reserved.map)
                assertEquals(n, reserved.slots.size)
                assertTrue("$mode $n $w x $h map too small", map.w * map.h > w * h * 0.15f)
                assertTrue(minOf(map.w, map.h) >= minOf(w, h) * 0.22f)
                assertTrue(reserved.slots.none { map.overlaps(it) })
                for ((i, slot) in reserved.slots.withIndex()) {
                    assertTrue(slot.w > 0f && slot.x >= -0.5f && slot.y >= -0.5f &&
                        slot.x + slot.w <= w + 0.5f && slot.y + slot.h <= h + 0.5f)
                    assertTrue(reserved.slots.drop(i + 1).none { Area(slot.x, slot.y, slot.w, slot.h).overlaps(it) })
                }
                for (tower in listOf(false, true)) {
                    val pit = Layouts.withF1Panels(mode, n, w, h, tower, true, w * 0.25f, 100f, forceMapSlot = true)
                    assertEquals(n, pit.slots.size)
                    assertEquals(pit.feeds.w * pit.feeds.h * 0.25f, pit.map.w * pit.map.h, 1f)
                    assertTrue(pit.slots.none { pit.map.overlaps(it) || pit.tower.overlaps(it) })
                    assertFalse(pit.map.overlaps(pit.tower))
                }
            }
    }
    @Test fun autoResizeAnchorsMainAndOnboardWithoutMovingReservations() {
        val area = Area(0f, 0f, 1440f, 1080f)
        val tower = Area(1200f, 0f, 240f, 1080f)
        val map = Area(900f, 700f, 300f, 380f)
        for (main in listOf(true, false)) {
            val anchor = Slot(0f, 0f, if (main) 720f else 320f)
            val result = requireNotNull(AdaptiveFeedResize.solve(area, anchor, 5, main, listOf(tower, map), 48f))
            assertEquals(anchor, result.first())
            assertEquals(5, result.size)
            assertTrue(result.none { tower.overlaps(it) || map.overlaps(it) })
            result.forEachIndexed { j, s ->
                assertTrue(s.x >= 0f && s.y >= 0f && s.x + s.w <= 1440.1f && s.y + s.h <= 1080.1f)
                assertTrue(result.drop(j + 1).none { Area(s.x,s.y,s.w,s.h).overlaps(it) })
            }
            val mainIndex = if (main) 0 else 1
            assertTrue(result.indices.filter { it != mainIndex }.all { result[it].w < result[mainIndex].w })
        }
        assertNull(AdaptiveFeedResize.solve(area, Slot(1250f, 0f, 180f), 4, false, listOf(tower), 48f))
    }
    @Test fun trackResizeHitWinsOverOverlappingControlsAndUsesLiveScale() {
        val lock = androidx.compose.ui.geometry.Offset(180f, 80f)
        val move = androidx.compose.ui.geometry.Offset(136f, 80f)
        val resize = androidx.compose.ui.geometry.Offset(180f, 112f)
        assertEquals(TrackControlHit.RESIZE, trackControlHit(
            androidx.compose.ui.geometry.Offset(180f, 98f), lock, move, resize, 44f))
        assertEquals(TrackControlHit.LOCK, trackControlHit(lock, lock, move, resize, 44f))
        assertEquals(TrackControlHit.MOVE, trackControlHit(move, lock, move, resize, 44f))
        assertNull(trackControlHit(androidx.compose.ui.geometry.Offset(20f, 20f), lock, move, resize, 44f))
        assertEquals(androidx.compose.ui.geometry.Offset(298f, 22f),
            mapControlCenter(400f, -30f, 320f, 240f, 44f))
        assertEquals(1.1f, mapHandleScale(15f, 10f, 300f, 200f), 0.0001f)
        assertEquals(0.9f, mapHandleScale(-15f, -10f, 300f, 200f), 0.0001f)
        assertEquals(1f, mapHandleScale(10f, 10f, 0f, 200f), 0f)
        assertEquals(0.5f, mapHandleScale(-1000f, -1000f, 300f, 200f), 0f)
    }

    @Test fun fixedCalloutsAvoidRacingLineOnConcaveMap() {
        val outline = floatArrayOf(80f,60f, 240f,60f, 240f,120f, 160f,120f,
            160f,240f, 80f,240f)
        val packing = CircuitLabels(outline, 340f, 300f, 28f, 12f, 4f)
        packing.beginFrame()
        val labels = (1..22).mapNotNull { packing.place(it.toString(), 120f, 60f) }
        assertEquals(22, labels.size)
        labels.forEach {
            assertTrue(CircuitLabels.clearsTrack(outline, it, 4f))
            assertEquals(120f - packing.diagonalX, it.x + it.w, 0.001f)
        }
        assertTrue(CircuitLabels.clearsTrack(outline, LabelCell(90f, 80f, 28f, 12f), 4f))
        assertFalse(CircuitLabels.clearsTrack(outline, LabelCell(90f, 56f, 28f, 12f), 4f))
    }

    @Test fun radioNewestFirstKeepsReplayCutoff() {
        val clips = listOf(1L, 3L, 8L, 12L, 18L)
        val heard = RadioUiPolicy.heardCount(clips, 12L) { it }
        assertEquals(listOf(12L, 8L, 3L, 1L), List(heard) { clips[RadioUiPolicy.newestIndex(heard, it)] })
        val seek = RadioUiPolicy.heardCount(clips, 3L) { it }
        assertEquals(listOf(3L, 1L), List(seek) { clips[RadioUiPolicy.newestIndex(seek, it)] })
    }
    @Test fun independentSnapResizeNeverPushesNeighbours() {
        val arranger = Arranger(1200f, 720f, 12f, 36f, 48f, true)
        val selected = Box16(0f, 0f, 480f)
        val neighbour = Box16(500f, 0f, 400f)
        val resized = arranger.resizeIndependent(selected, 800f, listOf(neighbour))
        assertTrue(resized.w >= selected.w)
        assertFalse(resized.overlaps(neighbour))
        assertEquals(Box16(500f, 0f, 400f), neighbour)
        assertTrue(arranger.resizeIndependent(selected, 300f, listOf(neighbour)).w < selected.w)
    }
    @Test fun automaticResizeCoversFullSupportedFeedCount() {
        val area = Area(0f, 0f, 1920f, 1080f)
        val tower = Area(1600f, 0f, 320f, 1080f)
        val map = Area(1200f, 780f, 400f, 300f)
        for (count in listOf(2, 4, 8, 9, 12, 16, 24)) for (main in listOf(true, false)) {
            val anchor = Slot(0f, 0f, if (main) 640f else 240f)
            val result = requireNotNull(AdaptiveFeedResize.solve(area, anchor, count, main, listOf(tower, map), 48f))
            assertEquals(anchor, result.first())
            assertEquals(count, result.size)
            assertTrue(result.none { tower.overlaps(it) || map.overlaps(it) })
            assertTrue(result.all { it.w >= 48f && it.x >= -0.01f && it.y >= -0.01f &&
                it.x + it.w <= 1920.01f && it.y + it.h <= 1080.01f })
            result.forEachIndexed { i, slot ->
                assertTrue(result.drop(i + 1).none { Area(slot.x, slot.y, slot.w, slot.h).overlaps(it) })
            }
            val mainIndex = if (main) 0 else 1
            assertTrue(result.indices.filter { it != mainIndex }.all { result[it].w < result[mainIndex].w })
        }
        assertNull(AdaptiveFeedResize.solve(area, Slot(0f, 0f, 100f), 25, true, emptyList(), 48f))
    }

    @Test fun fixedCalloutsIgnoreAnnotationsRatherThanRotateOrDisappear() {
        val outline = floatArrayOf(80f,60f, 240f,60f, 240f,120f, 160f,120f, 160f,240f, 80f,240f)
        val fixed = LabelCell(0f, 0f, 70f, 40f)
        val cells = CircuitLabels(outline, 340f, 300f, 28f, 12f, 4f, listOf(fixed))
        cells.beginFrame()
        cells.block(0f, 260f, 340f, 40f)
        val results = (1..22).mapNotNull { cells.place(it.toString(), 120f, 60f) }
        assertEquals(22, results.size)
        cells.beginFrame()
        cells.block(0f, 0f, 340f, 300f)
        val visible = requireNotNull(cells.place("VER", 120f, 60f))
        assertEquals(results.first(), visible)
        assertEquals(120f - cells.diagonalX, visible.x + visible.w, 0.001f)
        assertEquals(60f - cells.diagonalY, visible.y + visible.h - cells.underlineInset, 0.001f)
    }

    @Test fun restoredFeedGeometryUsesFullCanvasAndActualReservations() {
        val video = Area(0f, 0f, 1600f, 900f)
        val map = Area(1200f, 600f, 400f, 300f)
        val slots = listOf(Slot(0f, 0f, 960f), Slot(1000f, 0f, 600f), Slot(0f, 560f, 600f))
        assertTrue(Layouts.restoredSlotsFit(slots, video, listOf(map)))
        assertFalse(Layouts.restoredSlotsFit(slots, video, listOf(Area(900f, 0f, 300f, 400f))))
        assertFalse(Layouts.restoredSlotsFit(listOf(Slot(1000f, 600f, 500f)), video, listOf(map)))
        assertFalse(Layouts.restoredSlotsFit(listOf(Slot(0f, 0f, Float.NaN)), video, emptyList()))
    }

    @Test fun mainAtMinimumWidthCanStillHaveStrictlySmallerSecondary() {
        val result = requireNotNull(AdaptiveFeedResize.solve(Area(0f, 0f, 1280f, 720f),
            Slot(0f, 0f, 240f), 4, true, emptyList(), 240f))
        assertEquals(240f, result.first().w, 0f)
        assertTrue(result.drop(1).all { it.w < 240f && it.w >= 237.5f })
    }

    @Test fun radioCacheDoesNotShareRelativeClipNamesAcrossSessions() {
        val path = "TeamRadio/VER_1.mp3"
        assertNotEquals(RadioUiPolicy.clipKey("https://example.com/race/", path),
            RadioUiPolicy.clipKey("https://example.com/qualifying/", path))
        assertEquals("https://example.com/race/TeamRadio/VER_1.mp3",
            RadioUiPolicy.clipKey("https://example.com/race/", path))
    }
    @Test fun exteriorNamesTravelContinuouslyWithCarAlongStraight() {
        val outline = floatArrayOf(50f, 50f, 250f, 50f, 250f, 170f, 50f, 170f)
        val labels = CircuitLabels(outline, 310f, 230f, 22f, 10f, 4f)
        var before: LabelCell? = null
        for (frame in 0..60) {
            labels.beginFrame(frame * 16L)
            val cell = requireNotNull(labels.place("VER", 80f + frame * 1.2f, 50f))
            assertTrue(CircuitLabels.clearsTrack(outline, cell, 4f))
            before?.let { assertTrue(cell.x - it.x in 0.2f..3f) }
            before = cell
        }
    }

    @Test fun fixedCalloutsKeepExactDiagonalAroundCornersAndClusters() {
        val outline = floatArrayOf(60f,60f, 260f,60f, 260f,120f, 165f,120f,
            165f,240f, 60f,240f)
        val labels = CircuitLabels(outline, 350f, 310f, 22f, 10f, 4f)
        var visible = 0
        for (frame in 0..80) {
            labels.beginFrame(frame * 16L)
            val x = minOf(260f, 160f + frame * 2f)
            val y = 60f + maxOf(0, frame - 50) * 2f
            for (i in 1..22) {
                val dotX = x - i * 0.4f
                val cell = requireNotNull(labels.place(i.toString(), dotX, y))
                visible++
                assertEquals(-labels.diagonalX, cell.x + cell.w - dotX, 0.001f)
                assertEquals(-labels.diagonalY, cell.y + cell.h - labels.underlineInset - y, 0.001f)
                assertEquals(22f, cell.w, 0f)
                assertEquals(10f, cell.h, 0f)
            }
        }
        assertEquals(22 * 81, visible)
    }

    @Test fun referenceCalloutFollowsDriverInClearInteriorAlongBottomStraight() {
        val outline = floatArrayOf(50f, 50f, 250f, 50f, 250f, 170f, 50f, 170f)
        val labels = CircuitLabels(outline, 310f, 230f, 22f, 12f, 4f)
        var previous: LabelCell? = null
        for (frame in 0..60) {
            val x = 100f + frame * 1.5f
            labels.beginFrame(frame * 16L)
            val cell = requireNotNull(labels.place("VER", x, 170f))
            assertTrue(CircuitLabels.clearsTrack(outline, cell, 4f))
            assertTrue(cell.x > 50f && cell.y > 50f)
            assertEquals(labels.diagonalX, x - cell.x - cell.w, 0.001f)
            assertEquals(labels.diagonalY, 170f - cell.y - cell.h + labels.underlineInset, 0.001f)
            previous?.let { assertEquals(1.5f, cell.x - it.x, 0.001f); assertEquals(it.y, cell.y, 0f) }
            previous = cell
        }
    }

    @Test fun referenceCalloutTracksVerticalMotionWithoutStationarySlots() {
        val outline = floatArrayOf(50f, 50f, 250f, 50f, 250f, 220f, 50f, 220f)
        val labels = CircuitLabels(outline, 310f, 280f, 22f, 12f, 4f)
        var previous: LabelCell? = null
        for (frame in 0..60) {
            val y = 85f + frame * 1.5f
            labels.beginFrame(frame * 16L)
            val cell = requireNotNull(labels.place("VER", 250f, y))
            assertTrue(CircuitLabels.clearsTrack(outline, cell, 4f))
            assertEquals(labels.diagonalX, 250f - cell.x - cell.w, 0.001f)
            previous?.let { assertEquals(1.5f, cell.y - it.y, 0.001f); assertEquals(it.x, cell.x, 0f) }
            previous = cell
        }
    }

    @Test fun blockedLeftCalloutRetainsReferenceGeometry() {
        val outline = floatArrayOf(50f, 50f, 250f, 50f, 250f, 220f, 50f, 220f)
        val labels = CircuitLabels(outline, 310f, 280f, 22f, 12f, 4f)
        labels.beginFrame()
        for ((x, y) in listOf(10f to 100f, 50f to 150f, 250f to 150f, 309f to 279f)) {
            val cell = requireNotNull(labels.place("VER", x, y))
            assertEquals(-labels.diagonalX, cell.x + cell.w - x, 0.001f)
            assertEquals(-labels.diagonalY, cell.y + cell.h - labels.underlineInset - y, 0.001f)
        }
    }

    @Test fun replayPrefixDoesNotReadLiveAppendsOrDuplicateMessages() {
        val bytes = "old1\nold2\nnew1\nnew2\n".toByteArray()
        val prefix = ReplayPrefixInputStream(java.io.ByteArrayInputStream(bytes), 10L)
        val replay = prefix.bufferedReader().use { it.readLines() }
        assertEquals(listOf("old1", "old2"), replay)
        val one = ReplayPrefixInputStream(java.io.ByteArrayInputStream(bytes), 1L)
        assertEquals('o'.code, one.read())
        assertEquals(-1, one.read())
    }

    @Test fun calloutCrossesTrackWithoutAnyAngleChangeOrDisappearance() {
        val outline = floatArrayOf(50f,50f, 250f,50f, 250f,220f, 50f,220f)
        val labels = CircuitLabels(outline, 310f, 280f, 22f, 12f, 4f)
        var previous: Pair<Float, Float>? = null
        for (frame in 0..100) {
            val x = 150f - frame
            val y = 50f
            labels.beginFrame(frame * 16L)
            val cell = requireNotNull(labels.place("VER", x, y))
            val dx = cell.x + cell.w - x
            val dy = cell.y + cell.h - labels.underlineInset - y
            assertEquals(-labels.diagonalX, dx, 0.001f)
            assertEquals(-labels.diagonalY, dy, 0.001f)
            previous?.let { assertEquals(it.first, dx, 0.001f); assertEquals(it.second, dy, 0.001f) }
            previous = dx to dy
        }
    }

    @Test fun everyDriverRemainsVisibleAcrossCompleteSyntheticLap() {
        val outline = floatArrayOf(36f,36f, 145f,36f, 145f,82f, 105f,82f,
            105f,120f, 205f,120f, 205f,40f, 270f,40f, 270f,190f, 36f,190f)
        val labels = CircuitLabels(outline, 310f, 230f, 24f, 13f, 4f)
        for (segment in 0 until outline.size / 2) {
            val next = (segment + 1) % (outline.size / 2)
            for (frame in 0..40) {
                labels.beginFrame((segment * 41L + frame) * 16L)
                for (driver in 1..22) {
                    val t = ((frame + driver * 0.1f) / 40f).coerceAtMost(1f)
                    val x = outline[segment*2] + (outline[next*2] - outline[segment*2]) * t
                    val y = outline[segment*2+1] + (outline[next*2+1] - outline[segment*2+1]) * t
                    val cell = requireNotNull(labels.place(driver.toString(), x, y))
                    assertEquals(-labels.diagonalX, cell.x + cell.w - x, 0.001f)
                    assertEquals(-labels.diagonalY, cell.y + cell.h - labels.underlineInset - y, 0.001f)
                }
            }
        }
    }

    @Test fun dotDampingIsBoundedAndNeverInterpolatesAcrossSeek() {
        val dots = MapDotMotion()
        dots.beginFrame(1000L)
        assertEquals(0f, dots.sample("VER", 0f, 0f, 2f).x, 0f)
        dots.beginFrame(1016L)
        assertTrue(dots.sample("VER", 10f, 0f, 2f).x in 8f..10f)
        dots.beginFrame(8000L)
        assertEquals(100f, dots.sample("VER", 100f, 0f, 2f).x, 0f)
        dots.beginFrame(2000L)
        assertEquals(40f, dots.sample("VER", 40f, 0f, 2f).x, 0f)
    }

    @Test fun foregroundMediaControlsConsumeOnlyFirstPressAndAreIdempotent() {
        assertTrue(ForegroundMediaPolicy.eligible(true, true, true, false))
        assertFalse(ForegroundMediaPolicy.eligible(false, true, true, false))
        assertFalse(ForegroundMediaPolicy.eligible(true, false, true, false))
        assertFalse(ForegroundMediaPolicy.eligible(true, true, true, true))
        assertFalse(ForegroundMediaPolicy.eligible(true, true, false, false))
        assertEquals(MediaPlaybackCommand.TOGGLE, ForegroundMediaPolicy.command(android.view.KeyEvent.KEYCODE_HEADSETHOOK))
        assertEquals(MediaPlaybackCommand.TOGGLE, ForegroundMediaPolicy.command(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(MediaPlaybackCommand.PLAY, ForegroundMediaPolicy.command(android.view.KeyEvent.KEYCODE_MEDIA_PLAY))
        assertEquals(MediaPlaybackCommand.PAUSE, ForegroundMediaPolicy.command(android.view.KeyEvent.KEYCODE_MEDIA_STOP))
        assertTrue(ForegroundMediaPolicy.firstPress(android.view.KeyEvent.ACTION_DOWN, 0))
        assertFalse(ForegroundMediaPolicy.firstPress(android.view.KeyEvent.ACTION_DOWN, 1))
        assertFalse(ForegroundMediaPolicy.firstPress(android.view.KeyEvent.ACTION_UP, 0))
        assertTrue(MediaPlaybackCommand.PLAY.desired(true))
        assertFalse(MediaPlaybackCommand.PAUSE.desired(false))
        assertFalse(MediaPlaybackCommand.TOGGLE.desired(true))
    }
}
