package app.grandvisor

import kotlin.math.ceil
import kotlin.math.min

/** A 16:9 tile's place on the canvas, in pixels. */
data class Slot(val x: Float, val y: Float, val w: Float) {
    val h get() = w * 9f / 16f
}

enum class DecoderMode(val label: String) { MULTIPLE("Multiple decoders"), SINGLE("Single decoder") }

enum class LayoutMode(val label: String) {
    FEATURED("Main + strip"),
    GRID("Grid"),
    /** Broadcast-style TV view: video left, timing tower top-right, track map below. */
    TV("TV"),
    F1_STACK("Main + 3 · strip"),
    F1_WRAP_FOUR("Main + 4 · wrap"),
    F1_WRAP_SEVEN("Main + 7 · wrap"),
    F1_DOUBLE_SEVEN("Main + 7 · columns"),
    F1_GRID_FOUR("Main + 4 · grid"),
    F1_MAP_GRID("Main + 3 · map grid"),
    TILE_TEST("Tile testing"),
    SINGLE_DECODER_TEST("Single-decoder test"),
    /** The arrangement saved with Save layout; falls back to main + strip where there's none. */
    CUSTOM("My layout"),
    F1_MAP_WRAP("Map + wrap"),
    F1_MAP_COLUMNS("Map + columns");
    val isF1Style: Boolean get() = name.startsWith("F1_")
    val adaptiveRail: Boolean get() = this == F1_MAP_WRAP || this == F1_MAP_COLUMNS
    val usesMapSlot: Boolean get() = this == F1_STACK || this == F1_MAP_GRID
}

internal fun LayoutMode.allowsArchiveCameraEdit(adaptive: Boolean, reserved: Boolean = false): Boolean =
    when {
        this == LayoutMode.FEATURED || this == LayoutMode.GRID -> true
        this == LayoutMode.TV -> adaptive || reserved
        isF1Style -> adaptive
        else -> false
    }

/** How the reserved timing tower and map share the screen beside the video feeds. */
enum class OverlayLayoutMode(val label: String) {
    DOCKED("Stacked"),
    FLOATING("Move and overlap"),
}

/** The feed area and the two overlay areas for the combined reservation layout. */
data class CombinedOverlayPlan(
    val slots: List<Slot>,
    val feeds: Area,
    val workspace: Area,
    val tower: Area,
    val map: Area,
    val floating: Boolean,
)

/**
 * Fits n 16:9 tiles into the canvas. In [LayoutMode.FEATURED], slot 0 is the big one and the
 * rest share a right-hand strip in landscape or a lower strip in portrait.
 */
object Layouts {
    internal const val DEFAULT_TV_TOWER_SHARE = 0.34f
    private const val REFERENCE_ONBOARD_COUNT = 4

    /** Transient empty or non-finite measurements must not become a saved layout. */
    internal fun validCanvas(width: Float, height: Float): Boolean =
        width.isFinite() && height.isFinite() && width > 0f && height > 0f

    /** The reservation is unchanged: shorten only the visible panel, from its top. */
    internal fun reservedTowerHeightRange(slotHeight: Float, minimumPx: Float): ClosedFloatingPointRange<Float> {
        val maximum = slotHeight.takeIf { it.isFinite() && it > 0f } ?: 0f
        val minimum = minimumPx.takeIf { it.isFinite() && it > 0f } ?: 1f
        return minOf(minimum, maximum)..maximum
    }

    /** Normalize the clamped height so a saved request exactly matches the visible panel. */
    internal fun reservedTowerHeightShare(heightPx: Float, slotHeight: Float, minimumPx: Float): Float? {
        if (!heightPx.isFinite() || !slotHeight.isFinite() || slotHeight <= 0f) return null
        return heightPx.coerceIn(reservedTowerHeightRange(slotHeight, minimumPx)) / slotHeight
    }

    internal fun reservedTowerPanel(slot: Area, fraction: Float, minimumPx: Float): Area {
        val share = fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        val height = if (slot.h.isFinite() && slot.h > 0f)
            (slot.h * share).coerceIn(reservedTowerHeightRange(slot.h, minimumPx)) else 0f
        return Area(slot.x, slot.y, slot.w, height)
    }

    internal fun tvTowerWidthRange(width: Float, minimumPx: Float = width * 0.20f): ClosedFloatingPointRange<Float> {
        val maximum = (width * 0.60f).coerceAtLeast(0f)
        return minimumPx.coerceIn(0f, maximum)..maximum
    }

    internal fun tvSingleLandscapeSlot(width: Float, height: Float, feedWidth: Float = width - width * DEFAULT_TV_TOWER_SHARE): Slot {
        val videoTop = height * 0.09375f
        val videoHeight = height * (1f - 0.09375f - 0.0625f)
        return Slot(0f, videoTop, min(feedWidth, videoHeight * 16f / 9f))
    }

    internal fun logoMapOver(main: Slot): Area {
        val width = main.w * 0.35f
        return Area(main.x + main.w - width - main.w * 0.015f, main.y + main.h * 0.015f, width, main.h * 0.32f)
    }

    internal fun fitMapInside(map: Area, bounds: Area): Area {
        val width = map.w.coerceIn(min(1f, bounds.w), bounds.w)
        val height = map.h.coerceIn(min(1f, bounds.h), bounds.h)
        return Area(
            map.x.coerceIn(bounds.x, (bounds.x + bounds.w - width).coerceAtLeast(bounds.x)),
            map.y.coerceIn(bounds.y, (bounds.y + bounds.h - height).coerceAtLeast(bounds.y)),
            width, height,
        )
    }

