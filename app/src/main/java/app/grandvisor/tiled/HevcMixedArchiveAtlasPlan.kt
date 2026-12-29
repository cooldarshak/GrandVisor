package app.grandvisor.tiled

/** A source picture occupies a contiguous block of *coded* HEVC tiles. Missing atlas
 * cells repeat an independent source tile; no decoded pixels or extra video player are used. */
internal object HevcMixedArchiveAtlasPlan {
    const val MAX_CLEAR_FEEDS = 10
    data class Source(
        val vps: HevcParameterSets.VpsMetadata,
        val sps: HevcParameterSets.SpsMetadata,
        val pps: HevcParameterSets.PpsMetadata,
        val advertisedAverageBitrate: Int? = null,
    )

    data class SourceRect(val x: Int, val y: Int, val width: Int, val height: Int)

    /** SPS crop offsets are in chroma-dependent units, not coded pixels. */
    internal fun visibleRect(x: Int, y: Int, sps: HevcParameterSets.SpsMetadata): SourceRect {
        val unitX = if (!sps.separateColourPlane && sps.chromaFormatIdc in 1..2) 2 else 1
        val unitY = if (!sps.separateColourPlane && sps.chromaFormatIdc == 1) 2 else 1
        val left = Math.multiplyExact(sps.conformanceWindowLeft, unitX)
        val right = Math.multiplyExact(sps.conformanceWindowRight, unitX)
        val top = Math.multiplyExact(sps.conformanceWindowTop, unitY)
        val bottom = Math.multiplyExact(sps.conformanceWindowBottom, unitY)
        require(x >= 0 && y >= 0 && minOf(left, right, top, bottom) >= 0 &&
            sps.displayWidth > 0 && sps.displayHeight > 0 &&
            left.toLong() + sps.displayWidth + right == sps.width.toLong() &&
            top.toLong() + sps.displayHeight + bottom == sps.height.toLong()) {
            "Invalid source conformance window"
        }
        return SourceRect(Math.addExact(x, left), Math.addExact(y, top),
            sps.displayWidth, sps.displayHeight)
    }
    data class Plan(
        val grid: HevcOutputGridDimensions,
        val cells: List<HevcTizenGridComposer.CellSelection>,
        val sourceRects: List<SourceRect>,
        val codedWidth: Int,
        val codedHeight: Int,
        val evaluatedShapes: Int = 0,
        val rejectedGridValidations: Int = 0,
        val searchBudgetLimited: Boolean = false,
        val rejectedDecoderCapabilities: Int = 0,
        val smallestAreaProven: Boolean = false,
        val rectangleLowerBoundPixels: Long? = null,
        val searchNodes: Long = 0L,
        val fillerSlots: List<Int> = emptyList(), // raster slots not occupied by a selected picture
    )

    // Numeric placement only. Never retain tracks, grants, codec buffers,
    // parameter sets, output capability or a protected session between edits.
    private data class Shape(val width:Int,val height:Int,val columns:List<Int>,val rows:List<Int>)
    private data class Key(val sources:List<Shape>,val order:List<Int>,val ctb:Int,val maxW:Int,val maxH:Int)
    private val templates=LinkedHashMap<Key,Plan>(12,0.75f,true)

    private data class Tile(val feed: Int, val index: Int, val col: Int, val row: Int,
                            val ctbsWide: Int, val ctbsHigh: Int, val pixelsWide: Int, val pixelsHigh: Int,
                            val sourceCell: HevcSourceCellSelection)
    private data class FeedTiles(val cols: Int, val rows: Int, val tiles: List<Tile>)

