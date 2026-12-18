package app.grandvisor.tiled

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException

/**
 * Native Kotlin port of the per-cell HEVC stitching strategy used by F1 TV Tizen.
 *
 * Reference: https://github.com/nicbra/f1tv-tizen/blob/master/app/service/stitch-hevc.js
 * The source project is MIT licensed. Its copyright and licence notice are retained in
 * LICENSES/F1-TV-Tizen-MIT.txt. This implementation uses the repository's bounded parsers
 * and rewriter; CABAC data is never decoded or regenerated.
 *
 * The source feed keeps its own VPS/SPS/PPS and tile geometry. The output gets a newly generated
 * parameter-set triplet and a new tile per output cell. A source cell is accepted only when one
 * independent source slice exactly covers its selected source tile.
 */
internal object HevcTizenGridComposer {
    data class CellSelection(
        val feedIndex: Int,
        val sourceTileIndex: Int,
        val outputColumn: Int,
        val outputRow: Int
    )

    data class SliceEvidence(
        val feedIndex: Int,
        val sourceTileIndex: Int,
        val sourceCtbAddress: Int,
        val destinationCtbAddress: Int,
        val sourceHeaderBytes: Int,
        val outputHeaderBytes: Int,
        val copiedTailBytes: Int,
        val loopFilterAcrossSlices: Boolean?
    )

    data class ComposedPicture(
        val frameIndex: Int,
        val fullPoc: Long,
        val sampleData: ByteArray,
        val vclNals: List<ByteArray>,
        val evidence: List<SliceEvidence>,
        val nalParts: List<HevcSliceHeaderRewriter.Parts> = emptyList()
    )

    data class Result(
        val outputParameters: HevcOutputParameterSetWriter.Output,
        val codedWidth: Int,
        val codedHeight: Int,
        val displayWidth: Int,
        val displayHeight: Int,
        val tileColumnWidthsInCtbs: List<Int>,
        val tileRowHeightsInCtbs: List<Int>,
        val pictures: List<ComposedPicture>,
        val sourcePictureIdentities: List<List<HevcPictureIdentityCompatibility.PictureIdentity>>,
        val annexB: ByteArray,
        val outputLoopFilterAcrossTilesEnabled: Boolean,
        val reusedSourceHeaders: Int = 0,
    )

    private data class ParsedFeed(
        val vpsNal: ByteArray,
        val spsNal: ByteArray,
        val ppsNal: ByteArray,
        val vps: HevcParameterSets.VpsMetadata,
        val sps: HevcParameterSets.SpsMetadata,
        val pps: HevcParameterSets.PpsMetadata,
        val pictures: List<List<LocatedSlice>>,
        val pictureIdentities: List<HevcPictureIdentityCompatibility.PictureIdentity>,
        val reusedSourceHeaders: Int,
    )

    private data class SourceTile(
        val index: Int,
        val column: Int,
        val row: Int,
        val leftCtb: Int,
        val topCtb: Int,
        val widthInCtbs: Int,
        val heightInCtbs: Int,
        val startAddress: Int
    )

    private data class LocatedSlice(
        val nal: HevcBitstream.NalSpan,
        val header: HevcSliceHeaderParser.SliceHeader,
        val tileIndex: Int,
        val expectedStartAddress: Int
    )

    fun composeAnnexBStreams(
        feedStreams: List<ByteArray>,
        grid: HevcOutputGridDimensions,
        cells: List<CellSelection>,
        frameRateNumerator: Int = 50,
        frameRateDenominator: Int = 1,
        outputNalLengthSize: Int = 4,
        // CMAF callers already have length-prefixed pictures. Rebuilding a second full
        // Annex-B stream doubles peak output memory and allocation pressure for no benefit.
        includeAnnexBOutput: Boolean = true,
        // A CMAF writer can prefix these verified rewritten NALs directly into its final
        // fragment buffer. Do not first build a full-size intermediate sample per picture.
        emitSampleData: Boolean = true
    ): Result {
        require(feedStreams.size >= 2) { "At least two independent source feeds are required" }
        return composeNalUnits(feedStreams.map { HevcBitstream.splitAnnexB(it) }, grid, cells,
            frameRateNumerator, frameRateDenominator, outputNalLengthSize,
            includeAnnexBOutput, emitSampleData)
    }

