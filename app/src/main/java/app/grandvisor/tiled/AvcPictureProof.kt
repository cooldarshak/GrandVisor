package app.grandvisor.tiled

import app.grandvisor.scene.VideoScene

/** A small, layout-aware sample of the clear AVC output. No pixels are retained in receipts. */
internal class AvcPictureGrid(scene: VideoScene) {
    private val tiles = IntArray(WIDTH * HEIGHT) { -1 }
    private val u = FloatArray(tiles.size)
    private val v = FloatArray(tiles.size)

    init {
        // Same painter order as the renderer. A hidden tile must never count as black.
        val windows = scene.windows.sortedBy { it.z }.asReversed()
        for (i in tiles.indices) {
            val x = (i % WIDTH + 0.5f) * scene.width / WIDTH
            val y = (i / WIDTH + 0.5f) * scene.height / HEIGHT
            val tile = windows.firstOrNull {
                x >= it.x && x < it.x + it.width && y >= it.y && y < it.y + it.height
            } ?: continue
            val horizontal = (x - tile.x) / tile.width
            val vertical = (y - tile.y) / tile.height
            // Downsampling can mix an edge pixel with the transparent canvas or another tile.
            if (horizontal !in 0.08f..0.92f || vertical !in 0.08f..0.92f) continue
            tiles[i] = tile.source
            u[i] = horizontal
            v[i] = vertical
        }
    }

    fun decodedSignal(row: List<AvcFrameQueue.Frame>): Int {
        var signal = 0
        for (i in tiles.indices) {
            val source = tiles[i]
            if (source < 0 || signal and (1 shl source) != 0) continue
            val frame = row[source]
            val width = frame.stamp.width
            val height = frame.stamp.height
            val offset = (v[i] * height).toInt() * width + (u[i] * width).toInt()
            // The renderer expands limited-range luma. Keep a margin above digital black.
            if ((frame.i420.get(offset).toInt() and 255) >= 40) signal = signal or (1 shl source)
        }
        return signal
    }

    fun outputSignal(argb: IntArray): Int {
        var signal = 0
        for (i in tiles.indices) {
            val source = tiles[i]
            if (source < 0 || signal and (1 shl source) != 0) continue
            val pixel = argb[i]
            if (pixel ushr 24 >= 128 && ((pixel ushr 16 and 255) >= 20 ||
                    (pixel ushr 8 and 255) >= 20 || (pixel and 255) >= 20)) {
                signal = signal or (1 shl source)
            }
        }
        return signal
    }

    data class Sample(val id: Long, val scene: VideoScene, val grid: AvcPictureGrid, val decoded: Int,
                      val sizes: List<Pair<Int, Int>>)

    companion object {
        const val WIDTH = 32
        const val HEIGHT = 18
    }
}

/** Require visible signal before promotion; tolerate fades and isolated missed samples. */
internal class AvcPictureHealth {
    private var suspectSinceMs = -1L
    private var lastSampleMs = -1L
    private var suspected = 0
    private var signalSeen = false

    enum class Verdict { READY, WAITING, SUSPECT, BLACK }

    fun observe(decoded: Int, output: Int, timeMs: Long): Verdict {
        if (lastSampleMs >= 0 && timeMs - lastSampleMs > MAX_SAMPLE_GAP_MS) reset()
        lastSampleMs = timeMs
        val missing = decoded and output.inv()
        if (missing == 0 && output != 0) {
            reset()
            signalSeen = true
            return Verdict.READY
        }
        if (output == 0 && decoded == 0 && !signalSeen) return Verdict.WAITING
        // A whole scene that stays digitally black can originate in the codec.
        // A single dark input is normal, provided another tile has valid signal.
        val suspect = if (missing != 0) missing else ALL_TILES_DARK
        val same = suspected and suspect
        if (same == 0) suspectSinceMs = timeMs
        suspected = if (same == 0) suspect else same
        return if (timeMs - suspectSinceMs >= if (suspect == ALL_TILES_DARK) DARK_SCENE_MS else MISSING_TILE_MS)
            Verdict.BLACK else Verdict.SUSPECT
    }

    private fun reset() {
        suspectSinceMs = -1L
        suspected = 0
    }

    companion object {
        private const val ALL_TILES_DARK = Int.MIN_VALUE
        private const val MAX_SAMPLE_GAP_MS = 1_500L
        private const val MISSING_TILE_MS = 900L
        private const val DARK_SCENE_MS = 3_000L
    }
}

/** Session-local copy from the actual TextureView consumer. The small bitmap is reused. */
internal class AvcTexturePixels {
    private val bitmap = android.graphics.Bitmap.createBitmap(
        AvcPictureGrid.WIDTH, AvcPictureGrid.HEIGHT, android.graphics.Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(AvcPictureGrid.WIDTH * AvcPictureGrid.HEIGHT)

    fun read(view: android.view.TextureView, grid: AvcPictureGrid): Int? {
        if (!view.isAvailable || !view.isShown) return null
        bitmap.eraseColor(android.graphics.Color.TRANSPARENT)
        view.getBitmap(bitmap)
        bitmap.getPixels(pixels, 0, AvcPictureGrid.WIDTH, 0, 0, AvcPictureGrid.WIDTH, AvcPictureGrid.HEIGHT)
        return grid.outputSignal(pixels)
    }

    fun close() = bitmap.recycle()
}

internal enum class AvcOutputFailure {
    BLACK_PICTURE, NO_VERIFIED_PICTURE, OUTPUT_NOT_LATCHING, FRAME_STALL;

    companion object {
        fun keepsSingleDecoder(reason: String?) = entries.any { it.name == reason }
    }
}
