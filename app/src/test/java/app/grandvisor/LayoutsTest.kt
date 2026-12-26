package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutsTest {
    @Test fun transientCanvasDimensionsCannotStartLayout() {
        assertTrue(Layouts.validCanvas(1920f, 1080f))
        assertFalse(Layouts.validCanvas(0f, 1080f))
        assertFalse(Layouts.validCanvas(1920f, 0f))
        assertFalse(Layouts.validCanvas(-1f, 1080f))
        assertFalse(Layouts.validCanvas(Float.NaN, 1080f))
        assertFalse(Layouts.validCanvas(1920f, Float.POSITIVE_INFINITY))
    }
    // Roughly a foldable's inner screen held landscape, as in the 0.5 screenshot.
    private val w = 1890f
    private val h = 1960f

    @Test
    fun singleFeedRefitsAfterRepeatedMultiviewLayouts() {
        val width = 1536f
        val height = 716f
        val towerWidth = 384f
        for (count in listOf(8, 1, 4, 1, 2, 1, 8, 1)) {
            val combined = Layouts.withCombinedOverlays(LayoutMode.FEATURED, count, width, height,
                OverlayLayoutMode.DOCKED, tvTowerWidth = towerWidth)
            val snap = Layouts.withSnapTower(LayoutMode.FEATURED, count, width, height, towerWidth, 100f)
            assertEquals(count, combined.slots.size)
            assertEquals(count, snap.slots.size)
            if (count == 1) {
                for (plan in listOf(combined, snap)) {
                    val slot = plan.slots.single()
                    assertEquals(plan.tower.x, slot.x + slot.w, 0.01f)
                    assertEquals(1152f, slot.w, 0.01f)
                    assertEquals(648f, slot.h, 0.01f)
                }
                assertTrue(snap.map.overlaps(snap.slots.single()))
                assertTrue(!combined.map.overlaps(combined.slots.single()))
            } else {
                assertEquals(width * 0.66f, combined.feeds.w, 0.01f)
            }
        }
    }

    @Test
    fun singleTvFeedKeepsTitleAndFooterSpaceWhenMapIsToggled() {
        val width = 1536f
        val height = 716f
        val towerWidth = 384f
        val alone = Layouts.withCombinedOverlays(LayoutMode.TV, 1, width, height,
            OverlayLayoutMode.DOCKED, tvTowerWidth = towerWidth, mapVisible = false)
        val withMap = Layouts.withCombinedOverlays(LayoutMode.TV, 1, width, height,
            OverlayLayoutMode.DOCKED, tvTowerWidth = towerWidth)
        assertEquals(Layouts.tvSingleLandscapeSlot(width, height, width - towerWidth), alone.slots.single())
        assertEquals(alone.slots, withMap.slots)
        assertEquals(0f, alone.map.w, 0f)
        assertTrue(withMap.map.overlaps(withMap.slots.single()))
    }

    @Test
    fun singleFeedWithReservedMapMaximizesPictureBeforeMapArea() {
        // This workspace needs a separate band for the map. The minimum
        // readable band leaves more room than a fixed quarter of the screen.
        val width = 1000f
        val height = 650f
        val minimum = height * 0.22f
        val layout = Layouts.withMap(LayoutMode.FEATURED, 1, width, height)
        assertEquals((height - minimum) * 16f / 9f, layout.slots.single().w, 0.01f)
        val map = requireNotNull(layout.map)
        assertTrue(!map.overlaps(layout.slots.single()))
        assertTrue(minOf(map.w, map.h) >= minimum - 0.01f)
    }

    @Test
    fun fourFeedsFitOnScreenWithoutOverlapping() {
        for (mode in LayoutMode.entries) {
            val slots = Layouts.place(mode, 4, w, h)
            assertEquals(4, slots.size)
            slots.forEach { slot ->
                assertTrue(
                    "$mode $slot off screen",
                    slot.x >= -0.5f && slot.y >= -0.5f &&
                        slot.x + slot.w <= w + 0.5f && slot.y + slot.h <= h + 0.5f,
                )
            }
            for (i in slots.indices) for (j in i + 1 until slots.size) {
                val a = slots[i]
                val b = slots[j]
                val overlap = a.x < b.x + b.w - 1 && b.x < a.x + a.w - 1 &&
                    a.y < b.y + b.h - 1 && b.y < a.y + a.h - 1
                assertTrue("$mode slots $i and $j overlap", !overlap)
            }
        }
    }

    @Test
    fun landscapeMainAndStripRemainInTheirColumns() {
        val reference = Layouts.place(LayoutMode.FEATURED, 5, 1920f, 1080f)
        for (count in 2..4) {
            val slots = Layouts.place(LayoutMode.FEATURED, count, 1920f, 1080f)
            assertEquals(reference.first(), slots.first())
            assertTrue(slots.drop(1).all { it.x >= slots.first().x + slots.first().w - 0.01f })
            assertTrue(slots.drop(1).zipWithNext().all { (a, b) -> a.y + a.h <= b.y + 0.01f })
        }
    }

    @Test
    fun portraitMainAndStripRemainInTheirRows() {
        val slots = Layouts.place(LayoutMode.FEATURED, 4, 1080f, 1920f)
        assertTrue(slots.drop(1).all { it.y >= slots.first().y + slots.first().h - 0.01f })
    }

    @Test
    fun tileTestingUsesAnEvenTwoFeedGrid() {
        for ((width, height) in listOf(1920f to 1080f, 1080f to 1920f, 1280f to 720f)) {
            val slots = Layouts.place(LayoutMode.TILE_TEST, 2, width, height)
            assertEquals(2, slots.size)
            assertTrue(slots.all { it.x >= -0.5f && it.y >= -0.5f })
            assertTrue(slots.none { a -> slots.any { b ->
                a !== b && a.x < b.x + b.w - 1 && b.x < a.x + a.w - 1 &&
                    a.y < b.y + b.h - 1 && b.y < a.y + a.h - 1
            } })
            assertTrue(slots.all { it.w > 0f && it.h > 0f })
            if (width >= height) {
                assertTrue(slots[1].x > slots[0].x)
                assertEquals(slots[0].y, slots[1].y, 0.1f)
            } else {
                assertEquals(slots[0].x, slots[1].x, 0.1f)
                assertTrue(slots[1].y > slots[0].y)
            }
        }
    }

    @Test
    fun mapGetsRealSpaceNextToFourFeeds() {
        for (mode in LayoutMode.entries) {
            for ((sw, sh) in listOf(w to h, 2208f to 1840f, 1840f to 2208f)) {
                val arrangement = Layouts.withMap(mode, 4, sw, sh)
                val map = arrangement.map!!
                assertTrue("$mode $sw x $sh map too small: $map", map.w * map.h > sw * sh * 0.15f)
                assertTrue("$mode $sw x $sh map overlaps a tile", arrangement.slots.none { map.overlaps(it) })
                assertEquals(4, arrangement.slots.size)
            }
        }
    }

    @Test
    fun combinedDockedLayoutsKeepVideoTowerAndMapInSeparateRegions() {
        val screens = listOf(
            1080f to 2400f,
            720f to 1600f,
            1920f to 1080f,
            2560f to 1440f,
            1280f to 720f,
        )
        for (mode in LayoutMode.entries) {
            for ((width, height) in screens) {
                for (feedCount in 1..4) {
                    val plan = Layouts.withCombinedOverlays(
                        mode, feedCount, width, height, OverlayLayoutMode.DOCKED,
                    )
                    assertEquals(feedCount, plan.slots.size)
                    assertTrue(plan.feeds.x >= 0f && plan.feeds.y >= 0f)
                    assertTrue(plan.feeds.x + plan.feeds.w <= width + 0.5f)
                    assertTrue(plan.feeds.y + plan.feeds.h <= height + 0.5f)
                    assertTrue(plan.workspace.x >= 0f && plan.workspace.y >= 0f)
                    assertTrue(plan.workspace.x + plan.workspace.w <= width + 0.5f)
                    assertTrue(plan.workspace.y + plan.workspace.h <= height + 0.5f)
                    assertTrue("Tower outside workspace: ${plan.tower}", plan.tower.x >= plan.workspace.x && plan.tower.y >= plan.workspace.y)
                    if (mode != LayoutMode.TV || height >= width) {
                        assertTrue("Map outside workspace: ${plan.map}", plan.map.x >= plan.workspace.x && plan.map.y >= plan.workspace.y)
                    }
                    assertTrue(!plan.tower.overlaps(plan.map))
                    assertTrue(plan.slots.none { plan.workspace.overlaps(it) })
                    plan.slots.forEach { slot ->
                        assertTrue(slot.x >= plan.feeds.x - 0.5f && slot.y >= plan.feeds.y - 0.5f)
                        assertTrue(slot.x + slot.w <= plan.feeds.x + plan.feeds.w + 0.5f)
                        assertTrue(slot.y + slot.h <= plan.feeds.y + plan.feeds.h + 0.5f)
                    }
                }
            }
        }
    }

    @Test
    fun tvLandscapeLayoutKeepsFullHeightTowerAndMapOverTheMainVideo() {
        for ((width, height) in listOf(1920f to 1080f, 1280f to 720f, 3840f to 2160f, 2316f to 1080f)) {
            for (feedCount in 1..4) {
                val plan = Layouts.withCombinedOverlays(
                    LayoutMode.TV, feedCount, width, height, OverlayLayoutMode.DOCKED,
                )
                assertEquals(feedCount, plan.slots.size)
                assertEquals(0f, plan.feeds.x, 0.01f)
                assertTrue(plan.feeds.y > 0f)
                assertEquals(plan.feeds.w, plan.workspace.x, 0.01f)
                assertEquals(0f, plan.tower.y, 0.01f)
                assertEquals(plan.workspace.x, plan.tower.x, 0.01f)
                assertEquals(height, plan.tower.h, 0.5f)
                val main = plan.slots.first()
                assertTrue(plan.map.x > main.x + main.w / 2f)
                assertTrue(plan.map.x + plan.map.w <= main.x + main.w)
                assertTrue(plan.map.y >= main.y && plan.map.y + plan.map.h <= main.y + main.h)
                assertTrue(!plan.tower.overlaps(plan.map))
                assertTrue(plan.slots.all { slot ->
                    slot.x >= plan.feeds.x - 0.5f && slot.y >= plan.feeds.y - 0.5f &&
                        slot.x + slot.w <= plan.feeds.x + plan.feeds.w + 0.5f &&
                        slot.y + slot.h <= plan.feeds.y + plan.feeds.h + 0.5f
                })
                assertTrue(plan.slots.none { plan.workspace.overlaps(it) })
            }
        }
    }

    @Test
    fun combinedFloatingLayoutsReserveAWorkspaceForBothPanels() {
        val screens = listOf(
            1080f to 2400f,
            720f to 1600f,
            1920f to 1080f,
            2560f to 1440f,
            1280f to 720f,
        )
        for (mode in LayoutMode.entries) {
            for ((width, height) in screens) {
                for (feedCount in 1..4) {
                    val plan = Layouts.withCombinedOverlays(
                        mode, feedCount, width, height, OverlayLayoutMode.FLOATING,
                    )
                    assertTrue(plan.floating)
                    assertEquals(feedCount, plan.slots.size)
                    assertTrue(plan.tower == plan.workspace)
                    assertTrue(plan.map == plan.workspace)
                    assertTrue(plan.slots.none { plan.workspace.overlaps(it) })
                    plan.slots.forEach { slot ->
                        assertTrue(slot.x >= plan.feeds.x - 0.5f && slot.y >= plan.feeds.y - 0.5f)
                        assertTrue(slot.x + slot.w <= plan.feeds.x + plan.feeds.w + 0.5f)
                        assertTrue(slot.y + slot.h <= plan.feeds.y + plan.feeds.h + 0.5f)
                    }
                }
            }
        }
    }

    @Test
    fun combinedPortraitDockedLayoutKeepsVideoTowerAndMapInThreeSeparateRegions() {
        for ((width, height) in listOf(1080f to 2400f, 720f to 1600f)) {
            for (feedCount in 1..4) {
                val plan = Layouts.withCombinedOverlays(
                    LayoutMode.FEATURED, feedCount, width, height, OverlayLayoutMode.DOCKED,
                )
                assertEquals(feedCount, plan.slots.size)
                assertTrue(plan.feeds.y == 0f)
                assertTrue(plan.workspace.y == plan.feeds.h)
                assertTrue(plan.feeds.h < height)
                assertTrue(plan.tower.y == plan.workspace.y)
                assertTrue(plan.map.y == plan.tower.y + plan.tower.h)
                assertTrue(plan.tower.h > plan.map.h)
                assertTrue(plan.tower.y + plan.tower.h <= height + 0.5f)
                assertTrue(plan.map.y + plan.map.h <= height + 0.5f)
                assertTrue(plan.slots.all { slot ->
                    slot.x >= plan.feeds.x - 0.5f && slot.y >= plan.feeds.y - 0.5f &&
                        slot.x + slot.w <= plan.feeds.x + plan.feeds.w + 0.5f &&
                        slot.y + slot.h <= plan.feeds.y + plan.feeds.h + 0.5f
                })
                assertTrue(plan.slots.none { plan.tower.overlaps(it) || plan.map.overlaps(it) })
            }
        }
    }

    @Test
    fun combinedLandscapeDockedLayoutUsesLeftVideoAndRightStackedPanels() {
        for ((width, height) in listOf(2400f to 1080f, 1600f to 720f)) {
            for (feedCount in 1..4) {
                val plan = Layouts.withCombinedOverlays(
                    LayoutMode.FEATURED, feedCount, width, height, OverlayLayoutMode.DOCKED,
                )
                assertEquals(feedCount, plan.slots.size)
                assertTrue(plan.feeds.x == 0f)
                assertTrue(plan.workspace.x == plan.feeds.w)
                assertTrue(plan.feeds.w > width * 0.6f)
                assertTrue(plan.tower.y == 0f)
                assertTrue(plan.map.y == plan.tower.h)
                assertTrue(plan.tower.h > plan.map.h)
                assertTrue(plan.workspace.x + plan.workspace.w <= width + 0.5f)
                assertTrue(plan.map.y + plan.map.h <= height + 0.5f)
                assertTrue(plan.slots.all { slot ->
                    slot.x >= plan.feeds.x - 0.5f && slot.y >= plan.feeds.y - 0.5f &&
                        slot.x + slot.w <= plan.feeds.x + plan.feeds.w + 0.5f &&
                        slot.y + slot.h <= plan.feeds.y + plan.feeds.h + 0.5f
                })
                assertTrue(plan.slots.none { plan.tower.overlaps(it) || plan.map.overlaps(it) })
            }
        }
    }

    @Test
    fun combinedFloatingLayoutLetsMapAndTowerShareWorkspaceWithoutCoveringVideo() {
        for ((width, height) in listOf(1080f to 2400f, 2400f to 1080f, 1280f to 720f, 720f to 1280f)) {
            for (feedCount in 1..4) {
                val plan = Layouts.withCombinedOverlays(
                    LayoutMode.FEATURED, feedCount, width, height, OverlayLayoutMode.FLOATING,
                )
                assertTrue(plan.floating)
                assertEquals(feedCount, plan.slots.size)
                assertEquals(plan.workspace, plan.tower)
                assertEquals(plan.workspace, plan.map)
                assertTrue(plan.slots.all { slot ->
                    slot.x >= plan.feeds.x - 0.5f && slot.y >= plan.feeds.y - 0.5f &&
                        slot.x + slot.w <= plan.feeds.x + plan.feeds.w + 0.5f &&
                        slot.y + slot.h <= plan.feeds.y + plan.feeds.h + 0.5f
                })
                assertTrue(plan.slots.none { plan.workspace.overlaps(it) })
            }
        }
    }

    @Test
    fun tvLayoutMatchesBroadcastStyleLeftVideoAndRightTimingSidebar() {
        val width = 1536f
        val height = 768f
        val plan = Layouts.withCombinedOverlays(
            LayoutMode.TV, 1, width, height, OverlayLayoutMode.DOCKED,
        )
        assertEquals(width * 0.66f, plan.feeds.w, 1f)
        assertEquals(height * 0.09375f, plan.feeds.y, 1f)
        assertEquals(height * 0.84375f, plan.feeds.h, 1f)
        assertEquals(0f, plan.feeds.x, 0.1f)
        assertEquals(plan.feeds.w, plan.workspace.x, 0.1f)
        assertEquals(width - plan.feeds.w, plan.workspace.w, 1f)
        assertEquals(0f, plan.tower.y, 0.1f)
        assertEquals(height, plan.tower.h, 1f)
        assertTrue(plan.map.x > width * 0.4f)
        assertTrue(plan.map.x + plan.map.w <= plan.feeds.w)
        assertTrue(!plan.tower.overlaps(plan.map))
        assertEquals(1, plan.slots.size)
        val video = plan.slots.single()
        assertEquals(0f, video.x, 0.1f)
        assertEquals(plan.feeds.y, video.y, 0.1f)
        assertEquals(plan.feeds.w, video.w, 1f)
        assertEquals(video, Layouts.tvSingleLandscapeSlot(width, height))
        assertTrue(Area(video.x, video.y, video.w, video.h).overlaps(plan.map))
        assertEquals(9f / 16f, video.h / video.w, 0.001f)
        assertTrue(video.x + video.w <= plan.feeds.x + plan.feeds.w + 1f)
    }

    @Test
    fun tvSidebarAndSingleFeedTradeWidthAtSixteenByNine() {
        val width = 1920f
        val height = 1080f
        for (share in listOf(0.20f, 0.34f, 0.60f)) {
            val plan = Layouts.withCombinedOverlays(
                LayoutMode.TV, 1, width, height, OverlayLayoutMode.DOCKED, tvTowerWidth = width * share,
            )
            assertEquals(plan.tower.x, plan.slots.single().w, 0.1f)
            assertEquals(width, plan.slots.single().w + plan.tower.w, 0.1f)
        }
    }

    @Test
    fun trackerStartsOverTheLogoAndCanMovePastTheRightEdgeOfTheVideo() {
        for (mode in listOf(LayoutMode.TV, LayoutMode.FEATURED, LayoutMode.GRID)) {
            val main = if (mode == LayoutMode.TV) Layouts.tvSingleLandscapeSlot(2316f, 1080f)
                else Layouts.place(mode, 3, 2316f, 1080f).first()
            val video = Area(main.x, main.y, main.w, main.h)
            val anchor = Layouts.logoMapOver(main)
            assertTrue(anchor.x > video.x + video.w / 2)
            assertEquals(anchor, Layouts.fitMapInside(anchor, video))
            val screen = Area(0f, 0f, 2316f, 1080f)
            val moved = Layouts.fitMapInside(anchor.copy(x = 3000f, y = -50f), screen)
            assertTrue(moved.x + moved.w > video.x + video.w)
            assertEquals(screen.w, moved.x + moved.w, 0.01f)
            assertEquals(screen.y, moved.y, 0.01f)
        }
    }

    @Test
    fun landscapeTowerWidthChangesTheFeedAreaAndKeepsTheSidebarDocked() {
        val narrow = Layouts.withCombinedOverlays(LayoutMode.TV, 1, 1920f, 1080f, OverlayLayoutMode.DOCKED, 400f)
        val wide = Layouts.withCombinedOverlays(LayoutMode.TV, 1, 1920f, 1080f, OverlayLayoutMode.DOCKED, 900f)
        assertEquals(400f, narrow.tower.w)
        assertEquals(900f, wide.tower.w)
        assertEquals(1920f, wide.tower.x + wide.tower.w)
        assertEquals(1080f, wide.tower.h)
        assertTrue(wide.slots.single().w < narrow.slots.single().w)
        assertTrue(!wide.tower.overlaps(wide.slots.single()))
    }

    @Test
    fun timingTowerReservationLeavesASeparateRectangle() {
        for (mode in listOf(LayoutMode.FEATURED, LayoutMode.GRID)) {
            for ((width, height) in listOf(w to h, 1920f to 1080f, 1080f to 1920f, 1280f to 720f)) {
                for (feedCount in 1..4) {
                    val towerWidth = minOf(380f, width - 32f)
                    val towerHeight = minOf(720f, height - 40f)
                    val arrangement = Layouts.withOverlays(
                        mode, feedCount, width, height, towerWidth, towerHeight,
                    )
                    val reservedTower = arrangement.tower
                    assertNotNull("$mode $width x $height: tower reservation missing", reservedTower)
                    val tower = reservedTower ?: throw AssertionError("Tower reservation was null")
                    assertTrue(tower.x >= 0f && tower.y >= 0f)
                    assertTrue(tower.x + tower.w <= width + 0.5f)
                    assertTrue(tower.y + tower.h <= height + 0.5f)
                    assertEquals(feedCount, arrangement.slots.size)
                    assertTrue("Tower overlaps a feed: $tower", arrangement.slots.none { tower.overlaps(it) })
                }
            }
        }
    }

    @Test
    fun mapAndTowerReservationsDoNotOverlapFeedsOrEachOther() {
        for (mode in listOf(LayoutMode.FEATURED, LayoutMode.GRID)) {
            for ((width, height) in listOf(w to h, 1920f to 1080f, 1080f to 1920f, 1280f to 720f)) {
                for (feedCount in 1..4) {
                    val towerWidth = minOf(380f, width - 32f)
                    val towerHeight = minOf(720f, height - 40f)
                    val minMapSide = minOf(width, height) * 0.22f
                    val arrangement = Layouts.withOverlays(
                        mode, feedCount, width, height, towerWidth, towerHeight, minMapSide,
                    )
                    val reservedTower = arrangement.tower
                    val reservedMap = arrangement.map
                    assertNotNull("$mode $width x $height: tower reservation missing", reservedTower)
                    assertNotNull("$mode $width x $height: map reservation missing", reservedMap)
                    val tower = reservedTower ?: throw AssertionError("Tower reservation was null")
                    val map = reservedMap ?: throw AssertionError("Map reservation was null")
                    assertTrue("Tower overlaps a feed: $tower", arrangement.slots.none { tower.overlaps(it) })
                    assertTrue("Map overlaps a feed: $map", arrangement.slots.none { map.overlaps(it) })
                    assertTrue("Map overlaps timing tower: $map / $tower", !map.overlaps(tower))
                    assertEquals(feedCount, arrangement.slots.size)
                    assertTrue(map.w >= minMapSide && map.h >= minMapSide)
                }
            }
        }
    }
    @Test
    fun narrowTowerAndStripFitAllEightFeeds() {
        for (density in listOf(1f, 2f, 2.8125f)) {
            for (mode in listOf(LayoutMode.TV, LayoutMode.FEATURED, LayoutMode.GRID)) {
                for (count in 1..8) {
                    val minimum = 100f * density
                    val plan = Layouts.withSnapTower(mode, count, 1920f, 1080f, minimum, minimum)
                    assertEquals(minimum, plan.tower.w, 0.01f)
                    assertEquals(count, plan.slots.size)
                    assertTrue(plan.slots.none { plan.tower.overlaps(it) })
                    assertTrue(plan.slots.all { it.x >= 0f && it.y >= -0.01f && it.x + it.w <= plan.tower.x + 0.01f && it.y + it.h <= 1080.01f })
                    if (mode != LayoutMode.GRID && count > 1) {
                        val main = plan.slots.first()
                        assertTrue(plan.slots.drop(1).all { it.x >= main.x + main.w - 0.01f })
                    }
                }
            }
        }
    }

    @Test
    fun screenshotLayoutReservesTowerAndKeepsLargeLeftFeed() {
        val plan = Layouts.withSnapTower(LayoutMode.FEATURED, 4, 1536f, 768f, 455f, 100f)
        assertEquals(1081f, plan.tower.x, 0.01f)
        assertEquals(735.08f, plan.slots.first().w, 0.1f)
        assertTrue(plan.slots.drop(1).all { it.x >= 735f && it.x + it.w <= 1081.01f })
    }
    @Test fun oneToThreeOnboardsUseTheFourOnboardSizeOnPhoneAndTv() {
        fun assertSameOnboardSize(layout: (Int) -> List<Slot>) {
            val reference = layout(5)
            val onboardWidth = reference[1].w
            for (count in 2..4) {
                val slots = layout(count)
                assertEquals(count, slots.size)
                assertTrue(slots.drop(1).all { it.w == onboardWidth && it.h == reference[1].h })
                slots.forEachIndexed { index, slot ->
                    assertTrue(slots.drop(index + 1).none { Area(slot.x, slot.y, slot.w, slot.h).overlaps(it) })
                }
            }
        }
        fun exactPhone(count: Int) =
            Layouts.withSnapTower(LayoutMode.FEATURED, count, 1280f, 596f, 352f, 200f)
        assertSameOnboardSize { exactPhone(it).slots }
        assertEquals(259.84f, exactPhone(2).slots[1].w, 0.1f)
        for (count in 2..5) {
            val plan = exactPhone(count)
            assertTrue(plan.slots.all { it.x + it.w <= plan.tower.x + 0.01f && it.y + it.h <= 596.01f })
        }
        assertSameOnboardSize { Layouts.withCombinedOverlays(LayoutMode.TV, it, 1920f, 1080f, OverlayLayoutMode.DOCKED).slots }
        assertSameOnboardSize { Layouts.place(LayoutMode.FEATURED, it, 1920f, 1080f) }
    }

    @Test fun largeMainStripCanWrapWithoutShrinkingSecondaryPictures() {
        for (count in 5..8) {
            val slots = Layouts.place(LayoutMode.FEATURED, count, 1920f, 1080f)
            val main = slots.first()
            val oldSecondary = minOf(640f, 1080f / (count - 1) * 16f / 9f)
            val oldArea = 1280f * 1280f + (count - 1) * oldSecondary * oldSecondary
            assertEquals(count, slots.size)
            assertTrue(slots.drop(1).all { it.x >= main.x + main.w - 0.01f && it.w < main.w })
            assertTrue(slots.sumOf { it.w.toDouble() * it.w } >= oldArea - 1.0)
            assertTrue(slots.drop(1).minOf { it.w } >= oldSecondary - 0.01f)
            slots.forEachIndexed { i, s ->
                assertTrue(s.x >= -0.01f && s.y >= -0.01f && s.x + s.w <= 1920.01f && s.y + s.h <= 1080.01f)
                assertTrue(slots.drop(i + 1).none { Area(s.x,s.y,s.w,s.h).overlaps(it) })
            }
        }
    }
}