    /**
     * The CMAF caller owns validated NAL bytes already. Accept those directly rather than
     * allocating a second full Annex-B bitstream and splitting it into duplicate NAL arrays.
     * All picture, parameter-set, tile and slice compatibility checks are shared below.
     */
    internal fun composeNalUnits(
        feedNals: List<List<HevcBitstream.NalUnit>>,
        grid: HevcOutputGridDimensions,
        cells: List<CellSelection>,
        frameRateNumerator: Int = 50,
        frameRateDenominator: Int = 1,
        outputNalLengthSize: Int = 4,
        includeAnnexBOutput: Boolean = true,
        emitSampleData: Boolean = true
    ): Result = composeNalSpans(
        feedNals.map { units -> units.map { HevcBitstream.NalSpan(it.bytes, 0, it.bytes.size) } },
        grid, cells, frameRateNumerator, frameRateDenominator, outputNalLengthSize,
        includeAnnexBOutput, emitSampleData
    )

    /** Borrow clear input ranges only until all rewritten output NALs are independently owned. */
    /** Headers already parsed by the independent clear CMAF access-unit
     * inspector, bound to exact span identity and exact active parameter sets. */
    internal class PrevalidatedSlices(
        val sps: HevcParameterSets.SpsMetadata,
        val pps: HevcParameterSets.PpsMetadata,
        val headers: java.util.IdentityHashMap<HevcBitstream.NalSpan, HevcSliceHeaderParser.SliceHeader>,
    )

