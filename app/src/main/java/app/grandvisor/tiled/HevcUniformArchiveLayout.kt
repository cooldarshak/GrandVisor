package app.grandvisor.tiled

/** The uniform baseline and smaller candidate must use the exact same feed/row
 * mapping as the existing writer. This is a source-grid feasibility check,
 * not sample-level conformance or selected decoder acceptance. */
internal object HevcUniformArchiveLayout {
    data class Candidate(val atlas: HevcArchiveAtlasPlan, val grid: HevcOutputGridDimensions,
                         val cells: List<HevcTizenGridComposer.CellSelection>,
                         val geometry: HevcOutputPictureGeometry)

    fun cells(atlas: HevcArchiveAtlasPlan, feeds: Int, columns: Int,
              rows: Int): List<HevcTizenGridComposer.CellSelection> {
        require(feeds in 1..256 && columns in 1..256 && rows in 1..256 &&
            atlas.columns in 1..256 && atlas.rows in 1..256 && atlas.columns.toLong() * atlas.rows >= feeds)
        val count = atlas.columns.toLong() * atlas.rows * columns * rows
        require(count in 1..256L)
        return (0 until atlas.columns * atlas.rows).flatMap { slot ->
            val feed = slot.coerceAtMost(feeds - 1)
            (0 until rows).flatMap { row -> (0 until columns).map { column ->
                HevcTizenGridComposer.CellSelection(feed, row * columns + column,
                    (slot % atlas.columns) * columns + column,
                    (slot / atlas.columns) * rows + row)
            } }
        }
    }

    /** No production caller may use a candidate without an independently
     * admitted exact selected decoder and sample-level compatibility. The
     * callback receives only a successfully validated actual source grid. */
    fun candidate(sources: List<HevcMixedArchiveAtlasPlan.Source>, maxWidth: Int, maxHeight: Int,
                  admitted: (Candidate) -> Boolean): Candidate? {
        if (sources.size !in 2..8) return null
        val first = sources.first()
        val columns = if (first.pps.tilesEnabled) first.pps.numTileColumns else 1
        val rows = if (first.pps.tilesEnabled) first.pps.numTileRows else 1
        if (columns <= 0 || rows <= 0 || columns.toLong()*rows > 256L) return null
        // A uniform plan requires identical coded/display geometry and tile
        // partition shapes; the mixed planner owns all other legal cases.
        if (sources.any {
                it.sps.width != first.sps.width || it.sps.height != first.sps.height ||
                    it.sps.displayWidth != first.sps.displayWidth ||
                    it.sps.displayHeight != first.sps.displayHeight ||
                    it.pps.tileColumnWidthsInCtbs != first.pps.tileColumnWidthsInCtbs ||
                    it.pps.tileRowHeightsInCtbs != first.pps.tileRowHeightsInCtbs
            }) return null
        val sourceCells = sources.mapIndexed { index, source ->
            val widths = source.pps.tileColumnWidthsInCtbs ?: return null
            val heights = source.pps.tileRowHeightsInCtbs ?: return null
            if (widths.size != columns || heights.size != rows ||
                widths.any { it <= 0 } || heights.any { it <= 0 } ||
                widths.sumOf { it.toLong() } != source.sps.picWidthInCtbs.toLong() ||
                heights.sumOf { it.toLong() } != source.sps.picHeightInCtbs.toLong()) return null
            val picture = HevcSourcePicture(HevcSourceFeedIdentity("source-$index"),
                HevcSourcePictureGeometry.from(source.sps),
                HevcSourceParameterSets(source.vps,source.sps,source.pps))
            heights.flatMapIndexed { y,h -> widths.mapIndexed { x,w ->
                HevcSourceCellSelection(picture,widths.take(x).sum(),heights.take(y).sum(),w,h)
            } }
        }
        var selected: Candidate? = null
        HevcArchiveAtlasPlan.smallerCandidate(sources.size,first.sps.width,first.sps.height,maxWidth,maxHeight) { atlas,w,h ->
            if (atlas.columns.toLong()*atlas.rows*columns*rows > 256L) false else {
                val mapping = cells(atlas,sources.size,columns,rows)
                val grid = HevcOutputGridDimensions(atlas.columns*columns,atlas.rows*rows)
                val checked = HevcOutputGridValidator.validate(grid,mapping.map {
                    HevcOutputCellPlacement(sourceCells[it.feedIndex][it.sourceTileIndex],it.outputColumn,it.outputRow)
                })
                val geometry = checked.geometry
                if (!checked.compatible || geometry == null ||
                    geometry.codedWidth != w || geometry.codedHeight != h) false
                else Candidate(atlas,grid,mapping,geometry).let {
                    if (admitted(it)) { selected = it; true } else false
                }
            }
        }
        return selected
    }
}