    /** Returns null if the actual SPS/PPS partitions cannot form one conforming tiled picture.
     * Mixed quality is supported only when the bitstream geometry permits lossless stitching. */
    fun choose(sources: List<Source>, maximumWidth: Int = 4096,
               maximumHeight: Int = HevcArchiveAtlasPlan.MAX_CODED_HEIGHT,
               checkCancelled: (() -> Unit)? = null,
               outputEligible: (Int, Int) -> Boolean = { _, _ -> true }): Plan? {
        checkCancelled?.invoke()
        if (sources.size !in 1..MAX_CLEAR_FEEDS || maximumWidth <= 0 || maximumHeight <= 0) return null
        // A 3×3 programme, three 2×2 onboards and two 1×1 onboards
        // occupy 23 cells but need a 5×5 output. Count filler against the
        // same 32-cell ceiling as a nine-camera scene. Never relax codec,
        // picture or reference validation to accommodate another feed.
        val maximumCells = 32
        val ctb = sources.first().sps.ctbSize
        if (ctb <= 0 || sources.any { it.sps.ctbSize != ctb }) return null
        val all = sources.mapIndexed { index, source ->
            val cols = source.pps.tileColumnWidthsInCtbs ?: return null
            val rows = source.pps.tileRowHeightsInCtbs ?: return null
            // Reject over-budget source grids before expanding the PPS into tile objects.
            if (cols.size.toLong() * rows.size > maximumCells) return null
            if (cols.isEmpty() || rows.isEmpty() || cols.any { it <= 0 } || rows.any { it <= 0 } ||
                cols.sum() != source.sps.picWidthInCtbs || rows.sum() != source.sps.picHeightInCtbs) return null
            val picture = HevcSourcePicture(HevcSourceFeedIdentity("source-$index"),
                HevcSourcePictureGeometry.from(source.sps), HevcSourceParameterSets(source.vps, source.sps, source.pps))
            val colOrigins = offsets(cols)
            val rowOrigins = offsets(rows)
            FeedTiles(cols.size, rows.size, rows.flatMapIndexed { row, high ->
                cols.mapIndexed { col, wide ->
                    val x = colOrigins[col] * ctb
                    val y = rowOrigins[row] * ctb
                    val selection = HevcSourceCellSelection(picture, x / ctb, y / ctb, wide, high)
                    Tile(index, row * cols.size + col, col, row, wide, high,
                        minOf(wide * ctb, source.sps.width - x),
                        minOf(high * ctb, source.sps.height - y), selection)
                }
            })
        }
        if (all.sumOf { it.tiles.size } > maximumCells) return null
        val availableTiles = all.flatMap { it.tiles }
        // Every tile must be independently decodable and share the coding tools of the
        // output PPS. Source dimensions and source tile counts may differ.
        val anchor = all.first().tiles.first().sourceCell
        if (availableTiles.any {
            !HevcSourceCellCompatibility.compareCodingParameters(anchor, it.sourceCell).compatible
        }) return null
        // Only compare complete sets of known rates. For geometrically valid
        // fillers the destination area is fixed, so rank by bits per coded pixel.
        // The manifest rates are immutable for this plan, including after seeks.
        val fillerTiles = if (sources.all { (it.advertisedAverageBitrate ?: 0) > 0 }) {
            availableTiles.sortedBy { tile ->
                val source = sources[tile.feed]
                requireNotNull(source.advertisedAverageBitrate).toDouble() /
                    (source.sps.width.toLong() * source.sps.height)
            }
        } else availableTiles
        val templateKey=Key(sources.map { source ->
            Shape(source.sps.width,source.sps.height,requireNotNull(source.pps.tileColumnWidthsInCtbs).toList(),
                requireNotNull(source.pps.tileRowHeightsInCtbs).toList())
        },fillerTiles.map { it.feed },ctb,maximumWidth,maximumHeight)
        val template=synchronized(templates) { templates[templateKey] }
        if (template!=null) {
            // Re-run ordinary output validation against this camera and device.
            // A matching tile shape alone cannot qualify a new source.
            val actual=template.cells.mapIndexed { slot, cell ->
                HevcOutputCellPlacement(all[cell.feedIndex].tiles[cell.sourceTileIndex].sourceCell,
                    slot % template.grid.columns,slot / template.grid.columns)
            }
            val checked=HevcOutputGridValidator.validate(template.grid,actual)
            if (checked.compatible && checked.geometry?.codedWidth==template.codedWidth &&
                checked.geometry?.codedHeight==template.codedHeight && outputEligible(template.codedWidth,template.codedHeight)) {
                val rects=all.indices.map { feed ->
                    val origin=template.cells.indices.first { slot -> slot !in template.fillerSlots &&
                        template.cells[slot].feedIndex==feed && template.cells[slot].sourceTileIndex==0 }
                    val x=origin % template.grid.columns
                    val y=origin / template.grid.columns
                    val px=(0 until x).sumOf { i -> template.cells[i].let { all[it.feedIndex].tiles[it.sourceTileIndex].pixelsWide } }
                    val py=(0 until y).sumOf { i -> template.cells[i*template.grid.columns].let { all[it.feedIndex].tiles[it.sourceTileIndex].pixelsHigh } }
                    visibleRect(px,py,sources[feed].sps)
                }
                checkCancelled?.invoke()
                if (app.grandvisor.DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                    "A7_LAYOUT result=REUSED feeds=${sources.size} width=${template.codedWidth} height=${template.codedHeight}")
                return template.copy(sourceRects=rects)
            }
        }
        val unit = availableTiles.first()
        val sameCell = availableTiles.all { it.ctbsWide == unit.ctbsWide && it.ctbsHigh == unit.ctbsHigh &&
            it.pixelsWide == unit.ctbsWide * ctb && it.pixelsHigh == unit.ctbsHigh * ctb }
        // A small onboard early in source order can consume the entire
        // search budget before the six larger pictures find a rectangle.
        // Place larger blocks first but leave cell and crop IDs in source order.
        val order = if (sameCell && sources.size >= 5)
            all.indices.sortedByDescending { all[it].tiles.size }.toIntArray()
        else IntArray(all.size) { it }
        val minimumCells = all.sumOf { it.tiles.size }
        val minimumColumns = all.maxOf { it.cols }
        val minimumRows = all.maxOf { it.rows }
        // Bounds for the remaining unplaced feeds are used at every recursive
        // node. Precompute them rather than allocating all.drop(index) lists.
        val remainingColumns = IntArray(all.size + 1)
        val remainingRows = IntArray(all.size + 1)
        for (i in all.indices.reversed()) {
            remainingColumns[i] = remainingColumns[i + 1] + all[order[i]].cols
            remainingRows[i] = remainingRows[i + 1] + all[order[i]].rows
        }
        // Every output row and column must be established by a real source tile;
        // the filler may repeat a tile only after that geometry is known.
        val maximumColumns = minOf(8, maximumWidth / ctb, all.sumOf { it.cols })
        val maximumRows = minOf(8, maximumHeight / ctb, all.sumOf { it.rows })
        val candidates = (minimumColumns..maximumColumns).flatMap { columns ->
            (minimumRows..maximumRows).mapNotNull { rows ->
                if (columns * rows !in minimumCells..maximumCells) null else columns to rows
            }
        }.sortedWith(compareBy<Pair<Int, Int>> { it.first * it.second }.thenBy { it.first })

        // Cell count alone is not a proxy for HEVC decoder workload. A tall,
        // narrow valid grid can contain far more coded pixels than a wider one.
        // Keep the existing bounded search per shape, but compare the *actual*
        // validated coded picture areas before choosing the output atlas.
        var best: Plan? = null
        var bestArea = Long.MAX_VALUE
        var evaluatedShapes = 0
        var rejectedGridValidations = 0
        var searchBudgetLimited = false
        var rejectedDecoderCapabilities = 0
        var searchNodes = 0L
        // Hardware capability queries can be expensive. A coded size has one
        // deterministic eligibility answer for this composition epoch.
        val capabilityBySize = HashMap<Pair<Int, Int>, Boolean>()
        val sourceAreaLowerBound = sources.sumOf {
            it.sps.width.toLong() * it.sps.height.toLong()
        }
        val rectangleLowerBound = HevcRectangleAreaBound.minimum(
            IntArray(sources.size) { sources[it].sps.width },
            IntArray(sources.size) { sources[it].sps.height }, maximumWidth, maximumHeight)
        val stopArea = rectangleLowerBound ?: sourceAreaLowerBound
        for ((columns, rows) in candidates) {
            checkCancelled?.invoke()
            if (sameCell) {
                val width = columns.toLong() * unit.pixelsWide
                val height = rows.toLong() * unit.pixelsHigh
                if (width > maximumWidth || height > maximumHeight) continue
                if (width * height >= bestArea) break
            }
            evaluatedShapes++
            val placed = arrayOfNulls<Tile>(columns * rows)
            val rowCtbs = IntArray(rows)
            val colCtbs = IntArray(columns)
            val rowPixels = IntArray(rows)
            val colPixels = IntArray(columns)
            val originX = IntArray(sources.size) { -1 }
            val originY = IntArray(sources.size) { -1 }
            var attempts = 0
            fun valid(tile: Tile, x: Int, y: Int): Boolean =
                (x == columns - 1 || tile.pixelsWide == tile.ctbsWide * ctb) &&
                    (y == rows - 1 || tile.pixelsHigh == tile.ctbsHigh * ctb) &&
                    (colCtbs[x] == 0 || colCtbs[x] == tile.ctbsWide) &&
                    (rowCtbs[y] == 0 || rowCtbs[y] == tile.ctbsHigh) &&
                    (colPixels[x] == 0 || colPixels[x] == tile.pixelsWide) &&
                    (rowPixels[y] == 0 || rowPixels[y] == tile.pixelsHigh)

            fun finish(): Plan? {
                if (rowCtbs.any { it == 0 } || colCtbs.any { it == 0 }) return null
                val width = colPixels.sum()
                val height = rowPixels.sum()
                if (width > maximumWidth || height > maximumHeight) return null
                val complete = placed.mapIndexed { slot, tile ->
                    tile ?: fillerTiles.firstOrNull { valid(it, slot % columns, slot / columns) } ?: return null
                }
                val grid = HevcOutputGridDimensions(columns, rows)
                val selected = complete.mapIndexed { slot, tile ->
                    HevcTizenGridComposer.CellSelection(tile.feed, tile.index, slot % columns, slot / columns)
                }
                val checked = HevcOutputGridValidator.validate(grid, complete.mapIndexed { slot, tile ->
                    HevcOutputCellPlacement(tile.sourceCell, slot % columns, slot / columns)
                })
                if (!checked.compatible || checked.geometry == null ||
                    checked.geometry.codedWidth != width || checked.geometry.codedHeight != height) {
                    rejectedGridValidations++
                    return null
                }
                if (!capabilityBySize.getOrPut(width to height) { outputEligible(width, height) }) {
                    rejectedDecoderCapabilities++
                    return null
                }
                val colOrigins = offsets(colCtbs.asList())
                val rowOrigins = offsets(rowCtbs.asList())
                val rects = sources.indices.map { feed ->
                    val x = originX[feed]
                    val y = originY[feed]
                    if (x < 0 || y < 0) return null
                    visibleRect(colOrigins[x] * ctb, rowOrigins[y] * ctb, sources[feed].sps)
                }
                return Plan(grid, selected, rects, width, height,
                    fillerSlots = placed.indices.filter { placed[it] == null })
            }

            fun search(index: Int, width: Int, height: Int, freeColumns: Int, freeRows: Int) {
                if (bestArea == stopArea || sameCell && best != null) return
                if (++attempts > 50_000) return
                if (attempts and 255 == 0) checkCancelled?.invoke()
                // Every occupied row/column has fixed coded dimensions; any
                // remaining source placements can only increase this area.
                val occupiedArea = width.toLong() * height.toLong()
                if (occupiedArea >= bestArea) return
                if (freeColumns > remainingColumns[index] || freeRows > remainingRows[index]) return
                if (index == all.size) {
                    finish()?.let { plan ->
                        val area = plan.codedWidth.toLong() * plan.codedHeight.toLong()
                        if (area < bestArea) {
                            best = plan
                            bestArea = area
                        }
                    }
                    return
                }
                val sourceIndex = order[index]
                val feed = all[sourceIndex]
                for (top in 0..rows - feed.rows) for (left in 0..columns - feed.cols) {
                    if (feed.tiles.any { tile ->
                        val x = left + tile.col; val y = top + tile.row
                        placed[y * columns + x] != null || !valid(tile, x, y)
                    }) continue
                    // At most eight rows and eight columns. Use a scalar mask
                    // rather than allocating a list and boxed integers per search node.
                    var changed = 0
                    var nextWidth = width
                    var nextHeight = height
                    var nextFreeColumns = freeColumns
                    var nextFreeRows = freeRows
                    feed.tiles.forEach { tile ->
                        val x = left + tile.col; val y = top + tile.row
                        placed[y * columns + x] = tile
                        if (colCtbs[x] == 0) {
                            colCtbs[x] = tile.ctbsWide; colPixels[x] = tile.pixelsWide
                            changed = changed or (1 shl x)
                            nextWidth += tile.pixelsWide; nextFreeColumns--
                        }
                        if (rowCtbs[y] == 0) {
                            rowCtbs[y] = tile.ctbsHigh; rowPixels[y] = tile.pixelsHigh
                            changed = changed or (1 shl (columns + y))
                            nextHeight += tile.pixelsHigh; nextFreeRows--
                        }
                    }
                    originX[sourceIndex] = left
                    originY[sourceIndex] = top
                    search(index + 1, nextWidth, nextHeight, nextFreeColumns, nextFreeRows)
                    originX[sourceIndex] = -1
                    originY[sourceIndex] = -1
                    feed.tiles.forEach { tile -> placed[(top + tile.row) * columns + left + tile.col] = null }
                    for (changedIndex in 0 until columns + rows) {
                        if (changed and (1 shl changedIndex) == 0) continue
                        if (changedIndex < columns) { colCtbs[changedIndex] = 0; colPixels[changedIndex] = 0 }
                        else { rowCtbs[changedIndex - columns] = 0; rowPixels[changedIndex - columns] = 0 }
                    }
                    // Only stop after the ordinary legal-grid and device checks
                    // accepted a plan. No later strictly smaller area can exist;
                    // equal-area alternatives were never chosen by this traversal.
                    if (bestArea == stopArea || sameCell && best != null || attempts > 50_000) return
                }
            }
            search(0, 0, 0, columns, rows)
            searchNodes += attempts.toLong()
            if (attempts > 50_000) searchBudgetLimited = true
            if (bestArea == stopArea) break
        }
        checkCancelled?.invoke()
        return best?.copy(evaluatedShapes = evaluatedShapes,
            rejectedGridValidations = rejectedGridValidations,
            searchBudgetLimited = searchBudgetLimited,
            rejectedDecoderCapabilities = rejectedDecoderCapabilities,
            // Bounded search and mathematical lower-bound equality are
            // distinct evidence. Do not claim an unproven minimum.
            smallestAreaProven = !searchBudgetLimited || bestArea == sourceAreaLowerBound || bestArea == rectangleLowerBound,
            rectangleLowerBoundPixels = rectangleLowerBound,
            searchNodes = searchNodes)?.also { chosen ->
            // Do not cache a compromise forced by a previous decoder.
            if (rejectedDecoderCapabilities==0 && !searchBudgetLimited) synchronized(templates) {
                if (templates.size>=12 && templateKey !in templates) templates.remove(templates.keys.first())
                templates[templateKey]=chosen
            }
        }
    }

    private fun offsets(widths: List<Int>): IntArray = IntArray(widths.size).also { result ->
        var at = 0
        widths.forEachIndexed { i, size ->
            result[i] = at
            at += size
        }
    }
}