    internal fun composeNalSpans(
        feedNals: List<List<HevcBitstream.NalSpan>>,
        grid: HevcOutputGridDimensions,
        cells: List<CellSelection>,
        frameRateNumerator: Int = 50,
        frameRateDenominator: Int = 1,
        outputNalLengthSize: Int = 4,
        includeAnnexBOutput: Boolean = true,
        emitSampleData: Boolean = true,
        emitNalParts: Boolean = false,
        prevalidated: List<PrevalidatedSlices>? = null,
        fullCodedCanvas: Boolean = false,
    ): Result {
        require(!emitNalParts || (!includeAnnexBOutput && !emitSampleData)) {
            "Borrowed NAL parts require the synchronous clear CMAF writer"
        }
        require(feedNals.isNotEmpty()) { "A clear source picture is required" }
        require(outputNalLengthSize in 1..4) { "Output NAL length size must be between 1 and 4" }
        require(prevalidated == null || prevalidated.size == feedNals.size)
        val feeds = feedNals.mapIndexed { index, nals -> parseFeed(index, nals, prevalidated?.get(index)) }
        val first = feeds.first()
        require(feeds.all { it.pictures.size == first.pictures.size }) {
            "Source feeds contain different coded-picture counts"
        }
        require(first.pictures.isNotEmpty()) { "Source feeds contain no coded pictures" }

        val referenceIdentities = first.pictureIdentities
        feeds.drop(1).forEachIndexed { index, feed ->
            val comparison = HevcPictureIdentityCompatibility.compare(
                referenceIdentities, feed.pictureIdentities
            )
            require(comparison.compatible) {
                "Source feed ${index + 1} picture identity is not aligned: ${comparison.reasons.joinToString()}"
            }
        }

        val placements = cells.map { selection ->
            require(selection.feedIndex in feeds.indices) {
                "Output cell references missing feed ${selection.feedIndex}"
            }
            val feed = feeds[selection.feedIndex]
            val tile = sourceTile(feed.sps, feed.pps, selection.sourceTileIndex)
            val sourcePicture = HevcSourcePicture(
                feed = HevcSourceFeedIdentity("feed-${selection.feedIndex}"),
                geometry = HevcSourcePictureGeometry.from(feed.sps),
                parameterSets = HevcSourceParameterSets(feed.vps, feed.sps, feed.pps)
            )
            HevcOutputCellPlacement(
                sourceCell = HevcSourceCellSelection(
                    picture = sourcePicture,
                    leftCtb = tile.leftCtb,
                    topCtb = tile.topCtb,
                    widthInCtbs = tile.widthInCtbs,
                    heightInCtbs = tile.heightInCtbs
                ),
                column = selection.outputColumn,
                row = selection.outputRow
            )
        }
        val gridResult = HevcOutputGridValidator.validate(grid, placements)
        require(gridResult.compatible && gridResult.geometry != null) {
            "Output cell layout is not compatible: ${gridResult.reasons.joinToString()}"
        }
        val geometry = requireNotNull(gridResult.geometry)
        val orderedSelections = cells.sortedWith(
            compareBy<CellSelection> { it.outputRow }.thenBy { it.outputColumn }
        )
        require(orderedSelections.size == grid.columns * grid.rows) {
            "Output grid does not contain exactly one source selection per cell"
        }

        val selectedByFrame = feeds.first().pictures.indices.map { frameIndex ->
            checkNotInterrupted()
            // Validation and tile lookup were completed once at feed parse. Re-parsing
            // the same 5.76s worth of slice headers in this per-frame loop was costly
            // on the TV's 32-bit Amlogic CPU.
            orderedSelections.map { selection ->
                val feed = feeds[selection.feedIndex]
                val tiles = feed.pictures[frameIndex]
                val selected = tiles.singleOrNull { it.tileIndex == selection.sourceTileIndex }
                    ?: throw IllegalArgumentException(
                        "Frame $frameIndex feed ${selection.feedIndex} must have exactly one independent slice for tile ${selection.sourceTileIndex}"
                    )
                val signature = feed.pictureIdentities[frameIndex]
                val cellIdentity = HevcPictureIdentityCompatibility.identify(
                    selected.header, signature.pictureOrderCount
                )
                val baseline = HevcPictureIdentityCompatibility.compare(
                    listOf(signature), listOf(cellIdentity)
                )
                require(baseline.compatible) {
                    "Frame $frameIndex feed ${selection.feedIndex} tile ${selection.sourceTileIndex} does not describe the feed's picture identity: ${baseline.reasons.joinToString()}"
                }
                selected
            }
        }

        // Destination CTB addresses and seam ownership are properties of the validated
        // layout, not picture timestamps: cache once for the full CMAF segment.
        val destinationAddresses = orderedSelections.map {
            destinationAddress(geometry, it.outputColumn, it.outputRow)
        }
        val sameSourceEdges = orderedSelections.indices.map {
            hasOwnLeftAndTopEdges(orderedSelections, it, feeds)
        }

        // The output PPS flag is global. Enable filtering across output tile seams only
        // when every seam corresponds to adjacent source tiles from the same source feed.
        // Independent full-frame feeds are never filtered into one another at their boundary.
        val allOutputTileSeamsAreSourceTileSeams = sameSourceEdges.all { it }
        // Do not allocate an additional 50fps x feedCount flattened list solely for
        // one boolean PPS compatibility test on every CMAF segment.
        val canGateLoopFilter = allOutputTileSeamsAreSourceTileSeams &&
            selectedByFrame.all { frameSelections ->
                frameSelections.withIndex().all { (outputIndex, selected) ->
                    val selection = orderedSelections[outputIndex]
                    val feed = feeds[selection.feedIndex]
                    feed.pps.tilesEnabled &&
                        feed.pps.loopFilterAcrossTiles == true &&
                        feed.pps.loopFilterAcrossSlicesEnabled &&
                        selected.header.loopFilterAcrossSlicesFieldBit != null
                }
            }
        val templateFeed = feeds[orderedSelections.first().feedIndex]
        // Uniform sources can preserve their common display crop. When source sizes
        // differ, the output is a coded atlas of independently cropped source pictures.
        // Reusing the template's conformance window would clip bottom/right feed tiles.
        val mixedSourceDimensions = feeds.any { feed ->
            feed.sps.width != templateFeed.sps.width || feed.sps.height != templateFeed.sps.height ||
                feed.sps.displayWidth != templateFeed.sps.displayWidth ||
                feed.sps.displayHeight != templateFeed.sps.displayHeight ||
                feed.sps.conformanceWindowLeft != templateFeed.sps.conformanceWindowLeft ||
                feed.sps.conformanceWindowTop != templateFeed.sps.conformanceWindowTop ||
                feed.sps.conformanceWindowRight != templateFeed.sps.conformanceWindowRight ||
                feed.sps.conformanceWindowBottom != templateFeed.sps.conformanceWindowBottom
        }
        val generated = HevcOutputParameterSetWriter.generate(
            sourceVpsNal = templateFeed.vpsNal,
            sourceSpsNal = templateFeed.spsNal,
            sourcePpsNal = templateFeed.ppsNal,
            request = HevcOutputParameterSetWriter.Request(
                vpsId = 0,
                spsId = 0,
                ppsId = 0,
                codedWidth = geometry.codedWidth,
                codedHeight = geometry.codedHeight,
                tileColumnWidthsInCtbs = geometry.tileColumnWidthsInCtbs,
                tileRowHeightsInCtbs = geometry.tileRowHeightsInCtbs,
                loopFilterAcrossTilesEnabled = canGateLoopFilter,
                frameRateNumerator = frameRateNumerator,
                frameRateDenominator = frameRateDenominator,
                uncroppedOutputPicture = fullCodedCanvas || mixedSourceDimensions
            )
        )
        val outputSps = HevcParameterSets.parseSps(generated.sps)
        val outputPps = HevcParameterSets.parsePps(generated.pps, outputSps)

        // Build incrementally so partial seek cancellations can zero every rewritten NAL
        // already owned by this compositor, instead of leaving it retained until GC.
        val outputPictures = ArrayList<ComposedPicture>(selectedByFrame.size)
        try {
            selectedByFrame.forEachIndexed { frameIndex, selectedSlices ->
                checkNotInterrupted()
                val vclOutput = ArrayList<ByteArray>(orderedSelections.size)
                val partsOutput = ArrayList<HevcSliceHeaderRewriter.Parts>(orderedSelections.size)
                val evidence = ArrayList<SliceEvidence>(orderedSelections.size)
                try {
                    selectedSlices.forEachIndexed { outputIndex, located ->
                        checkNotInterrupted()
                        val selection = orderedSelections[outputIndex]
                        val feed = feeds[selection.feedIndex]
                        val outputAddress = destinationAddresses[outputIndex]
                        val ownEdges = sameSourceEdges[outputIndex]
                        val filterOverride = if (canGateLoopFilter) {
                            located.header.loopFilterAcrossSlices == true && ownEdges
                        } else null
                        val rewritten = HevcSliceHeaderRewriter.rewriteClearParts(
                            nal = located.nal,
                            sourceSps = feed.sps,
                            sourcePps = feed.pps,
                            outputSps = outputSps,
                            outputPps = outputPps,
                            destinationAddress = outputAddress,
                            loopFilterAcrossSlicesOverride = filterOverride,
                            parsedSourceHeader = located.header
                        )
                        var ownedNal: ByteArray? = null
                        try {
                            // Legacy Annex-B and sample callers keep their single owned output.
                            // Clear CMAF verifies the same bytes with bounded-prefix/full fallback.
                            ownedNal = if (emitNalParts) null else rewritten.materialize()
                            val verifiedHeader = ownedNal?.let {
                                HevcSliceHeaderParser.parse(it, outputSps, outputPps)
                            } ?: rewritten.verifyHeader(outputSps, outputPps)
                            require(verifiedHeader.sliceSegmentAddress == outputAddress) {
                                "Output slice address failed round-trip verification"
                            }
                            require(verifiedHeader.firstSliceSegmentInPicture == (outputAddress == 0)) {
                                "Output first-slice flag does not match its output CTB address"
                            }
                            if (emitNalParts) partsOutput += rewritten
                            else vclOutput += requireNotNull(ownedNal)
                            evidence += SliceEvidence(
                                feedIndex = selection.feedIndex,
                                sourceTileIndex = selection.sourceTileIndex,
                                sourceCtbAddress = located.header.sliceSegmentAddress,
                                destinationCtbAddress = rewritten.destinationAddress,
                                sourceHeaderBytes = rewritten.sourceHeaderBytes,
                                outputHeaderBytes = rewritten.outputHeaderBytes,
                                copiedTailBytes = rewritten.copiedTailBytes,
                                loopFilterAcrossSlices = verifiedHeader.loopFilterAcrossSlices
                            )
                        } finally {
                            // The frame owns retained parts; every other path owns
                            // only a materialized output and can wipe the short header.
                            ownedNal?.let { bytes -> if (vclOutput.none { it === bytes }) bytes.fill(0) }
                            if (partsOutput.none { it === rewritten }) rewritten.close()
                        }
                    }
                    require(vclOutput.isNotEmpty() || partsOutput.isNotEmpty()) { "Composed output picture contains no VCL NAL units" }
                    val sample = if (emitSampleData) lengthPrefix(vclOutput, outputNalLengthSize)
                        else ByteArray(0)
                    val retainRewritten = includeAnnexBOutput || !emitSampleData
                    outputPictures += ComposedPicture(
                        frameIndex = frameIndex,
                        fullPoc = feeds.first().pictureIdentities[frameIndex].pictureOrderCount,
                        sampleData = sample,
                        // Keep only one payload representation when assembling CMAF.
                        vclNals = if (retainRewritten) vclOutput else emptyList(),
                        evidence = evidence,
                        nalParts = partsOutput
                    )
                    if (!retainRewritten) vclOutput.forEach { it.fill(0) }
                } catch (failure: Throwable) {
                    vclOutput.forEach { it.fill(0) }
                    partsOutput.forEach { it.close() }
                    throw failure
                }
            }

            val annexB = if (includeAnnexBOutput) {
                val outputStream = ByteArrayOutputStream()
                listOf(generated.vps, generated.sps, generated.pps).forEach { writeAnnexB(outputStream, it) }
                outputPictures.forEach { picture ->
                    checkNotInterrupted()
                    picture.vclNals.forEach { writeAnnexB(outputStream, it) }
                }
                outputStream.toByteArray()
            } else ByteArray(0)

            return Result(
                outputParameters = generated,
                codedWidth = outputSps.width,
                codedHeight = outputSps.height,
                displayWidth = outputSps.displayWidth,
                displayHeight = outputSps.displayHeight,
                tileColumnWidthsInCtbs = generated.tileColumnWidthsInCtbs,
                tileRowHeightsInCtbs = generated.tileRowHeightsInCtbs,
                pictures = outputPictures,
                sourcePictureIdentities = feeds.map { it.pictureIdentities },
                annexB = annexB,
                outputLoopFilterAcrossTilesEnabled = outputPps.loopFilterAcrossTiles == true,
                reusedSourceHeaders = feeds.sumOf { it.reusedSourceHeaders }
            )
        } catch (failure: Throwable) {
            outputPictures.forEach { picture ->
                picture.sampleData.fill(0)
                picture.vclNals.forEach { it.fill(0) }
                picture.nalParts.forEach { it.close() }
            }
            throw failure
        }
    }