    /**
     * Gives the video feeds a dedicated main area and reserves the rest for the timing tower and
     * map together. Portrait uses stacked horizontal bands; landscape uses a right-hand sidebar.
     * In floating mode the two panels share one workspace and may overlap, but never cover video.
     */
    fun withCombinedOverlays(
        mode: LayoutMode,
        n: Int,
        width: Float,
        height: Float,
        overlayMode: OverlayLayoutMode,
        tvTowerWidth: Float = width * DEFAULT_TV_TOWER_SHARE,
        minimumTowerPx: Float = width * 0.20f,
        towerVisible: Boolean = true,
        mapVisible: Boolean = true,
        portrait: Boolean = height >= width,
    ): CombinedOverlayPlan {
        val singleTvWithTower = mode == LayoutMode.TV && !portrait && towerVisible &&
            n == 1 && overlayMode == OverlayLayoutMode.DOCKED
        if ((!towerVisible || !mapVisible) && !singleTvWithTower) {
            val empty = Area(0f, 0f, 0f, 0f)
            if (!towerVisible && (!mapVisible || !portrait)) {
                val feeds = Area(0f, 0f, width, height)
                val slots = place(if (mode == LayoutMode.TV && !portrait) LayoutMode.FEATURED else mode, n, width, height, landscape = !portrait)
                return CombinedOverlayPlan(slots, feeds, empty, empty,
                    if (mapVisible) slots.firstOrNull()?.let(::logoMapOver) ?: empty else empty, false)
            }
            if (!portrait && towerVisible) {
                return withSnapTower(mode, n, width, height, tvTowerWidth, minimumTowerPx).copy(map = empty)
            }
            // Only the visible panel gets a band. Do not retain the two-panel workspace.
            val panelFraction = if (towerVisible) 0.42f else 0.28f
            val feeds = Area(0f, 0f, width, height * (1f - panelFraction))
            val panel = Area(0f, feeds.h, width, height - feeds.h)
            return CombinedOverlayPlan(place(mode, n, feeds.w, feeds.h, landscape = false),
                feeds, panel, if (towerVisible) panel else empty,
                if (mapVisible) panel else empty, false)
        }
        val floating = overlayMode == OverlayLayoutMode.FLOATING
        val feeds: Area
        val workspace: Area
        val tower: Area
        val map: Area
        val tvLandscape = mode == LayoutMode.TV && !portrait && !floating
        if (tvLandscape) {
            // Keep the 16:9 picture on the left and timing in the full right column.
            // The tracker overlays the main video's logo corner.
            val titleBand = height * 0.09375f
            val bottomMargin = height * 0.0625f
            val towerWidth = tvTowerWidth.coerceIn(tvTowerWidthRange(width, minimumTowerPx))
            val feedWidth = width - towerWidth

            feeds = Area(0f, titleBand, feedWidth, height - titleBand - bottomMargin)
            workspace = Area(feedWidth, 0f, towerWidth, height)
            tower = workspace
            map = logoMapOver(tvSingleLandscapeSlot(width, height, feedWidth))
        } else if (portrait) {
            val feedFraction = if (floating) 0.50f else 0.34f
            feeds = Area(0f, 0f, width, height * feedFraction)
            workspace = Area(0f, feeds.h, width, height - feeds.h)
            if (floating) {
                tower = workspace
                map = workspace
            } else {
                val towerHeight = workspace.h * 0.56f
                tower = Area(0f, workspace.y, width, towerHeight)
                map = Area(0f, workspace.y + towerHeight, width, workspace.h - towerHeight)
            }
        } else {
            val feedWidth = if (n == 1) width - tvTowerWidth.coerceIn(tvTowerWidthRange(width, minimumTowerPx))
                else width * 0.66f
            feeds = Area(0f, 0f, feedWidth, height)
            workspace = Area(feeds.w, 0f, width - feeds.w, height)
            if (floating) {
                tower = workspace
                map = workspace
            } else {
                val towerHeight = height * 0.78f
                tower = Area(workspace.x, 0f, workspace.w, towerHeight)
                map = Area(workspace.x, towerHeight, workspace.w, height - towerHeight)
            }
        }
        val slots = if (tvLandscape && n == 1) {
            // The broadcast feed starts immediately below the top title band rather than
            // vertically centering the image in the whole left column.
            listOf(tvSingleLandscapeSlot(width, height, feeds.w))
        } else {
            (if (tvLandscape && n > 1) towerMainStrip(n, feeds.w, feeds.h)
            else place(mode, n, feeds.w, feeds.h, landscape = !portrait)).map { Slot(it.x + feeds.x, it.y + feeds.y, it.w) }
        }
        return CombinedOverlayPlan(slots, feeds, workspace, tower,
            if (!mapVisible) Area(0f, 0f, 0f, 0f)
            else if (tvLandscape && slots.isNotEmpty()) logoMapOver(slots.first()) else map, floating)
    }

    /** A visible tower reserves an actual right-hand column, independent of timing readiness. */
    internal fun withSnapTower(mode: LayoutMode, n: Int, width: Float, height: Float, towerWidth: Float,
                               minimumTowerPx: Float): CombinedOverlayPlan {
        val tw = towerWidth.coerceIn(tvTowerWidthRange(width, minimumTowerPx))
        val feeds = Area(0f, 0f, width - tw, height)
        val tower = Area(feeds.w, 0f, tw, height)
        val slots = if (n > 1 && (mode == LayoutMode.FEATURED || mode == LayoutMode.TV)) towerMainStrip(n, feeds.w, height)
        else place(mode, n, feeds.w, height, landscape = true)
        return CombinedOverlayPlan(slots, feeds, tower, tower,
            slots.firstOrNull()?.let(::logoMapOver) ?: Area(0f, 0f, 0f, 0f), false)
    }

    fun place(mode: LayoutMode, n: Int, width: Float, height: Float, landscape: Boolean = width > height): List<Slot> = when {
        n == 0 -> emptyList()
        mode == LayoutMode.TILE_TEST && n == 2 -> tileTestPair(width, height)
        mode == LayoutMode.GRID || mode == LayoutMode.TILE_TEST || mode == LayoutMode.SINGLE_DECODER_TEST || n == 1 -> grid(n, 0f, 0f, width, height, center = true)
        mode.isF1Style -> f1Slots(mode, n, width, height, landscape)
        mode == LayoutMode.FEATURED -> mainStrip(n, width, height, landscape)
        else -> featured(n, width, height)
    }

