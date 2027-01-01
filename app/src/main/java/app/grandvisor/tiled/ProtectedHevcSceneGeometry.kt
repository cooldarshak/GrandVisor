package app.grandvisor.tiled

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.VideoSourceRect

/**
 * A compositor view interprets a decoded HEVC tile atlas as independently
 * positioned original camera feeds, not as one giant tall camera.
 * The codec, Widevine license and encrypted bytes are not changed.
 */
internal object ProtectedHevcSceneGeometry {
    data class DecoderRequirements(val width: Int, val height: Int, val frameRate: Double, val secure: Boolean)

    data class Layout(
        val atlasWidth: Int,
        val atlasHeight: Int,
        val geometry: ProtectedHevcLiveComposition.SourceGeometry,
        val frameRate: Double,
        val codedWidth: Int = atlasWidth,
        val codedHeight: Int = atlasHeight,
    ) {
        // Conformance cropping changes the displayed atlas, but the decoder still processes the full SPS picture.
        fun decoderRequirements(clearOutput: Boolean, softwareDrm: Boolean) =
            DecoderRequirements(codedWidth, codedHeight, frameRate, !clearOutput && !softwareDrm)
    }

    fun descriptor(
        layout: Layout, owner: Any, labels: List<String>, formatId: String?, generation: Long? = null,
    ): InstalledAtlasDescriptor {
        val source = layout.geometry
        val reserved = labels.size == 1 && source.atlasColumns * source.atlasRows == 2
        val rects = source.mixedSourceRects.map { VideoSourceRect(it.x, it.y, it.width, it.height) }
        val encodedRects = if (reserved && rects.isNotEmpty()) {
            val programme = rects.single()
            val spare = if (source.atlasColumns == 2) {
                programme.copy(x = Math.addExact(programme.x, source.codedWidth))
            } else {
                programme.copy(y = Math.addExact(programme.y, source.codedHeight))
            }
            require(spare.x.toLong() + spare.width <= layout.atlasWidth &&
                spare.y.toLong() + spare.height <= layout.atlasHeight) {
                "Reserved programme crop exceeds the visible atlas"
            }
            rects + spare
        } else rects
        return InstalledAtlasDescriptor(owner, labels, layout.atlasWidth, layout.atlasHeight,
            layout.codedWidth, layout.codedHeight, source.atlasColumns, source.codedWidth,
            source.codedHeight, source.displayWidth, source.displayHeight, encodedRects,
            layout.frameRate, formatId, generation, encodedSlots = if (reserved) 2 else labels.size)
    }

    /** One local producer owns this proof. New init bytes, mapping or cadence
     * must go through the full parser before a window can reach the player. */
    class RollingValidation(private val feeds: Int) {
        private data class Picture(val width: Int, val height: Int, val timescale: Long,
                                   val samples: Int, val duration: Long)
        private class Proof(val initialization: ByteArray, val source: ProtectedHevcLiveComposition.SourceGeometry?,
                            val picture: Picture, val clear: Boolean, val layout: Layout)
        private var proof: Proof? = null

        fun inspect(window: ProtectedHevcLiveComposition.OutputWindow, clear: Boolean): Layout {
            val fragment = requireNotNull(window.fragments.firstOrNull()) { "Protected scene has no media fragment" }
            val picture = Picture(fragment.width, fragment.height, fragment.timescale, fragment.sampleCount,
                fragment.durationTicks)
            proof?.let {
                if (it.clear == clear && it.source == window.sourceGeometry && it.picture == picture &&
                    it.initialization.contentEquals(window.initializationSegment)) return it.layout
            }
            val layout = fromWindow(window, feeds, clear)
            val init = window.initializationSegment
            proof = if (init.size <= 64 * 1_024) {
                val source = window.sourceGeometry?.let { it.copy(mixedSourceRects = it.mixedSourceRects.toList()) }
                Proof(init.copyOf(), source, picture, clear, layout)
            } else null
            return layout
        }
    }