    private fun parseFeed(index: Int, nals: List<HevcBitstream.NalSpan>, verified: PrevalidatedSlices?): ParsedFeed {
        require(nals.all { it.layerId == 0 }) {
            "Source feed $index contains a non-zero HEVC layer ID"
        }
        val vpsUnits = nals.filter { it.type == 32 }
        val spsUnits = nals.filter { it.type == 33 }
        val ppsUnits = nals.filter { it.type == 34 }
        require(vpsUnits.isNotEmpty() && spsUnits.isNotEmpty() && ppsUnits.isNotEmpty()) {
            "Source feed $index must contain VPS, SPS and PPS NAL units"
        }
        val vps = HevcParameterSets.parseVps(vpsUnits.first().parameterBytes())
        val sps = HevcParameterSets.parseSps(spsUnits.first().parameterBytes())
        val pps = HevcParameterSets.parsePps(ppsUnits.first().parameterBytes(), sps)
        require(vpsUnits.all { HevcParameterSets.parseVps(it.parameterBytes()) == vps }) {
            "Source feed $index changes its VPS during the supplied stream"
        }
        require(spsUnits.all { HevcParameterSets.parseSps(it.parameterBytes()) == sps }) {
            "Source feed $index changes its SPS during the supplied stream"
        }
        require(ppsUnits.all { HevcParameterSets.parsePps(it.parameterBytes(), sps) == pps }) {
            "Source feed $index changes its PPS during the supplied stream"
        }
        require(sps.vpsId == vps.vpsId && pps.spsId == sps.spsId) {
            "Source feed $index has inconsistent VPS/SPS/PPS references"
        }
        require(vps.maxLayers == 1 && !vps.extensionPresent && !sps.spsExtensionPresent &&
            !pps.extensionPresent) {
            "Source feed $index uses unsupported parameter-set extensions"
        }
        require(!sps.temporalMvpEnabled) {
            "Source feed $index uses temporal motion vector prediction (TMVP), unsupported by the F1 Tizen stitching profile"
        }

        // The analyzer and tile locator inspect the same immutable NAL payloads. Re-splitting
        // Annex-B here cloned every large VCL NAL (and doubled peak young-generation pressure).
        val validatedHeaders = java.util.IdentityHashMap<HevcBitstream.NalSpan, HevcSliceHeaderParser.SliceHeader>()
        val reusable = verified?.takeIf { it.sps == sps && it.pps == pps }?.headers
        var reusedSourceHeaders = 0
        val pictures = mutableListOf<MutableList<LocatedSlice>>()
        var current: MutableList<LocatedSlice>? = null
        nals.filter { it.type in 0..31 }.forEach { nal ->
            // Parse and validate every source tile just once. Keep the trusted header
            // beside its original immutable NAL bytes for all later composition stages.
            val header = reusable?.get(nal)?.also { reusedSourceHeaders++ }
                ?: HevcSliceHeaderParser.parseRange(nal.backing, nal.offset, nal.length, sps, pps)
            require(header.nalUnitType == nal.type && header.temporalIdPlus1 == nal.temporalIdPlus1 &&
                header.ppsId == pps.ppsId)
            validatedHeaders[nal] = header
            if (header.firstSliceSegmentInPicture) {
                current?.let { pictures += it }
                current = mutableListOf()
            }
            val picture = current
                ?: throw IllegalArgumentException("Source feed $index has a continuation slice before its first slice")
            require(!header.dependentSliceSegment) { "Dependent source slice segments are not supported" }
            require(header.entryPointOffsets.isEmpty()) {
                "A source slice spans multiple tiles or carries unsupported entry-point offsets"
            }
            val tile = tileAtAddress(sps, pps, header.sliceSegmentAddress)
            require(tile.startAddress == header.sliceSegmentAddress) {
                "Source slice does not begin at a complete tile boundary"
            }
            require(header.firstSliceSegmentInPicture == (header.sliceSegmentAddress == 0)) {
                "Source first-slice flag does not match its CTB address"
            }
            require(picture.none { it.tileIndex == tile.index }) {
                "Source picture contains multiple independent slices in tile ${tile.index}"
            }
            picture += LocatedSlice(nal, header, tile.index, tile.startAddress)
        }
        current?.let { pictures += it }
        // The alignment pass still verifies all POC, reference and picture identity
        // relationships, but consumes those exact validated headers rather than
        // re-parsing hundreds of multi-kilobyte slice prefixes per segment.
        val signatures = HevcStreamAlignmentAnalyzer.analyzeNalSpans(nals, validatedHeaders)
        require(pictures.size == signatures.size && signatures.isNotEmpty()) {
            "Source feed $index picture grouping disagrees with the POC analyzer"
        }
        val identities = pictures.mapIndexed { frameIndex, picture ->
            val firstHeader = picture.first().header
            require(!firstHeader.dependentSliceSegment) {
                "Source feed $index frame $frameIndex begins with a dependent slice"
            }
            HevcPictureIdentityCompatibility.identify(
                firstHeader, signatures[frameIndex].poc
            )
        }
        return ParsedFeed(
            vpsUnits.first().parameterBytes(), spsUnits.first().parameterBytes(), ppsUnits.first().parameterBytes(),
            vps, sps, pps, pictures, identities, reusedSourceHeaders
        )
    }