    /** Two feeds side-by-side on landscape TV, stacked on portrait phones. */
    private fun tileTestPair(width: Float, height: Float): List<Slot> {
        val portrait = height >= width
        val tileW = if (portrait) min(width, height / 2f * 16f / 9f)
            else min(width / 2f, height * 16f / 9f)
        val tileH = tileW * 9f / 16f
        return if (portrait) {
            val left = (width - tileW) / 2f
            val top = (height - 2f * tileH) / 2f
            listOf(Slot(left, top, tileW), Slot(left, top + tileH, tileW))
        } else {
            val left = (width - 2f * tileW) / 2f
            val top = (height - tileH) / 2f
            listOf(Slot(left, top, tileW), Slot(left + tileW, top, tileW))
        }
    }

    private class Fit(val cols: Int, val rows: Int, val w: Float)

    /** Column count that gives the widest tiles for n tiles in a rw x rh area. */
    private fun bestFit(n: Int, rw: Float, rh: Float): Fit {
        var best = Fit(1, n, 0f)
        for (cols in 1..n) {
            val rows = ceil(n / cols.toDouble()).toInt()
            val w = min(rw / cols, rh / rows * 16f / 9f)
            if (w > best.w) best = Fit(cols, rows, w)
        }
        return best
    }

    /** Rows of equal tiles, each row centered, the block centered in the area when [center]. */
    private fun grid(n: Int, ax: Float, ay: Float, aw: Float, ah: Float, center: Boolean,
                     fit: Fit = bestFit(n, aw, ah)): List<Slot> {
        val tileH = fit.w * 9f / 16f
        val rows = (n + fit.cols - 1) / fit.cols
        val blockH = rows * tileH
        val top = ay + if (center) (ah - blockH) / 2 else 0f
        return (0 until n).map { i ->
            val row = i / fit.cols
            val inRow = min(fit.cols, n - row * fit.cols)
            val left = ax + (aw - inRow * fit.w) / 2
            Slot(left + (i % fit.cols) * fit.w, top + row * tileH, fit.w)
        }
    }

    /** Main picture and onboard strip, entirely left of the timing column. */
    private fun towerMainStrip(n: Int, width: Float, height: Float): List<Slot> {
        val others = n - 1
        val sizingCount = maxOf(others, REFERENCE_ONBOARD_COUNT)
        val stripW = min(width * 0.205f, height * 16f / (9f * sizingCount))
        val mainW = min(width - stripW, height * 16f / 9f)
        adaptiveSideStrip(others, sizingCount, width, height, mainW, stripW)?.let { return it }
        val stripH = stripW * 9f / 16f
        val top = (height - others * stripH) / 2f
        return listOf(Slot(0f, (height - mainW * 9f / 16f) / 2f, mainW)) +
            List(others) { i -> Slot(width - stripW, top + i * stripH, stripW) }
    }

    /** Size the strip for at least four onboards, then center the actual feeds in it. */
    private fun adaptiveSideStrip(others: Int, sizingCount: Int, width: Float, height: Float,
                                  oldMain: Float, oldSecondary: Float): List<Slot>? {
        var bestMain = 0f
        var chosenFit: Fit? = null
        var bestScore = -1.0
        val previousArea = oldMain.toDouble() * oldMain + sizingCount * oldSecondary.toDouble() * oldSecondary
        for (percent in 40..86 step 2) {
            val main = minOf(width * percent / 100f, height * 16f / 9f)
            val fit = bestFit(sizingCount, width - main, height)
            val secondary = fit.w
            if (secondary < main * 0.18f || secondary >= main || secondary < oldSecondary - 0.01f) continue
            val secondaryArea = sizingCount * secondary.toDouble() * secondary
            val area = main.toDouble() * main + secondaryArea
            if (area < previousArea - 0.01) continue
            val score = area + secondaryArea * 0.70
            if (score > bestScore) {
                bestScore = score
                bestMain = main
                chosenFit = fit
            }
        }
        val fit = chosenFit ?: return null
        return listOf(Slot(0f, (height - bestMain * 9f / 16f) / 2f, bestMain)) +
            grid(others, bestMain, 0f, width - bestMain, height, center = true, fit = fit)
    }

    /** Keep the screen orientation when overlay reservations change the feed area. */
    private fun mainStrip(n: Int, width: Float, height: Float, landscape: Boolean): List<Slot> {
        val others = n - 1
        val sizingCount = maxOf(others, REFERENCE_ONBOARD_COUNT)
        if (landscape) {
            val mainAreaW = width * 2f / 3f
            val mainW = min(mainAreaW, height * 16f / 9f)
            val stripW = min(width - mainAreaW, height / sizingCount * 16f / 9f)
            adaptiveSideStrip(others, sizingCount, width, height, mainW, stripW)?.let { return it }
            val stripH = stripW * 9f / 16f
            val top = (height - others * stripH) / 2f
            return listOf(Slot((mainAreaW - mainW) / 2f, (height - mainW * 9f / 16f) / 2f, mainW)) +
                List(others) { i -> Slot(mainAreaW + (width - mainAreaW - stripW) / 2f, top + i * stripH, stripW) }
        }
        val mainW = min(width, height * 2f / 3f * 16f / 9f)
        val mainH = mainW * 9f / 16f
        val below = bestFit(others, width, height - mainH)
        val stripH = below.rows * below.w * 9f / 16f
        val top = (height - mainH - stripH) / 2f
        return listOf(Slot((width - mainW) / 2f, top, mainW)) +
            grid(others, 0f, top + mainH, width, stripH, center = false)
    }

