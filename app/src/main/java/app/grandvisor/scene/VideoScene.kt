package app.grandvisor.scene

/** Logical video windows. Sources refer to the fixed encoded atlas order, never layout order. */
data class VideoWindow(val id: Int, val source: Int, val x: Float, val y: Float,
                       val width: Float, val height: Float, val z: Float)

/** Pixel-space crop of one independently encoded source in a possibly mixed-size atlas. */
data class VideoSourceRect(val x: Int, val y: Int, val width: Int, val height: Int)

data class VideoScene(val width: Float, val height: Float, val atlasWidth: Int,
                      val atlasHeight: Int, val sources: Int, val windows: List<VideoWindow>,
                      val atlasColumns: Int = sources, val sourceCodedWidth: Int = atlasWidth / atlasColumns.coerceAtLeast(1),
                      val sourceCodedHeight: Int = atlasHeight, val sourceDisplayWidth: Int = sourceCodedWidth,
                      val sourceDisplayHeight: Int = sourceCodedHeight,
                      val sourceRects: List<VideoSourceRect> = emptyList(),
                      val sourceFrameRate: Double = 0.0,
                      val atlasGeneration: Long = 0L,
                      val codecFormatId: String? = null,
                      // A splice can reuse both input and codec format while replacing source slots.
                      val sourceRevision: Long = 0L,
                      // Local receipt identity forces a new sampled draw even when
                      // geometry repeats. It never invalidates the encoded atlas.
                      val submissionRevision: Long = 0L) {
    /**
     * Only encoded picture geometry changes require a newly latched codec frame.
     * Drag/resize/layout/popup changes affect GL quads, not the decoded atlas.
     * A validated source splice can also populate a new slot inside the same
     * installed input generation. Fixtures without that identity still match
     * the source count.
     */
    internal fun sameEncodedAtlasAs(other: VideoScene): Boolean =
        atlasGeneration == other.atlasGeneration && codecFormatId == other.codecFormatId &&
            atlasWidth == other.atlasWidth && atlasHeight == other.atlasHeight &&
            (sources == other.sources || atlasGeneration > 0L) && atlasColumns == other.atlasColumns &&
            sourceCodedWidth == other.sourceCodedWidth &&
            sourceCodedHeight == other.sourceCodedHeight &&
            sourceDisplayWidth == other.sourceDisplayWidth &&
            sourceDisplayHeight == other.sourceDisplayHeight &&
            sourceRects == other.sourceRects

    /** A visibility change can redraw a validated, already latched picture.
     * Drag, resize and source revisions still follow regular display pacing. */
    internal fun visibilityChangeFrom(previous: VideoScene?): Boolean =
        previous != null && atlasGeneration != 0L && sourceRevision == previous.sourceRevision &&
            sources == previous.sources && width == previous.width && height == previous.height &&
            sameEncodedAtlasAs(previous) && windows.size != previous.windows.size &&
            windows.all { window -> previous.windows.none { it.id == window.id && it.source != window.source } }

    /** Keep the installed cameras in their last complete layout while a different
     * selection is preparing. IDs can be reused for a replacement camera. */
    internal fun duringSelection(previous: VideoScene?, selectionMatches: Boolean, inPip: Boolean): VideoScene {
        if (selectionMatches || inPip || previous == null || previous.windows.isEmpty() ||
            !sameEncodedAtlasAs(previous)) return this
        if (width == previous.width && height == previous.height) return previous
        val scale = minOf(width / previous.width, height / previous.height)
        val left = (width - previous.width * scale) / 2f
        val top = (height - previous.height * scale) / 2f
        return copy(windows = previous.windows.map { w ->
            w.copy(x = left + w.x * scale, y = top + w.y * scale,
                width = w.width * scale, height = w.height * scale)
        })
    }

    data class OutputBounds(val left: Int, val top: Int, val width: Int, val height: Int) {
        val pixels: Long get() = width.toLong() * height
    }

    /** A one-to-one pixel translation, never a scale or atlas crop. Full
     * canvas remains mandatory for capture and unconstrained layout motion.
     * Outward rounding preserves partially covered edge pixels. */
    internal fun boundedOutput(allowed: Boolean): OutputBounds? {
        if (!allowed || windows.isEmpty() || !width.isFinite() || !height.isFinite() ||
            width < 1f || height < 1f || width > 16384f || height > 16384f) return null
        if (windows.any { !it.x.isFinite() || !it.y.isFinite() || !it.width.isFinite() ||
                !it.height.isFinite() || it.width <= 0f || it.height <= 0f }) return null
        val w = kotlin.math.ceil(width).toInt()
        val h = kotlin.math.ceil(height).toInt()
        val left = kotlin.math.floor(windows.minOf { it.x }).toInt().coerceIn(0, w)
        val top = kotlin.math.floor(windows.minOf { it.y }).toInt().coerceIn(0, h)
        val right = kotlin.math.ceil(windows.maxOf { it.x + it.width }).toInt().coerceIn(0, w)
        val bottom = kotlin.math.ceil(windows.maxOf { it.y + it.height }).toInt().coerceIn(0, h)
        if (right <= left || bottom <= top) return null
        val bounds = OutputBounds(left, top, right - left, bottom - top)
        // Avoid tiny gains causing extra surface resizes at the layout edge.
        return bounds.takeIf { it.pixels * 10 <= w.toLong() * h * 9 }
    }

    internal fun translatedTo(bounds: OutputBounds): VideoScene =
        copy(width = bounds.width.toFloat(), height = bounds.height.toFloat(),
            windows = windows.map { it.copy(x = it.x - bounds.left, y = it.y - bounds.top) })

    /** Return a sampled output to canvas coordinates without replacing any
     * windows the media boundary added or removed. */
    internal fun onCanvas(canvas: VideoScene, bounds: OutputBounds?): VideoScene {
        if (bounds == null) return this
        return copy(width = canvas.width, height = canvas.height,
            windows = windows.map { it.copy(x = it.x + bounds.left, y = it.y + bounds.top) })
    }

    data class Quad(val id: Int, val positions: FloatArray, val texture: FloatArray)

    /** Same geometry is used by native GLES and the cast receiver. Overlap follows tile z order. */
    fun quads(): List<Quad> {
        require(width.isFinite() && height.isFinite() && width > 0 && height > 0)
        require(atlasWidth > 0 && atlasHeight > 0 && sources > 0)
        require(atlasColumns in 1..sources && sourceCodedWidth > 0 && sourceCodedHeight > 0 &&
            sourceDisplayWidth in 1..sourceCodedWidth && sourceDisplayHeight in 1..sourceCodedHeight)
        if (sourceRects.isNotEmpty()) {
            require(sourceRects.size == sources) {
                "Atlas has ${sourceRects.size} source rectangles for $sources feeds"
            }
            sourceRects.forEachIndexed { index, rect ->
                require(rect.x >= 0 && rect.y >= 0 && rect.width > 0 && rect.height > 0 &&
                    rect.x.toLong() + rect.width <= atlasWidth &&
                    rect.y.toLong() + rect.height <= atlasHeight) {
                    "Feed $index crop (${rect.x},${rect.y}) ${rect.width}x${rect.height} " +
                        "exceeds visible atlas ${atlasWidth}x${atlasHeight}"
                }
            }
        }
        require(windows.map { it.id }.distinct().size == windows.size)
        return windows.sortedBy { it.z }.map { cell ->
            require(cell.source in 0 until sources)
            require(listOf(cell.x, cell.y, cell.width, cell.height, cell.z).all(Float::isFinite))
            require(cell.width > 0 && cell.height > 0)
            val left = cell.x * 2 / width - 1
            val right = (cell.x + cell.width) * 2 / width - 1
            val top = 1 - cell.y * 2 / height
            val bottom = 1 - (cell.y + cell.height) * 2 / height
            // Clamp sampling inside this feed. Linear filtering must not bleed an adjacent camera.
            val insetX = 0.5f / atlasWidth
            val insetY = 0.5f / atlasHeight
            val col = cell.source % atlasColumns
            val row = cell.source / atlasColumns
            val rect = sourceRects.getOrNull(cell.source) ?: VideoSourceRect(
                col * sourceCodedWidth, row * sourceCodedHeight, sourceDisplayWidth, sourceDisplayHeight)
            val u0 = rect.x.toFloat() / atlasWidth + insetX
            val u1 = (rect.x + rect.width).toFloat() / atlasWidth - insetX
            val v0 = 1f - (rect.y + rect.height).toFloat() / atlasHeight + insetY
            val v1 = 1f - rect.y.toFloat() / atlasHeight - insetY
            require(u0 < u1 && v0 < v1 && u0 >= 0f && u1 <= 1f && v0 >= 0f && v1 <= 1f)
            Quad(cell.id, floatArrayOf(left, bottom, right, bottom, left, top, right, top),
                floatArrayOf(u0, v0, u1, v0, u0, v1, u1, v1))
        }
    }
}