    private fun sourceTile(
        sps: HevcParameterSets.SpsMetadata,
        pps: HevcParameterSets.PpsMetadata,
        tileIndex: Int
    ): SourceTile {
        val columns = requireNotNull(pps.tileColumnWidthsInCtbs) {
            "Source PPS tile-column geometry is unavailable"
        }
        val rows = requireNotNull(pps.tileRowHeightsInCtbs) {
            "Source PPS tile-row geometry is unavailable"
        }
        require(columns.size == pps.numTileColumns && rows.size == pps.numTileRows) {
            "Source PPS tile dimensions do not match its tile counts"
        }
        require(tileIndex in 0 until columns.size * rows.size) {
            "Selected source tile index $tileIndex is outside the source PPS grid"
        }
        val column = tileIndex % columns.size
        val row = tileIndex / columns.size
        val leftCtb = columns.take(column).sum()
        val topCtb = rows.take(row).sum()
        val startAddress = Math.addExact(
            Math.multiplyExact(topCtb, sps.picWidthInCtbs),
            leftCtb
        )
        return SourceTile(
            index = tileIndex,
            column = column,
            row = row,
            leftCtb = leftCtb,
            topCtb = topCtb,
            widthInCtbs = columns[column],
            heightInCtbs = rows[row],
            startAddress = startAddress
        )
    }