    /**
     * F1-style arrangements use real 16:9 rectangles, never extra video feeds.
     * Search a bounded set of main widths and fit the secondary groups without overlap.
     * In portrait the secondary feeds move beneath the main picture.
     */
    internal fun directorLayout(mode: LayoutMode, visibleOnboards: Int, automatic: Boolean): LayoutMode =
        if (automatic && visibleOnboards > REFERENCE_ONBOARD_COUNT &&
            (mode == LayoutMode.FEATURED || mode == LayoutMode.TV)) LayoutMode.F1_MAP_COLUMNS else mode

    /**
     * Fit the three groups as a single rectangle. A full-width row joins
     * a stack exactly as tall as the main picture. On wide canvases the
     * stack can instead extend to the floor, with the row under main only.
     * Both use the same 16:9 scale and keep the source order unchanged.
     */
    private fun wrappedCameras(cameras: Int, width: Float, height: Float): List<Slot> {
        val side = cameras / 2
        val bottom = cameras - side
        // Heights expressed as equivalent 16:9 widths make both joins exact.
        val available = height * 16f / 9f
        val mainShare = side.toFloat() / (side + 1)
        val rowAspect = mainShare + 1f / bottom
        val rowLayoutWidth = min(width, available / rowAspect)
        val mainHeightShare = bottom.toFloat() / (bottom + 1)
        val stackAspect = mainHeightShare + 1f / side
        val stackLayoutHeight = min(available, width / stackAspect)
        val fullRow = rowLayoutWidth * rowLayoutWidth * rowAspect >=
            stackLayoutHeight * stackLayoutHeight * stackAspect

        val mainWidth = if (fullRow) rowLayoutWidth * mainShare else stackLayoutHeight * mainHeightShare
        val sideWidth = if (fullRow) mainWidth / side else stackLayoutHeight / side
        val bottomWidth = if (fullRow) rowLayoutWidth / bottom else mainWidth / bottom
        val left = ((width - mainWidth - sideWidth) / 2f).coerceAtLeast(0f)
        val main = Slot(left, 0f, mainWidth)
        val firstSide = Slot(left + mainWidth, 0f, sideWidth)
        return buildList(cameras + 1) {
            add(main)
            repeat(side) { add(firstSide.copy(y = it * firstSide.h)) }
            repeat(bottom) { add(Slot(left + it * bottomWidth, main.h, bottomWidth)) }
        }
    }

    /** The tower is already subtracted. The track floats on the main
     * picture and never affects rail, row or programme dimensions. */
    internal fun cameraRail(mode: LayoutMode, n: Int, width: Float, height: Float, map: Boolean,
                            visibleOnboards: Int = n - 1): Arrangement {
        if (n <= 0) return Arrangement(emptyList(), null)
        val cameras = n - 1
        val expanded = visibleOnboards > REFERENCE_ONBOARD_COUNT
        val columns = if (mode == LayoutMode.F1_MAP_COLUMNS && expanded) 2 else 1
        if (mode == LayoutMode.F1_MAP_WRAP && expanded && cameras > REFERENCE_ONBOARD_COUNT) {
            val slots = wrappedCameras(cameras, width, height)
            return Arrangement(slots, if (map) logoMapOver(slots.first()) else null)
        }
        val side = cameras
        val rows = (side + columns - 1) / columns
        val ratio = 16f / 9f
        val gap = min(width,height) * 0.003f
        if (cameras == 0) {
            val w = min(width, height * ratio)
            val main = Slot((width - w) / 2f, (height - w / ratio) / 2f, w)
            return Arrangement(listOf(main), if (map) logoMapOver(main) else null)
        }
        val maxSide = width * if (columns == 2) 0.217f else 0.265f
        val rowCount = if (expanded) rows else maxOf(REFERENCE_ONBOARD_COUNT, rows)
        val w = min(maxSide, (height - gap * (rowCount - 1)) * ratio / rowCount)
        val railWidth = w * columns + gap * (columns - 1)
        val x = width - railWidth
        val mainArea = x - gap
        val main = min(mainArea, height * ratio)
        val top = (height - rows * (w / ratio + gap) + gap) / 2f
        val slots = buildList {
            add(Slot((mainArea - main) / 2f, (height - main / ratio) / 2f, main))
            repeat(side) { i -> add(Slot(x + (i % columns) * (w + gap),
                top + (i / columns) * (w / ratio + gap), w)) }
        }
        return Arrangement(slots, if (map) logoMapOver(slots.first()) else null)
    }

    /** Only an explicitly reserved panel (such as pit lane) constrains
     * the receiver crop windows. A floating track can overlap any feed. */
    internal fun pairedRail(mode: LayoutMode, n: Int, count: Int, area: Area, mapVisible: Boolean,
                            fixedMap: Area?): List<Slot> {
        fun fit(top: Float, map: Boolean) = cameraRail(mode, n, area.w, area.h - top, map, count).slots.map {
            it.copy(x = it.x + area.x, y = it.y + area.y + top)
        }
        val slots = fit(0f, mapVisible)
        if (fixedMap == null || slots.none(fixedMap::overlaps)) return slots
        val top = fixedMap.y + fixedMap.h - area.y
        return if (top > 0f && top < area.h) fit(top, false) else emptyList()
    }