    fun fromWindow(window: ProtectedHevcLiveComposition.OutputWindow, feeds: Int,
                   clearOutput: Boolean = false): Layout {
        val reservedProgramme = feeds == 1 && !clearOutput && window.sourceGeometry?.let {
            (it.atlasColumns == 2 && it.atlasRows == 1) || (it.atlasColumns == 1 && it.atlasRows == 2)
        } == true
        require(feeds in 2..8 || reservedProgramme) {
            "Protected scene requires multiple feeds or an explicit two-slot programme atlas"
        }
        val report = CmafBoxInspector.inspect(window.initializationSegment)
        require(report.errors.isEmpty() && report.initializationSegmentPresent &&
            report.tracks.size == 1) {
            "Protected scene initialization must be independently validated CMAF"
        }
        val track = report.tracks.single()
        require(track.handler == "vide" && (if (clearOutput) {
            !track.encrypted && track.protectionScheme == null
        } else {
            track.encrypted && track.protectionScheme == "cbcs"
        })) {
            "Composed scene protection mode does not match the initialized HEVC track"
        }
        val width = requireNotNull(track.width)
        val height = requireNotNull(track.height)
        require(width > 0 && height > 0) { "Protected atlas dimensions are missing" }
        val source = window.sourceGeometry ?: inferEqualTileGeometry(track, feeds)
        val maxColumns = if (reservedProgramme) 2 else feeds
        require(source.atlasColumns in 1..maxColumns && source.atlasRows > 0 &&
            source.codedWidth > 0 && source.codedHeight > 0 &&
            source.displayWidth in 1..source.codedWidth &&
            source.displayHeight in 1..source.codedHeight &&
            (source.mixedSourceRects.isEmpty() || source.mixedSourceRects.size == feeds)) {
            "Protected source tiles do not describe the selected scene feeds"
        }
        source.mixedSourceRects.forEachIndexed { index, rect ->
            require(rect.x >= 0 && rect.y >= 0 && rect.width > 0 && rect.height > 0 &&
                rect.x.toLong() + rect.width <= width &&
                rect.y.toLong() + rect.height <= height) {
                "Protected feed $index source rect is outside the decoded atlas"
            }
        }
        val fragment = window.fragments.firstOrNull()
            ?: throw IllegalArgumentException("Protected scene has no media fragment")
        require(fragment.width == width && fragment.height == height &&
            fragment.timescale > 0L && fragment.sampleCount > 0 &&
            fragment.durationTicks > 0L) {
            "Protected fragment geometry/timeline disagrees with its initialization"
        }
        val fps = fragment.sampleCount.toDouble() * fragment.timescale / fragment.durationTicks
        require(fps.isFinite() && fps in 1.0..120.0) {
            "Protected frame rate is invalid"
        }
        val atlasSps = requireNotNull(track.hevcConfiguration).sps.single()
        if (reservedProgramme) require(source.codedWidth.toLong() * source.atlasColumns == atlasSps.width.toLong() &&
            source.codedHeight.toLong() * source.atlasRows == atlasSps.height.toLong()) {
            "Reserved programme slot does not match the coded atlas"
        }
        return Layout(width, height, source, fps, atlasSps.width, atlasSps.height)
    }

    /** Equal-quality feeds use one selected HEVC source tile each. */
    private fun inferEqualTileGeometry(
        track: CmafBoxInspector.TrackMetadata,
        feeds: Int
    ): ProtectedHevcLiveComposition.SourceGeometry {
        val hevc = requireNotNull(track.hevcConfiguration) {
            "Protected scene cannot infer tile crops without hvcC"
        }
        require(hevc.parameterSetErrors.isEmpty()) {
            "Protected scene output has invalid HEVC parameters"
        }
        val sps = hevc.sps.single()
        val pps = hevc.pps.single()
        val columns = requireNotNull(pps.tileColumnWidthsInCtbs)
        val rows = requireNotNull(pps.tileRowHeightsInCtbs)
        require(columns.size * rows.size == feeds &&
            columns.distinct().size == 1 && rows.distinct().size == 1) {
            "Protected scene cannot prove a one-tile-per-feed output mapping"
        }
        val w = Math.multiplyExact(columns[0], sps.ctbSize)
        val h = Math.multiplyExact(rows[0], sps.ctbSize)
        val rects = List(feeds) { i ->
            HevcMixedArchiveAtlasPlan.SourceRect(
                (i % columns.size) * w, (i / columns.size) * h, w, h
            )
        }
        return ProtectedHevcLiveComposition.SourceGeometry(
            w, h, w, h, columns.size, rows.size, rects
        )
    }
}