    private fun locatePictureTiles(
        feed: ParsedFeed,
        picture: List<ByteArray>
    ): List<LocatedSlice> {
        val allTiles = mutableListOf<LocatedSlice>()
        val seen = mutableSetOf<Int>()
        picture.forEach { nal ->
            val header = HevcSliceHeaderParser.parse(nal, feed.sps, feed.pps)
            require(!header.dependentSliceSegment) {
                "Dependent source slice segments are not supported"
            }
            require(header.entryPointOffsets.isEmpty()) {
                "A source slice spans multiple tiles or carries unsupported entry-point offsets"
            }
            val tile = tileAtAddress(feed.sps, feed.pps, header.sliceSegmentAddress)
            require(tile.startAddress == header.sliceSegmentAddress) {
                "Source slice does not begin at a complete tile boundary"
            }
            require(header.firstSliceSegmentInPicture == (header.sliceSegmentAddress == 0)) {
                "Source first-slice flag does not match its CTB address"
            }
            require(seen.add(tile.index)) {
                "Source picture contains multiple independent slices in tile ${tile.index}"
            }
            allTiles += LocatedSlice(HevcBitstream.NalSpan(nal, 0, nal.size), header, tile.index, tile.startAddress)
        }
        return allTiles
    }

    private fun tileAtAddress(
        sps: HevcParameterSets.SpsMetadata,
        pps: HevcParameterSets.PpsMetadata,
        address: Int
    ): SourceTile {
        val columns = requireNotNull(pps.tileColumnWidthsInCtbs)
        val rows = requireNotNull(pps.tileRowHeightsInCtbs)
        val pictureCtbs = Math.multiplyExact(sps.picWidthInCtbs, sps.picHeightInCtbs)
        require(address in 0 until pictureCtbs) { "Source slice address exceeds source picture" }
        val rasterRow = address / sps.picWidthInCtbs
        val rasterColumn = address % sps.picWidthInCtbs
        var left = 0
        val column = columns.indexOfFirst { width ->
            val inColumn = rasterColumn >= left && rasterColumn < left + width
            if (!inColumn) left += width
            inColumn
        }
        var top = 0
        val row = rows.indexOfFirst { height ->
            val inRow = rasterRow >= top && rasterRow < top + height
            if (!inRow) top += height
            inRow
        }
        require(column >= 0 && row >= 0) { "Source CTB address is outside the PPS tile partition" }
        val tileIndex = row * columns.size + column
        return sourceTile(sps, pps, tileIndex)
    }