    private fun f1Slots(mode: LayoutMode, n: Int, width: Float, height: Float, landscape: Boolean): List<Slot> {
        if (n <= 1) return if (n == 0) emptyList() else grid(n, 0f, 0f, width, height, true)
        if (mode.adaptiveRail) return cameraRail(mode,n,width,height,false).slots
        val others = n - 1
        val bottom = when (mode) {
            LayoutMode.F1_WRAP_FOUR, LayoutMode.F1_DOUBLE_SEVEN -> minOf(2, others - 1)
            LayoutMode.F1_WRAP_SEVEN -> minOf(3, others - 1)
            else -> 0
        }
        val columns = when (mode) {
            LayoutMode.F1_DOUBLE_SEVEN, LayoutMode.F1_GRID_FOUR, LayoutMode.F1_MAP_GRID -> 2
            else -> 1
        }
        fun fixedGrid(count: Int, colsWanted: Int, area: Area, maxWidth: Float): List<Slot> {
            if (count == 0) return emptyList()
            val cols = minOf(count, colsWanted).coerceAtLeast(1)
            val rows = (count + cols - 1) / cols
            val w = minOf(area.w / cols, area.h / rows * 16f / 9f, maxWidth)
            val h = w * 9f / 16f
            val top = area.y + (area.h - rows * h) / 2f
            return List(count) { i ->
                val row = i / cols
                val rowCount = minOf(cols, count - row * cols)
                Slot(area.x + (area.w - rowCount * w) / 2f + i % cols * w, top + row * h, w)
            }
        }
        fun gridWidth(count: Int, colsWanted: Int, w: Float, h: Float): Float {
            if (count == 0) return 0f
            val cols = minOf(count, colsWanted).coerceAtLeast(1)
            val rows = (count + cols - 1) / cols
            return minOf(w / cols, h / rows * 16f / 9f)
        }
        val secondaryColumns = if (others <= 2) others else when (mode) {
            LayoutMode.F1_STACK -> if (others <= 3) 1 else 2
            LayoutMode.F1_WRAP_SEVEN -> 3
            else -> 2
        }
        var bestShare = 0f
        var bestMainW = 0f
        var bestCols = columns
        var bestBottom = bottom
        var maxArea = 0.0
        var bestScore = -1.0
        // Two passes: find achievable area, then choose a readable candidate
        // within 3% of that area. Preserve the preset topology when it is
        // competitive, allowing only nearby topology variants. The main picture
        // remains distinctly larger than every secondary picture.
        for (pass in 0..1) {
            for (below in 0..(if (landscape) minOf(3, others - 1) else 0)) {
                if (landscape) {
                    val allowed = when (mode) {
                        LayoutMode.F1_STACK -> below == 0 || others >= 5 && below == 1
                        LayoutMode.F1_WRAP_FOUR -> below == bottom || others >= 4 && below == bottom - 1
                        LayoutMode.F1_WRAP_SEVEN -> below == bottom || others in 4..5 && below == bottom - 1
                        LayoutMode.F1_DOUBLE_SEVEN -> below == bottom
                        LayoutMode.F1_GRID_FOUR, LayoutMode.F1_MAP_GRID -> below == 0 || others >= 4 && below == 1
                        else -> below == bottom
                    }
                    if (!allowed) continue
                }
                val beside = others - below
                for (cols in 1..minOf(if (landscape) beside else others, 3)) {
                    if (landscape && columns == 2 && beside >= 2 && cols < 2) continue
                    for (step in 40..90 step 2) {
                        val share = step / 100f
                        for (heightOption in 0..(if (landscape && below > 0) 2 else 0)) {
                            val bottomH = when (heightOption) {
                                1 -> minOf(width * share / below * 9f / 16f, height * 0.46f)
                                2 -> height * 0.33f
                                else -> if (landscape && below > 0) height * 0.26f else 0f
                            }
                            val mainW = if (landscape) minOf(width * share, (height - bottomH) * 16f / 9f)
                                else minOf(width, height * share * 16f / 9f)
                            val mainH = mainW * 9f / 16f
                            val secondaryCap = mainW * 0.85f
                            val otherW = minOf(secondaryCap, if (landscape) gridWidth(beside, cols, width * (1f - share), height)
                                else gridWidth(others, cols, width, height - mainH))
                            val bottomW = if (landscape) minOf(secondaryCap, gridWidth(below, below.coerceAtLeast(1), width * share, height - mainH)) else 0f
                            if (mainW <= 0f || otherW < mainW * 0.17f ||
                                landscape && below > 0 && bottomW < mainW * 0.17f) continue
                            val smallest = if (landscape && below > 0) minOf(otherW, bottomW) else otherW
                            val area = mainW.toDouble() * mainW +
                                (if (landscape) beside else others) * otherW.toDouble() * otherW +
                                (if (landscape) below else 0) * bottomW.toDouble() * bottomW
                            if (pass == 0) { maxArea = maxOf(maxArea, area); continue }
                            if (area < maxArea * 0.97) continue
                            val preferred = if (landscape) below == bottom && cols == minOf(columns, beside)
                                else cols == secondaryColumns
                            val score = area + others * smallest.toDouble() * smallest * 0.32 +
                                (if (preferred) maxArea * 0.035 else 0.0)
                            if (score > bestScore) {
                                bestScore = score
                                bestShare = share
                                bestMainW = mainW
                                bestCols = cols
                                bestBottom = below
                            }
                        }
                    }
                }
            }
        }
        if (bestShare == 0f) {
            val fallback = mainStrip(n, width, height, landscape)
            val cap = fallback.first().w * 0.85f
            return fallback.mapIndexed { index, slot ->
                if (index == 0 || slot.w <= cap) slot else {
                    val delta = slot.w - cap
                    Slot(slot.x + delta / 2f, slot.y + delta * 9f / 32f, cap)
                }
            }
        }
        val mainW = bestMainW
        val mainH = mainW * 9f / 16f
        if (landscape) {
            val left = width * bestShare
            val top = if (bestBottom == 0) (height - mainH) / 2f else 0f
            return listOf(Slot((left - mainW) / 2f, top, mainW)) +
                fixedGrid(others - bestBottom, bestCols, Area(left, 0f, width - left, height), mainW * 0.85f) +
                fixedGrid(bestBottom, bestBottom.coerceAtLeast(1), Area(0f, mainH, left, height - mainH), mainW * 0.85f)
        }
        return listOf(Slot((width - mainW) / 2f, 0f, mainW)) +
            fixedGrid(others, bestCols, Area(0f, mainH, width, height - mainH), mainW * 0.85f)
    }

    internal fun withF1Panels(
        mode: LayoutMode, n: Int, width: Float, height: Float,
        towerVisible: Boolean, trackVisible: Boolean, towerWidth: Float, minimumTowerPx: Float,
        landscape: Boolean = width > height,
        dedicatedMapAllowed: Boolean = true,
        forceMapSlot: Boolean = false,
        visibleOnboards: Int = n - 1,
    ): CombinedOverlayPlan {
        val empty = Area(0f, 0f, 0f, 0f)
        val tower = when {
            !towerVisible -> empty
            landscape -> tvTowerWidthRange(width, minimumTowerPx).let { range ->
                val tw = towerWidth.coerceIn(range)
                Area(width - tw, 0f, tw, height)
            }
            else -> Area(0f, height * 0.68f, width, height * 0.32f)
        }
        val feeds = Area(0f, 0f, width - if (landscape) tower.w else 0f,
            height - if (landscape) 0f else tower.h)
        if (mode.adaptiveRail && dedicatedMapAllowed && n > 0 && !(trackVisible && forceMapSlot)) {
            val rail = cameraRail(mode, n, feeds.w, feeds.h, trackVisible, visibleOnboards)
            return CombinedOverlayPlan(rail.slots, feeds, tower, tower, rail.map ?: empty, false)
        }
        if (trackVisible && forceMapSlot && dedicatedMapAllowed && n > 0) {
            val reserved = reservedF1Map(mode, n, feeds.w, feeds.h, landscape, visibleOnboards)
            return CombinedOverlayPlan(reserved.slots, feeds, tower, tower, requireNotNull(reserved.map), false)
        }
        val dedicatedMap = trackVisible && mode.usesMapSlot && n > 0 && dedicatedMapAllowed
        val arranged = f1Slots(mode, n + if (dedicatedMap) 1 else 0, feeds.w, feeds.h, landscape)
        val map = when {
            dedicatedMap -> arranged[1].let { Area(it.x, it.y, it.w, it.h) }
            trackVisible -> arranged.firstOrNull()?.let(::logoMapOver) ?: empty
            else -> empty
        }
        val slots = if (dedicatedMap) arranged.filterIndexed { index, _ -> index != 1 } else arranged
        return CombinedOverlayPlan(slots, feeds, tower, tower, map, false)
    }

    /** Dock is a presentation region, not a video feed. Narrow screens reserve a lower band. */
    internal fun radioDock(width: Float, height: Float, share: Float): Pair<Area, Area> {
        val fraction = RadioUiPolicy.dockShare(share)
        return if (width > height) {
            val panel = width * fraction
            Area(0f, 0f, width - panel, height) to Area(width - panel, 0f, panel, height)
        } else {
            val panel = height * fraction
            Area(0f, 0f, width, height - panel) to Area(0f, height - panel, width, panel)
        }
    }

    /** Resume geometry is normalized against the full canvas, not the dock-reduced viewport. */
    internal fun restoredSlotsFit(slots: List<Slot>, area: Area, obstacles: List<Area>): Boolean =
        slots.isNotEmpty() && slots.all { slot ->
            slot.x.isFinite() && slot.y.isFinite() && slot.w.isFinite() && slot.w > 0f &&
                slot.x >= area.x - 0.5f && slot.y >= area.y - 0.5f &&
                slot.x + slot.w <= area.x + area.w + 0.5f &&
                slot.y + slot.h <= area.y + area.h + 0.5f &&
                obstacles.none { it.overlaps(slot) }
        }

    /** Named layouts keep exact geometry unless a newly active reservation would overlap it. */
    internal fun savedSlotsFit(slots: List<Slot>, width: Float, height: Float,
                               radio: Area?, tower: Area?, dedicatedMap: Area?): Boolean =
        slots.all { slot ->
            slot.w > 0f && slot.x >= -0.5f && slot.y >= -0.5f &&
                slot.x + slot.w <= width + 0.5f && slot.y + slot.h <= height + 0.5f &&
                radio?.overlaps(slot) != true && tower?.overlaps(slot) != true &&
                dedicatedMap?.overlaps(slot) != true
        }

    private fun featured(n: Int, width: Float, height: Float): List<Slot> {
        val others = n - 1
        val maxMain = min(width, height * 16f / 9f)
        var best: List<Slot>? = null
        var bestScore = 0f

        var f = 1f
        while (f >= 0.5f) {
            val mainW = maxMain * f
            val mainH = mainW * 9f / 16f

            // Strip below the main tile.
            val below = bestFit(others, width, height - mainH)
            if (below.w >= mainW * 0.25f) {
                val stripH = below.rows * below.w * 9f / 16f
                val top = (height - mainH - stripH) / 2
                val slots = listOf(Slot((width - mainW) / 2, top, mainW)) +
                    grid(others, 0f, top + mainH, width, stripH, center = false)
                val score = score(mainW, others, below.w)
                if (score > bestScore) { bestScore = score; best = slots }
            }

            // Strip to the right of the main tile.
            val right = bestFit(others, width - mainW, height)
            if (right.w >= mainW * 0.25f) {
                val left = (width - mainW - right.cols * right.w) / 2
                val slots = listOf(Slot(left, (height - mainH) / 2, mainW)) +
                    grid(others, left + mainW, 0f, right.cols * right.w, height, center = true)
                val score = score(mainW, others, right.w)
                if (score > bestScore) { bestScore = score; best = slots }
            }
            f -= 0.02f
        }
        return best ?: grid(n, 0f, 0f, width, height, center = true)
    }

    /** Total picture area; all actual video pixels count. */
    private fun score(mainW: Float, others: Int, otherW: Float) =
        mainW * mainW + others * otherW * otherW

    class Arrangement(val slots: List<Slot>, val map: Area?)