    private fun destinationAddress(
        geometry: HevcOutputPictureGeometry,
        column: Int,
        row: Int
    ): Int {
        require(column in 0 until geometry.grid.columns && row in 0 until geometry.grid.rows)
        val left = geometry.tileColumnWidthsInCtbs.take(column).sum()
        val top = geometry.tileRowHeightsInCtbs.take(row).sum()
        return Math.addExact(
            Math.multiplyExact(top, geometry.pictureWidthInCtbs),
            left
        )
    }

    private fun hasOwnLeftAndTopEdges(
        selections: List<CellSelection>,
        outputIndex: Int,
        feeds: List<ParsedFeed>
    ): Boolean {
        val current = selections[outputIndex]
        val currentFeed = feeds[current.feedIndex]
        val currentTile = sourceTile(
            currentFeed.sps, currentFeed.pps, current.sourceTileIndex
        )
        val leftOwn = current.outputColumn == 0 || (
            currentTile.column > 0 &&
                selections.any { candidate ->
                    candidate.outputColumn == current.outputColumn - 1 &&
                        candidate.outputRow == current.outputRow &&
                        candidate.feedIndex == current.feedIndex &&
                        candidate.sourceTileIndex == current.sourceTileIndex - 1
                }
            )
        val topOwn = current.outputRow == 0 || (
            currentTile.row > 0 &&
                selections.any { candidate ->
                    candidate.outputColumn == current.outputColumn &&
                        candidate.outputRow == current.outputRow - 1 &&
                        candidate.feedIndex == current.feedIndex &&
                        candidate.sourceTileIndex == current.sourceTileIndex -
                            currentFeed.pps.numTileColumns
                }
            )
        return leftOwn && topOwn
    }