    /** Reserve one predictable, non-overlapping map band; one preset solve, no gap search. */
    private fun reservedF1Map(mode: LayoutMode, n: Int, width: Float, height: Float, landscape: Boolean,
                              visibleOnboards: Int = n - 1): Arrangement {
        val videoWidth = if (landscape) width * 0.75f else width
        val videoHeight = if (landscape) height else height * 0.75f
        val map = if (landscape) Area(videoWidth, 0f, width - videoWidth, height)
            else Area(0f, videoHeight, width, height - videoHeight)
        val slots = if (mode.adaptiveRail)
            cameraRail(mode, n, videoWidth, videoHeight, false, visibleOnboards).slots
        else place(mode, n, videoWidth, videoHeight, landscape)
        return Arrangement(slots, map)
    }

    /**
     * Tiles plus room for the track map. Tries the plain layout (map in whatever gap is left) and
     * layouts squeezed to leave a band at the bottom or right, and keeps the one showing the most
     * picture, counting map area the same as video area.
     */
    fun withMap(mode: LayoutMode, n: Int, width: Float, height: Float): Arrangement {
        // An explicitly reserved F1 map is different from a small logo overlay.
        // Give it a real band, rather than accepting a thin leftover gap or running
        // nine expensive free-rectangle searches. The map gets 25% of the canvas
        // and all selected video feeds retain their aspect ratio and preset.
        if (mode.isF1Style) return reservedF1Map(mode, n, width, height, width > height)
        val minSide = min(width, height) * 0.22f
        fun score(slots: List<Slot>, map: Area?) =
            slots.sumOf { (it.w * it.h).toDouble() } + (map?.let { (it.w * it.h).toDouble() } ?: 0.0)

        fun arrange(slots: List<Slot>): Arrangement {
            val map = if (n == 1) freeAreas(slots, width, height).firstOrNull {
                min(it.w, it.h) >= minSide
            } else largestFree(slots, width, height)
            return Arrangement(slots, map)
        }

        val candidates = mutableListOf(arrange(place(mode, n, width, height)))
        if (n == 1) {
            // The picture and map must separate on at least one axis. Allow
            // a small rounding margin so the fitted band still meets minSide.
            val band = minSide + 0.001f
            candidates += arrange(place(mode, n, (width - band).coerceAtLeast(0f), height))
            candidates += arrange(place(mode, n, width, (height - band).coerceAtLeast(0f)))
        }
        for (fraction in listOf(0.25f, 0.3f, 0.35f, 0.4f)) {
            candidates += arrange(place(mode, n, width, height * (1 - fraction), width > height))
            candidates += arrange(place(mode, n, width * (1 - fraction), height, width > height))
        }
        return candidates
            .filter { it.map != null && min(it.map.w, it.map.h) >= minSide }
            .maxByOrNull { if (n == 1) it.slots.single().w.toDouble() else score(it.slots, it.map) }
            ?: candidates.first()
    }

    /**
     * Finds an arrangement that leaves a real rectangle for the timing tower and, when requested,
     * a separate rectangle for the track map. The tower keeps its requested dimensions; the map
     * gets the largest remaining free rectangle. This is the rectangular counterpart of [withMap].
     */
    fun withOverlays(
        mode: LayoutMode,
        n: Int,
        width: Float,
        height: Float,
        towerWidth: Float,
        towerHeight: Float,
        mapMinSide: Float? = null,
        preferredTower: Area? = null,
    ): OverlayArrangement {
        val panelW = towerWidth.coerceIn(1f, width)
        val panelH = towerHeight.coerceIn(1f, height)
        val minMapSide = mapMinSide?.coerceAtMost(min(width, height))
        val candidates = mutableListOf<List<Slot>>()
        candidates += place(mode, n, width, height)
        // Exact bands give the tower predictable room at the right or bottom edge.
        candidates += place(mode, n, (width - panelW).coerceAtLeast(1f), height, width > height)
        candidates += place(mode, n, width, (height - panelH).coerceAtLeast(1f), width > height)
        if (minMapSide != null) {
            // Leave a second, non-overlapping band for the map as well.
            candidates += place(mode, n, (width - panelW).coerceAtLeast(1f), (height - minMapSide).coerceAtLeast(1f), width > height)
            candidates += place(mode, n, (width - minMapSide).coerceAtLeast(1f), (height - panelH).coerceAtLeast(1f), width > height)
            candidates += place(mode, n, (width - panelW).coerceAtLeast(1f), (height - panelH).coerceAtLeast(1f), width > height)
        }
        for (fraction in listOf(0.25f, 0.3f, 0.35f, 0.4f, 0.45f, 0.5f, 0.55f, 0.6f, 0.65f, 0.7f)) {
            candidates += place(mode, n, width, height * (1f - fraction), width > height)
            candidates += place(mode, n, width * (1f - fraction), height, width > height)
        }

        if (preferredTower != null) {
            val (x, y, w, h) = preferredTower
            listOf(Area(0f, 0f, x, height), Area(x + w, 0f, width - x - w, height),
                Area(0f, 0f, width, y), Area(0f, y + h, width, height - y - h))
                .filter { it.w > 1f && it.h > 1f }
                .forEach { band ->
                    candidates += place(mode, n, band.w, band.h, width > height).map { Slot(it.x + band.x, it.y + band.y, it.w) }
                }
        }
        var bestKeepsTower = false
        var best: OverlayArrangement? = null
        var bestScore = Double.NEGATIVE_INFINITY
        candidates.forEach { slots ->
            val free = freeAreas(slots, width, height)
            free.filter { it.w >= panelW && it.h >= panelH }.forEach gapLoop@ { gap ->
                val preferred = preferredTower?.takeIf {
                    it.x >= gap.x && it.y >= gap.y && it.x + it.w <= gap.x + gap.w && it.y + it.h <= gap.y + gap.h
                }
                val tower = preferred ?: Area(gap.x, gap.y, panelW, panelH)
                val map = if (minMapSide == null) null else free
                    .filter { area ->
                        area.w >= minMapSide && area.h >= minMapSide && !area.overlaps(tower)
                    }
                    .maxByOrNull { it.w.toDouble() * it.h }
                if (minMapSide != null && map == null) return@gapLoop
                val picture = slots.sumOf { (it.w * it.h).toDouble() }
                val score = if (n == 1) picture
                    else picture + panelW.toDouble() * panelH + (map?.let { it.w.toDouble() * it.h } ?: 0.0)
                if (preferred != null && !bestKeepsTower || (preferred != null) == bestKeepsTower && score > bestScore) {
                    bestKeepsTower = preferred != null
                    bestScore = score
                    best = OverlayArrangement(slots, tower, map)
                }
            }
        }
        return best ?: OverlayArrangement(place(mode, n, width, height), null, null)
    }

    /** Every empty axis-aligned rectangle formed by tile edges, largest first. */
    private fun freeAreas(slots: List<Slot>, width: Float, height: Float): List<Area> {
        val xs = (listOf(0f, width) + slots.flatMap { listOf(it.x, it.x + it.w) })
            .map { it.coerceIn(0f, width) }.distinct().sorted()
        val ys = (listOf(0f, height) + slots.flatMap { listOf(it.y, it.y + it.h) })
            .map { it.coerceIn(0f, height) }.distinct().sorted()
        val result = mutableListOf<Area>()
        for (i in xs.indices) for (j in i + 1 until xs.size) for (k in ys.indices) for (l in k + 1 until ys.size) {
            val area = Area(xs[i], ys[k], xs[j] - xs[i], ys[l] - ys[k])
            if (area.w <= 0f || area.h <= 0f) continue
            if (slots.none { area.overlaps(it) }) result += area
        }
        return result.distinctBy { listOf(it.x, it.y, it.w, it.h) }
            .sortedByDescending { it.w.toDouble() * it.h }
    }

    /**
     * The biggest empty rectangle left between the tiles, for the map. Candidate edges are the
     * area's edges and every tile edge; with at most four tiles that's a small search.
     */
    fun largestFree(slots: List<Slot>, width: Float, height: Float): Area? {
        val xs = (listOf(0f, width) + slots.flatMap { listOf(it.x, it.x + it.w) })
            .map { it.coerceIn(0f, width) }.distinct().sorted()
        val ys = (listOf(0f, height) + slots.flatMap { listOf(it.y, it.y + it.h) })
            .map { it.coerceIn(0f, height) }.distinct().sorted()
        var best: Area? = null
        for (i in xs.indices) for (j in i + 1 until xs.size) for (k in ys.indices) for (l in k + 1 until ys.size) {
            val area = Area(xs[i], ys[k], xs[j] - xs[i], ys[l] - ys[k])
            if (area.w * area.h <= (best?.let { it.w * it.h } ?: 0f)) continue
            if (slots.none { area.overlaps(it) }) best = area
        }
        return best
    }
}

data class OverlayArrangement(val slots: List<Slot>, val tower: Area?, val map: Area?)

data class Area(val x: Float, val y: Float, val w: Float, val h: Float) {
    fun overlaps(s: Slot) = x < s.x + s.w - 1 && s.x < x + w - 1 && y < s.y + s.h - 1 && s.y < y + h - 1
    fun overlaps(other: Area) = x < other.x + other.w - 1 && other.x < x + w - 1 &&
        y < other.y + other.h - 1 && other.y < y + h - 1
}

internal enum class TowerEdit { MOVE, HEIGHT, SIZE }

/** Resizing can grow back into the workspace when the panel is already against an edge. */
internal fun Area.adjustTower(
    edit: TowerEdit, dx: Float, dy: Float, bounds: Area,
    minWidth: Float, minHeight: Float, maxWidth: Float, maxHeight: Float,
): Area {
    val width = (w + if (edit == TowerEdit.SIZE) dx else 0f).coerceIn(minWidth, maxWidth)
    val height = (h + if (edit != TowerEdit.MOVE) dy else 0f).coerceIn(minHeight, maxHeight)
    val left = (x + if (edit == TowerEdit.MOVE) dx else 0f)
        .coerceIn(bounds.x, (bounds.x + bounds.w - width).coerceAtLeast(bounds.x))
    val top = (y + if (edit == TowerEdit.MOVE) dy else 0f)
        .coerceIn(bounds.y, (bounds.y + bounds.h - height).coerceAtLeast(bounds.y))
    return Area(left, top, width, height)
}

/** Pure policies shared by the viewer and JVM regression tests. */
internal object RadioUiPolicy {
    fun clipKey(sessionBase: String, path: String): String = sessionBase + path
    fun dockShare(value: Float): Float = if (value.isFinite()) value.coerceIn(0.16f, 0.42f) else 0.25f
    fun <T> heardCount(clips: List<T>, now: Long, timestamp: (T) -> Long): Int {
        // Timing publishes chronologically ordered clips. No prefix copy or retained second list.
        var low = 0
        var high = clips.size
        while (low < high) {
            val middle = low + (high - low) / 2
            if (timestamp(clips[middle]) <= now) low = middle + 1 else high = middle
        }
        return low
    }
    fun newestIndex(heard: Int, displayedIndex: Int): Int {
        require(displayedIndex in 0 until heard)
        return heard - 1 - displayedIndex
    }
    fun <T> nearestEligible(clips: List<T>, now: Long, timestamp: (T) -> Long, eligible: (T) -> Boolean): T? {
        var best: T? = null
        var distance = Long.MAX_VALUE
        for (clip in clips) if (eligible(clip)) {
            val next = kotlin.math.abs(timestamp(clip) - now)
            if (next < distance) { best = clip; distance = next }
        }
        return best
    }
}