    private fun lengthPrefix(nals: List<ByteArray>, lengthSize: Int): ByteArray {
        val maxLength = if (lengthSize == 4) 0xffff_ffffL else (1L shl (lengthSize * 8)) - 1L
        val totalBytes = nals.fold(0L) { count, nal ->
            require(nal.isNotEmpty() && nal.size.toLong() <= maxLength) {
                "NAL size exceeds the configured CMAF length-prefix field"
            }
            Math.addExact(count, lengthSize.toLong() + nal.size)
        }
        require(totalBytes <= Int.MAX_VALUE) { "Composed CMAF sample exceeds array capacity" }
        val output = ByteArray(totalBytes.toInt())
        var cursor = 0
        nals.forEach { nal ->
            for (shift in (lengthSize - 1) downTo 0) {
                output[cursor++] = ((nal.size ushr (shift * 8)) and 0xff).toByte()
            }
            nal.copyInto(output, cursor)
            cursor += nal.size
        }
        check(cursor == output.size)
        return output
    }

    private fun writeAnnexB(output: ByteArrayOutputStream, nal: ByteArray) {
        output.write(0); output.write(0); output.write(0); output.write(1)
        output.write(nal)
    }

    private fun checkNotInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("HEVC composition interrupted for a playback or seek request")
        }
    }
}
