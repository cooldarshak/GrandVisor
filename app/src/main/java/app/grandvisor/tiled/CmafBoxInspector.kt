package app.grandvisor.tiled

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Bounded, read-only ISO-BMFF/CMAF metadata inspector.
 *
 * The inspector does not decrypt media or retain sample payloads, URLs, raw KIDs or raw IVs.
 * Clear CENC metadata fields are consumed only long enough to derive process-local keyed
 * fingerprints for equality checks. Temporary copies of those fields are zeroed immediately.
 * Fingerprints are never persisted or exposed in diagnostics.
 */
internal object CmafBoxInspector {
    data class Box(val type: String, val start: Int, val size: Int, val headerSize: Int, val children: List<Box>)
    data class HevcConfiguration(
        val configurationVersion: Int,
        val profileSpace: Int,
        val tierFlag: Boolean,
        val profileIdc: Int,
        val compatibilityFlags: Long,
        val constraintIndicatorFlags: Long,
        val levelIdc: Int,
        val minSpatialSegmentationIdc: Int,
        val parallelismType: Int,
        val chromaFormat: Int,
        val bitDepthLuma: Int,
        val bitDepthChroma: Int,
        val averageFrameRate: Int,
        val constantFrameRate: Int,
        val temporalLayers: Int,
        val temporalIdNested: Boolean,
        val nalLengthSize: Int,
        val vpsCount: Int,
        val spsCount: Int,
        val ppsCount: Int,
        val vps: List<HevcParameterSets.VpsMetadata>,
        val sps: List<HevcParameterSets.SpsMetadata>,
        val pps: List<HevcParameterSets.PpsMetadata>,
        val parameterSetErrors: List<String>,
        /** Sorted SHA-256 fingerprints of raw VPS/SPS/PPS NALs; never sample or DRM bytes. */
        val parameterSetFingerprints: List<String> = emptyList(),
        /** Clear parameter-set NALs from the paired active hvcC, retained for syntax-aware output generation. */
        val rawVpsNals: List<ByteArray> = emptyList(),
        val rawSpsNals: List<ByteArray> = emptyList(),
        val rawPpsNals: List<ByteArray> = emptyList()
    )
    data class TrackEncryptionMetadata(
        val version: Int,
        val defaultIsProtected: Boolean,
        val perSampleIvSize: Int,
        val cryptByteBlock: Int,
        val skipByteBlock: Int,
        val constantIvSize: Int?,
        val defaultKidIdentity: ProtectedValueFingerprint? = null,
        val constantIvIdentity: ProtectedValueFingerprint? = null
    )
    data class SampleTiming(
        val decodeTimeTicks: Long?,
        val presentationTimeTicks: Long?,
        val durationTicks: Long?,
        val compositionOffsetTicks: Long?,
        val sampleSizeBytes: Long? = null,
        val sampleFlags: Long? = null
    )
    /** Byte-range shape only. No encrypted bytes, IV bytes or key identifiers are retained. */
    data class SubsampleEncryptionRange(
        val clearBytes: Int,
        val encryptedBytes: Long
    )
    data class SampleEncryptionMetadata(
        val ivSize: Int,
        val subsampleRanges: List<SubsampleEncryptionRange>?,
        val ivIdentity: ProtectedValueFingerprint? = null
    )
    /** Structural auxiliary-info shape only; encrypted bytes and IV/KID values are never retained. */
    data class SampleAuxiliaryMetadata(
        val auxiliaryInfoType: String?,
        val auxiliaryInfoParameter: Long?,
        val saizSampleCount: Long,
        val defaultSampleInfoSize: Int,
        val sampleInfoSizes: List<Int>,
        val saioOffsets: List<Long>
    )
    data class SeigProtectionEntry(
        val entryIndex: Int,
        val isProtected: Boolean,
        val perSampleIvSize: Int,
        val cryptByteBlock: Int,
        val skipByteBlock: Int,
        val constantIvSize: Int?,
        val kidIdentity: ProtectedValueFingerprint? = null,
        val constantIvIdentity: ProtectedValueFingerprint? = null
    )
    data class SampleGroupDescriptionMetadata(
        val version: Int,
        val defaultSampleDescriptionIndex: Long,
        val entries: List<SeigProtectionEntry>
    )
    data class SampleGroupRun(
        val sampleCount: Long,
        val groupDescriptionIndex: Long
    )
    data class SampleGroupEncryptionMetadata(
        val descriptionVersion: Int?,
        val defaultSampleDescriptionIndex: Long,
        val entries: List<SeigProtectionEntry>,
        val runs: List<SampleGroupRun>
    )
    data class FragmentMetadata(
        val trackId: Long,
        val timescale: Long?,
        val baseDecodeTimeTicks: Long?,
        val sampleCount: Int,
        val totalDurationTicks: Long?,
        val sampleTimings: List<SampleTiming>,
        val timingComplete: Boolean,
        val sampleEncryptionBoxPresent: Boolean,
        val subsampleEncryptionSignalled: Boolean?,
        val sampleEncryptionCount: Long?,
        val sampleAuxiliarySizesPresent: Boolean,
        val sampleAuxiliaryOffsetsPresent: Boolean,
        val sampleGroupDescriptionPresent: Boolean,
        val sampleToGroupPresent: Boolean,
        val durationIsEmpty: Boolean = false,
        val sampleEncryptionStructureComplete: Boolean = false,
        val sampleEncryptionMetadata: List<SampleEncryptionMetadata> = emptyList(),
        val sencOverrideIvSize: Int? = null,
        val sampleEncryptionRangesCoverSamples: Boolean = false,
        val sampleAuxiliaryInfoStructureComplete: Boolean = false,
        /** True only when inline senc or externally addressed auxiliary records were parsed completely. */
        val sampleAuxiliaryPayloadStructureComplete: Boolean = false,
        val sampleAuxiliaryPayloadSampleCount: Int = 0,
        val sampleAuxiliaryMetadata: SampleAuxiliaryMetadata? = null,
        val sampleGroupEncryptionPresent: Boolean = false,
        val sampleGroupEncryptionStructureComplete: Boolean = true,
        val sampleGroupEncryptionMetadata: SampleGroupEncryptionMetadata? = null,
        /** Effective 1-based stsd entry selected by tfhd or trex, when known. */
        val sampleDescriptionIndex: Long? = null,
        val sencOverrideKidIdentity: ProtectedValueFingerprint? = null
    )
    data class TrackMetadata(
        val trackId: Long?,
        val handler: String?,
        val timescale: Long?,
        val sampleEntry: String?,
        val originalFormat: String?,
        val protectionScheme: String?,
        val encrypted: Boolean,
        val width: Int?,
        val height: Int?,
        val hevcConfiguration: HevcConfiguration?,
        val trackEncryption: TrackEncryptionMetadata?,
        val sampleEncryptionBoxPresent: Boolean,
        val sampleAuxiliarySizesPresent: Boolean,
        val sampleAuxiliaryOffsetsPresent: Boolean,
        val sampleGroupDescriptionPresent: Boolean,
        val sampleToGroupPresent: Boolean,
        val seigSampleGroupDescription: SampleGroupDescriptionMetadata? = null,
        val seigSampleGroupDescriptionStructureComplete: Boolean = true,
        /** Number of entries in stsd. The inspector currently parses entry 1 only. */
        val sampleDescriptionCount: Int = 1,
        /** Differentiates actual encryption mappings from unrelated 'roll'/'rap ' sbgp. */
        val seigSampleToGroupPresent: Boolean = false
    )
    data class TrackFragmentDefaults(
        val trackId: Long,
        val defaultSampleDescriptionIndex: Long,
        val defaultSampleDuration: Long?,
        val defaultSampleSize: Long?,
        val defaultSampleFlags: Long? = null
    )
    data class Report(
        val majorBrand: String?,
        val compatibleBrands: List<String>,
        val topLevelBoxes: List<String>,
        val tracks: List<TrackMetadata>,
        val fragments: List<FragmentMetadata>,
        val fragmented: Boolean,
        val errors: List<String>,
        /** Sanitised trex defaults needed to interpret following fragments without retaining init bytes. */
        val fragmentDefaults: List<TrackFragmentDefaults> = emptyList(),
        /** False when [tracks] and [fragmentDefaults] were supplied from a preceding init response. */
        val initializationSegmentPresent: Boolean = tracks.isNotEmpty()
    )

    private val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex",
        "moof", "traf", "mfra", "sinf", "schi", "udta", "meta", "ilst")
    private const val MAX_BOXES = 20_000
    private const val MAX_DEPTH = 12

    fun inspect(data: ByteArray, priorInitialization: Report? = null): Report =
        inspect(ByteBuffer.wrap(data), priorInitialization)

    /** Only existing application-owned timing-box payloads cross JNI.
     * Authorization and all sample/encryption checks still use inspect().
     * No mdat, senc, IV, PSSH or license bytes are passed to this kernel.
     */
    fun nativeAudioTiming(bytes: ByteArray, initialization: Report, result: LongArray): Boolean {
        val errors = mutableListOf<String>()
        val root = parseBoxes(ByteBuffer.wrap(bytes), 0, bytes.size, 0, intArrayOf(0), errors)
        return errors.isEmpty() && timingFromBoxes(bytes, initialization, result, root)
    }

    /** Reuse only the box tree from this exact synchronous inspection.
     * Never retain offsets across fragments, tracks or protection changes. */
    fun nativeAudioTiming(bytes: ByteArray, initialization: Report, result: LongArray,
                          onTiming: (Boolean) -> Unit): Report =
        inspectOnce(ByteBuffer.wrap(bytes), initialization) { boxes ->
            val available = try {
                timingFromBoxes(bytes, initialization, result, boxes)
            } catch (_: RuntimeException) { false }
              catch (_: LinkageError) { false }
            onTiming(available)
        }

    private fun timingFromBoxes(bytes: ByteArray, initialization: Report, result: LongArray,
                                root: List<Box>): Boolean {
        if (!NativeHotPath.available()) return false
        val track = initialization.tracks.singleOrNull() ?: return false
        if (track.handler != "soun") return false
        val traf = root.singleOrNull { it.type == "moof" }?.children?.singleOrNull { it.type == "traf" } ?: return false
        val tfhd = traf.children.singleOrNull { it.type == "tfhd" } ?: return false
        val tfdt = traf.children.singleOrNull { it.type == "tfdt" } ?: return false
        val runs = traf.children.filter { it.type == "trun" }
        if (runs.size !in 1..64) return false
        val defaults = initialization.fragmentDefaults.singleOrNull { it.trackId == track.trackId }
        val parts = (listOf(tfhd, tfdt) + runs).map { box ->
            if (box.size - box.headerSize !in 8..2 * 1024 * 1024) return false
            bytes.copyOfRange(box.start + box.headerSize, box.start + box.size)
        }.toTypedArray()
        return try {
            NativeHotPath.audioMetadata(parts, longArrayOf(defaults?.defaultSampleDuration ?: -1L,
                defaults?.defaultSampleSize ?: -1L, defaults?.defaultSampleFlags ?: -1L), result)
        } finally { parts.forEach { it.fill(0) } }
    }

    /** Inspect a bounded immutable direct or heap view, without materializing
     * mdat or retaining the buffer. Do not change caller position/limit. */
    fun inspect(input: ByteBuffer, priorInitialization: Report? = null): Report =
        inspectOnce(input, priorInitialization, null)

    private fun inspectOnce(input: ByteBuffer, priorInitialization: Report?,
                            audioTiming: ((List<Box>) -> Unit)?): Report {
        val data = input.slice().order(ByteOrder.BIG_ENDIAN)
        require(data.limit() >= 8) { "Input is too small to contain an ISO-BMFF box" }
        val errors = mutableListOf<String>()
        val boxes = parseBoxes(data, 0, data.limit(), 0, intArrayOf(0), errors)
        val ftyp = boxes.firstOrNull { it.type == "ftyp" }?.let { payload(data, it) }
        val major = ftyp?.takeIf { it.remaining() >= 8 }?.let { readFourCc(it) }
        val brands = mutableListOf<String>()
        if (ftyp != null && ftyp.remaining() >= 4) {
            ftyp.position(ftyp.position() + 4)
            while (ftyp.remaining() >= 4) brands += readFourCc(ftyp)
        }
        val moov = boxes.firstOrNull { it.type == "moov" }
        val parsedTracks = moov?.children?.filter { it.type == "trak" }?.map { track(data, it, errors) }.orEmpty()
        // Media fragments normally arrive in separate HTTP responses from the init segment. Reuse
        // parsed, sanitised init metadata so fragment timing and encryption defaults can be checked
        // without retaining or replaying any init/sample bytes.
        val tracks = parsedTracks.ifEmpty { priorInitialization?.tracks.orEmpty() }
        val trackTimescales = tracks.mapNotNull { item ->
            val id = item.trackId
            val scale = item.timescale
            if (id != null && scale != null) id to scale else null
        }.toMap()
        val trackEncryptionDefaults = tracks.mapNotNull { item ->
            val id = item.trackId
            val encryption = item.trackEncryption
            if (id != null && encryption != null) id to encryption else null
        }.toMap()
        val trackMetadataById = tracks.mapNotNull { item ->
            item.trackId?.let { it to item }
        }.toMap()
        val trexDefaults = if (moov != null) {
            parseTrexDefaults(data, moov, errors)
        } else {
            priorInitialization?.fragmentDefaults.orEmpty().associate { item ->
                item.trackId to TrexDefaults(
                    item.defaultSampleDescriptionIndex, item.defaultSampleDuration, item.defaultSampleSize,
                    item.defaultSampleFlags
                )
            }
        }
        val fragments = boxes.filter { it.type == "moof" }.flatMap { moof ->
            val trafs = moof.children.filter { it.type == "traf" }
            trafs.mapIndexedNotNull { index, traf ->
                try {
                    parseFragmentTrack(
                        data, moof.start, traf, isFirstTraf = index == 0,
                        trexDefaults, trackTimescales, trackEncryptionDefaults, trackMetadataById, errors
                    )
                } catch (e: Exception) {
                    errors += "Fragment timing metadata could not be parsed: ${e.message ?: e.javaClass.simpleName}"
                    null
                }
            }
        }
        if (audioTiming != null && errors.isEmpty() && fragments.size == 1 && fragments.single().timingComplete &&
            fragments.single().trackId == priorInitialization?.tracks?.singleOrNull()?.trackId)
            audioTiming(boxes)
        return Report(
            major, brands, boxes.map { it.type }, tracks, fragments,
            boxes.any { it.type == "moof" } || boxes.any { it.type == "moov" && it.children.any { c -> c.type == "mvex" } },
            errors,
            fragmentDefaults = trexDefaults.map { (trackId, defaults) ->
                TrackFragmentDefaults(
                    trackId, defaults.defaultSampleDescriptionIndex,
                    defaults.defaultSampleDuration, defaults.defaultSampleSize, defaults.defaultSampleFlags
                )
            },
            initializationSegmentPresent = parsedTracks.isNotEmpty()
        )
    }

    private fun track(data: ByteBuffer, trak: Box, errors: MutableList<String>): TrackMetadata {
        val all = flatten(trak).toMutableList()
        val trackId = all.firstOrNull { it.type == "tkhd" }?.let { readTrackId(payload(data, it)) }
        val handler = all.firstOrNull { it.type == "hdlr" }?.let { payload(data, it) }?.let { p ->
            if (p.remaining() >= 12) { p.position(p.position() + 8); readFourCc(p) } else null
        }
        val stsdBox = all.firstOrNull { it.type == "stsd" }
        var sampleEntry: String? = null
        var width: Int? = null
        var height: Int? = null
        var sampleDescriptionCount = 0
        if (stsdBox != null) {
            val stsd = payload(data, stsdBox)
            // FullBox header (4) + entry_count (4) + first sample-entry header (8).
            if (stsd.remaining() >= 8) {
                stsd.position(stsd.position() + 4)
                val entryCount = u32(stsd)
                require(entryCount <= 256L) { "stsd entry count exceeds inspector limit" }
                sampleDescriptionCount = entryCount.toInt()
                if (entryCount > 0) {
                    require(stsd.remaining() >= 8) { "stsd is missing its first sample entry" }
                val entrySize = stsd.int.toLong() and 0xffffffffL
                sampleEntry = readFourCc(stsd)
                if (handler == "vide" && sampleEntry in setOf("avc1", "avc3", "hvc1", "hev1", "encv", "dvhe", "dvh1")) {
                    // The visual sample-entry fields begin after the 8-byte box header.
                    // Skip reserved[6], data_reference_index[2], pre_defined[2],
                    // reserved[2], and pre_defined[3][4] before width/height.
                    if (stsd.remaining() >= 28 && entrySize >= 8L + 28L) {
                        stsd.position(stsd.position() + 24)
                        width = stsd.short.toInt() and 0xffff
                        height = stsd.short.toInt() and 0xffff
                    }
                }
                val entryStart = stsdBox.start + stsdBox.headerSize + 8
                val entryEndLong = entryStart.toLong() + entrySize
                val boxEnd = stsdBox.start.toLong() + stsdBox.size
                if (entrySize >= 8 && entryEndLong <= boxEnd && entryEndLong <= data.limit().toLong()) {
                    val entryEnd = entryEndLong.toInt()
                    val childStart = when {
                        sampleEntry == "wvtt" -> entryStart + 16
                        sampleEntry == "stpp" -> {
                            var cursor = entryStart + 16
                            repeat(3) {
                                while (cursor < entryEnd && data[cursor] != 0.toByte()) cursor++
                                require(cursor < entryEnd) { "Truncated TTML sample entry" }
                                cursor++
                            }
                            cursor
                        }
                        handler == "vide" || sampleEntry in setOf("avc1", "avc3", "hvc1", "hev1", "encv", "dvhe", "dvh1") -> entryStart + 86
                        else -> entryStart + 36
                    }
                    if (childStart <= entryEnd) {
                        val entryChildren = parseBoxes(data, childStart, entryEnd, 1, intArrayOf(0), errors)
                        all += entryChildren.flatMap { flatten(it) }
                    }
                }
                }
            }
        }
        val mdhd = all.firstOrNull { it.type == "mdhd" }?.let { payload(data, it) }
        val timescale = mdhd?.let { readTimescale(it) }
        val original = all.firstOrNull { it.type == "frma" }?.let { payload(data, it) }?.takeIf { it.remaining() >= 4 }?.let { readFourCc(it) }
        val scheme = all.firstOrNull { it.type == "schm" }?.let { payload(data, it) }?.takeIf { it.remaining() >= 8 }?.let { p ->
            p.position(p.position() + 4); readFourCc(p)
        }
        val hevcBox = all.firstOrNull { it.type == "hvcC" }
        val hevcConfiguration = hevcBox?.let {
            try { parseHevcConfiguration(payload(data, it)) }
            catch (e: Exception) {
                errors += "HEVC decoder configuration could not be parsed: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        val tencBox = all.firstOrNull { it.type == "tenc" }
        val trackEncryption = tencBox?.let {
            try { parseTrackEncryption(payload(data, it)) }
            catch (e: Exception) {
                errors += "Track encryption metadata could not be parsed: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        val trackSeigDescriptions = mutableListOf<SampleGroupDescriptionMetadata>()
        var trackSeigStructureComplete = true
        all.filter { it.type == "sgpd" }.forEach { box ->
            try {
                parseSeigSgpd(payload(data, box))?.let { description ->
                    trackSeigDescriptions.add(
                        SampleGroupDescriptionMetadata(
                            version = description.version,
                            defaultSampleDescriptionIndex = description.defaultSampleDescriptionIndex,
                            entries = description.entries
                        )
                    )
                }
            } catch (e: Exception) {
                trackSeigStructureComplete = false
                errors += "Track-level seig sample-group descriptions could not be parsed"
            }
        }
        if (trackSeigDescriptions.size > 1) {
            trackSeigStructureComplete = false
            errors += "Multiple track-level seig sample-group descriptions are not supported"
        }
        var trackSeigMappingPresent = false
        all.filter { it.type == "sbgp" }.forEach { box ->
            try {
                if (parseSeigSbgp(payload(data, box)) != null) {
                    trackSeigMappingPresent = true
                }
            } catch (e: Exception) {
                trackSeigMappingPresent = true
                trackSeigStructureComplete = false
                errors += "Track-level seig sample-to-group mapping is malformed"
            }
        }
        return TrackMetadata(
            trackId, handler, timescale, sampleEntry, original, scheme,
            sampleEntry == "encv" || sampleEntry == "enca" || scheme != null, width, height,
            hevcConfiguration, trackEncryption,
            all.any { it.type == "senc" }, all.any { it.type == "saiz" }, all.any { it.type == "saio" },
            all.any { it.type == "sgpd" }, all.any { it.type == "sbgp" },
            trackSeigDescriptions.singleOrNull(), trackSeigStructureComplete,
            sampleDescriptionCount = sampleDescriptionCount,
            seigSampleToGroupPresent = trackSeigMappingPresent
        )
    }

    private data class TfhdDefaults(
        val trackId: Long,
        val baseDataOffset: Long?,
        val defaultBaseIsMoof: Boolean,
        val sampleDescriptionIndex: Long?,
        val defaultSampleDuration: Long?,
        val defaultSampleSize: Long?,
        val defaultSampleFlags: Long?,
        val durationIsEmpty: Boolean
    )

    private data class TrexDefaults(
        val defaultSampleDescriptionIndex: Long,
        val defaultSampleDuration: Long?,
        val defaultSampleSize: Long?,
        val defaultSampleFlags: Long?
    )

    private fun readTrackId(p: ByteBuffer): Long? {
        if (p.remaining() < 4) return null
        val version = u8(p)
        val creationAndModificationBytes = when (version) {
            0 -> 8
            1 -> 16
            else -> return null
        }
        if (p.remaining() < 3 + creationAndModificationBytes + 4) return null
        p.position(p.position() + 3) // FullBox flags
        p.position(p.position() + creationAndModificationBytes)
        return u32(p)
    }

    private fun parseTrexDefaults(
        data: ByteBuffer,
        moov: Box,
        errors: MutableList<String>
    ): Map<Long, TrexDefaults> {
        val defaults = mutableMapOf<Long, TrexDefaults>()
        flatten(moov).filter { it.type == "trex" }.forEach { box ->
            try {
                val p = payload(data, box)
                require(p.remaining() >= 24) { "Truncated trex box" }
                val version = u8(p)
                val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
                require(version == 0 && flags == 0) { "Unsupported trex FullBox header" }
                val trackId = u32(p)
                require(trackId > 0) { "Invalid trex track ID" }
                val defaultSampleDescriptionIndex = u32(p)
                require(defaultSampleDescriptionIndex > 0) { "Invalid trex default sample-description index" }
                val defaultDuration = u32(p).takeIf { it > 0 }
                val defaultSize = u32(p).takeIf { it > 0 }
                val defaultFlags = u32(p)
                require(!p.hasRemaining()) { "Unexpected trailing bytes in trex box" }
                defaults[trackId] = TrexDefaults(defaultSampleDescriptionIndex, defaultDuration, defaultSize, defaultFlags)
            } catch (e: Exception) {
                errors += "Track defaults could not be parsed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        return defaults
    }

    private fun parseFragmentTrack(
        data: ByteBuffer,
        moofStart: Int,
        traf: Box,
        isFirstTraf: Boolean,
        trexDefaults: Map<Long, TrexDefaults>,
        timescales: Map<Long, Long>,
        trackEncryptionDefaults: Map<Long, TrackEncryptionMetadata>,
        trackMetadataById: Map<Long, TrackMetadata>,
        errors: MutableList<String>
    ): FragmentMetadata {
        val tfhdBox = traf.children.firstOrNull { it.type == "tfhd" }
            ?: throw IllegalArgumentException("traf is missing tfhd")
        val tfhd = parseTfhd(payload(data, tfhdBox))
        val baseDecodeTime = traf.children.firstOrNull { it.type == "tfdt" }
            ?.let { parseTfdt(payload(data, it)) }
        val trex = trexDefaults[tfhd.trackId]
        // Only an absent tfhd field inherits trex. Explicit zero means no
        // usable default, but per-sample trun fields may still supply values.
        val defaultDuration = (tfhd.defaultSampleDuration ?: trex?.defaultSampleDuration)?.takeIf { it > 0 }
        val defaultSampleSize = (tfhd.defaultSampleSize ?: trex?.defaultSampleSize)?.takeIf { it > 0 }
        val defaultSampleFlags = tfhd.defaultSampleFlags ?: trex?.defaultSampleFlags
        val sampleDescriptionIndex = tfhd.sampleDescriptionIndex ?: trex?.defaultSampleDescriptionIndex
        val selectedDescriptionCount = trackMetadataById[tfhd.trackId]?.sampleDescriptionCount ?: 0
        if (sampleDescriptionIndex == null) {
            errors += "Fragment sample-description index is unavailable from tfhd/trex"
        } else {
            if (selectedDescriptionCount > 0 && sampleDescriptionIndex > selectedDescriptionCount.toLong()) {
                errors += "Fragment sample-description index exceeds the track stsd entry count"
            }
            if (sampleDescriptionIndex != 1L) {
                errors += "Alternate sample-description index $sampleDescriptionIndex is not parsed by this inspector"
            }
        }
        val truns = traf.children.filter { it.type == "trun" }
        if (tfhd.durationIsEmpty) {
            require(truns.isEmpty()) { "duration-is-empty traf must not contain trun boxes" }
        } else {
            require(truns.isNotEmpty()) { "traf is missing trun" }
        }
        val samples = mutableListOf<SampleTiming>()
        var decodeCursor = baseDecodeTime
        for (trun in truns) {
            decodeCursor = parseTrun(
                payload(data, trun),
                defaultDuration,
                defaultSampleSize,
                defaultSampleFlags,
                decodeCursor,
                samples
            )
        }
        val totalDuration = if (samples.isNotEmpty() && samples.all { it.durationTicks != null }) {
            samples.fold(0L) { total, item -> Math.addExact(total, item.durationTicks!!) }
        } else null
        val sampleGroupEncryption = try {
            parseSampleGroupEncryption(
                data, traf, samples.size, trackMetadataById[tfhd.trackId], errors
            )
        } catch (e: Exception) {
            errors += "Sample-group encryption metadata could not be parsed: ${e.message ?: e.javaClass.simpleName}"
            SampleGroupParseResult(present = true, complete = false, metadata = null)
        }
        val sencBox = traf.children.firstOrNull { it.type == "senc" }
        val senc = sencBox?.let { box ->
            try {
                val effectiveSampleIvSizes = if (sampleGroupEncryption.complete) {
                    resolveSampleIvSizes(
                        samples.size,
                        trackEncryptionDefaults[tfhd.trackId],
                        sampleGroupEncryption.metadata
                    )
                } else null
                parseSencSummary(
                    payload(data, box),
                    trackEncryptionDefaults[tfhd.trackId],
                    effectiveSampleIvSizes = effectiveSampleIvSizes,
                    hasSeigOverrides = sampleGroupEncryption.present,
                    forceIncomplete = !sampleGroupEncryption.complete ||
                        (sampleGroupEncryption.present && effectiveSampleIvSizes == null)
                )
            } catch (e: Exception) {
                errors += "Sample encryption structure could not be parsed: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        val saizBox = traf.children.firstOrNull { it.type == "saiz" }
        val saioBox = traf.children.firstOrNull { it.type == "saio" }
        val saiz = saizBox?.let { box ->
            try { parseSaiz(payload(data, box)) }
            catch (e: Exception) {
                errors += "Sample auxiliary size metadata could not be parsed: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        val saio = saioBox?.let { box ->
            try { parseSaio(payload(data, box)) }
            catch (e: Exception) {
                errors += "Sample auxiliary offset metadata could not be parsed: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        val sencAuxiliarySizesMatch = if (sencBox != null && saiz != null && senc?.structureComplete == true) {
            senc.sampleCount == saiz.sampleCount &&
                senc.samples.size == saiz.sampleInfoSizes.size &&
                senc.samples.indices.all { index ->
                    val sample = senc.samples[index]
                    val expectedSize = sample.ivSize.toLong() +
                        (sample.subsampleRanges?.let { 2L + 6L * it.size } ?: 0L)
                    expectedSize == saiz.sampleInfoSizes[index].toLong()
                }
        } else true
        val expectedProtectionScheme = trackMetadataById[tfhd.trackId]?.protectionScheme
        val auxiliarySchemeMatches =
            saiz?.auxiliaryInfoType == null ||
                saiz.auxiliaryInfoType == expectedProtectionScheme
        val auxiliaryParameterSupported =
            (saiz?.auxiliaryInfoParameter == null || saiz.auxiliaryInfoParameter == 0L) &&
                (saio?.auxiliaryInfoParameter == null || saio.auxiliaryInfoParameter == 0L)
        val sampleAuxiliaryInfoStructureComplete =
            saiz != null && saio != null &&
                saiz.sampleCount == samples.size.toLong() &&
                (saio.offsets.size == 1 || saio.offsets.size == samples.size) &&
                saiz.auxiliaryInfoType == saio.auxiliaryInfoType &&
                saiz.auxiliaryInfoParameter == saio.auxiliaryInfoParameter &&
                auxiliarySchemeMatches && auxiliaryParameterSupported &&
                sencAuxiliarySizesMatch
        if ((saizBox != null || saioBox != null) && !sampleAuxiliaryInfoStructureComplete) {
            errors += "saiz/saio structure is incomplete or inconsistent with the fragment sample/encryption metadata"
        }
        val sampleAuxiliaryMetadata = if (saiz != null && saio != null) {
            SampleAuxiliaryMetadata(
                saiz.auxiliaryInfoType,
                saiz.auxiliaryInfoParameter,
                saiz.sampleCount,
                saiz.defaultSampleInfoSize,
                saiz.sampleInfoSizes,
                saio.offsets
            )
        } else null
        val effectiveSampleIvSizes = if (sampleGroupEncryption.complete) {
            resolveSampleIvSizes(samples.size, trackEncryptionDefaults[tfhd.trackId], sampleGroupEncryption.metadata)
        } else null
        // ISO-BMFF defines the first traf's implicit base-data-offset as the enclosing moof
        // when neither base_data_offset nor default-base-is-moof is present. Later trafs may
        // inherit the prior traf's data end; this inspector does not guess that boundary.
        val auxiliaryBaseOffset = tfhd.baseDataOffset ?: when {
            tfhd.defaultBaseIsMoof || isFirstTraf -> moofStart.toLong()
            else -> null
        }
        val externalAuxiliary = if (sencBox == null && saiz != null && saio != null) {
            try {
                if (auxiliaryBaseOffset == null) {
                    throw IllegalArgumentException(
                        "saio payload base is ambiguous; tfhd must provide base_data_offset or default-base-is-moof"
                    )
                }
                if ((saiz.auxiliaryInfoParameter ?: 0L) != 0L ||
                    (saio.auxiliaryInfoParameter ?: 0L) != 0L) {
                    throw IllegalArgumentException(
                        "Unsupported CENC auxiliary-info parameter; multi-key/multi-IV layouts are not parsed"
                    )
                }
                val expectedScheme = trackMetadataById[tfhd.trackId]?.protectionScheme
                if (saiz.auxiliaryInfoType != null && saiz.auxiliaryInfoType != expectedScheme) {
                    throw IllegalArgumentException(
                        "CENC auxiliary-info type does not match the track protection scheme"
                    )
                }
                if (effectiveSampleIvSizes == null) {
                    throw IllegalArgumentException(
                        "effective per-sample IV sizes are unavailable from tenc/seig metadata"
                    )
                }
                parseExternalAuxiliaryRecords(
                    data, auxiliaryBaseOffset, saio.offsets, saiz.sampleInfoSizes,
                    effectiveSampleIvSizes, samples
                )
            } catch (e: Exception) {
                errors += "External sample auxiliary payload could not be verified: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        } else null
        val sampleEncryptionRangesCoverSamples = senc?.let { summary ->
            if (!summary.structureComplete || summary.sampleCount != samples.size.toLong()) {
                false
            } else if (!summary.subsampleEncryption) {
                true
            } else {
                summary.samples.size == samples.size && summary.samples.indices.all { index ->
                    val sampleSize = samples[index].sampleSizeBytes ?: return@all false
                    val ranges = summary.samples[index].subsampleRanges ?: return@all false
                    val coveredBytes = ranges.fold(0L) { total, range ->
                        Math.addExact(total, Math.addExact(range.clearBytes.toLong(), range.encryptedBytes))
                    }
                    coveredBytes == sampleSize
                }
            }
        } == true || externalAuxiliary?.rangesCoverSamples == true
        return FragmentMetadata(
            trackId = tfhd.trackId,
            timescale = timescales[tfhd.trackId],
            baseDecodeTimeTicks = baseDecodeTime,
            sampleCount = samples.size,
            totalDurationTicks = totalDuration,
            sampleTimings = samples,
            timingComplete = !tfhd.durationIsEmpty && baseDecodeTime != null && samples.isNotEmpty() &&
                samples.all { it.decodeTimeTicks != null && it.durationTicks != null },
            sampleEncryptionBoxPresent = sencBox != null,
            subsampleEncryptionSignalled = senc?.subsampleEncryption ?: externalAuxiliary?.samples
                ?.map { it.subsampleRanges != null }?.distinct()?.singleOrNull(),
            sampleEncryptionCount = senc?.sampleCount,
            sampleAuxiliarySizesPresent = traf.children.any { it.type == "saiz" },
            sampleAuxiliaryOffsetsPresent = traf.children.any { it.type == "saio" },
            sampleGroupDescriptionPresent = traf.children.any { it.type == "sgpd" },
            sampleToGroupPresent = traf.children.any { it.type == "sbgp" },
            durationIsEmpty = tfhd.durationIsEmpty,
            sampleEncryptionStructureComplete = senc?.structureComplete == true ||
                externalAuxiliary?.structureComplete == true,
            sampleEncryptionMetadata = senc?.samples ?: externalAuxiliary?.samples.orEmpty(),
            sencOverrideIvSize = senc?.overrideIvSize,
            sencOverrideKidIdentity = senc?.overrideKidIdentity,
            sampleEncryptionRangesCoverSamples = sampleEncryptionRangesCoverSamples,
            sampleAuxiliaryInfoStructureComplete = sampleAuxiliaryInfoStructureComplete,
            sampleAuxiliaryPayloadStructureComplete =
                senc?.structureComplete == true || externalAuxiliary?.structureComplete == true,
            sampleAuxiliaryPayloadSampleCount = externalAuxiliary?.samples?.size
                ?: senc?.samples?.size ?: 0,
            sampleAuxiliaryMetadata = sampleAuxiliaryMetadata,
            sampleGroupEncryptionPresent = sampleGroupEncryption.present,
            sampleGroupEncryptionStructureComplete = sampleGroupEncryption.complete,
            sampleGroupEncryptionMetadata = sampleGroupEncryption.metadata,
            sampleDescriptionIndex = sampleDescriptionIndex
        )
    }

    private data class ExternalAuxiliaryParseResult(
        val structureComplete: Boolean,
        val samples: List<SampleEncryptionMetadata>,
        val rangesCoverSamples: Boolean
    )

    /**
     * Reads only the auxiliary-record structure addressed by saio/saiz. IV bytes are skipped
     * in place and never copied, retained, compared, or logged. Clear/encrypted byte-range
     * lengths are retained solely as structural metadata.
     *
     * This bounded subset accepts one offset for a contiguous sample-record run, or one offset
     * per sample. Other chunk-group layouts fail closed instead of guessing their boundaries.
     */
    private fun parseExternalAuxiliaryRecords(
        data: ByteBuffer,
        baseOffset: Long,
        offsets: List<Long>,
        sizes: List<Int>,
        ivSizes: List<Int>,
        samples: List<SampleTiming>
    ): ExternalAuxiliaryParseResult {
        require(sizes.size == samples.size && ivSizes.size == samples.size) {
            "saiz/IV/sample count mismatch"
        }
        require(offsets.size == 1 || offsets.size == samples.size) {
            "Only one contiguous saio offset or one offset per sample is supported"
        }
        val starts = ArrayList<Long>(samples.size)
        if (offsets.size == 1) {
            var cursor = Math.addExact(baseOffset, offsets.single())
            sizes.forEach { size ->
                starts += cursor
                cursor = Math.addExact(cursor, size.toLong())
            }
        } else {
            offsets.forEach { offset -> starts += Math.addExact(baseOffset, offset) }
        }

        val ranges = starts.indices.map { index ->
            val start = starts[index]
            val size = sizes[index]
            require(size >= 0) { "Negative saiz entry size" }
            val end = Math.addExact(start, size.toLong())
            require(start >= 0 && end <= data.limit().toLong()) {
                "saio sample auxiliary record lies outside the supplied media segment"
            }
            start to end
        }
        val sortedRanges = ranges.sortedBy { it.first }
        for (index in 1 until sortedRanges.size) {
            require(sortedRanges[index - 1].second <= sortedRanges[index].first) {
                "saio sample auxiliary records overlap"
            }
        }

        val parsed = ArrayList<SampleEncryptionMetadata>(samples.size)
        var allSubsampleRangesCoverSamples = true
        for (index in samples.indices) {
            val start = starts[index].toInt()
            val size = sizes[index]
            val ivSize = ivSizes[index]
            require(ivSize in setOf(0, 8, 16)) {
                "Unsupported effective per-sample IV size"
            }
            require(size >= ivSize) {
                "saiz record is shorter than its effective IV"
            }
            val record = region(data, start, size)
            val ivIdentity = if (ivSize > 0) {
                readProtectedFingerprint(record, ivSize, "iv")
            } else null
            val subsamples = if (!record.hasRemaining()) {
                null
            } else {
                require(record.remaining() >= 2) {
                    "External auxiliary record has a truncated subsample count"
                }
                val count = u16(record)
                require(record.remaining() == count * 6) {
                    "External auxiliary subsample table length does not match saiz"
                }
                List(count) {
                    SubsampleEncryptionRange(u16(record), u32(record))
                }
            }
            if (subsamples != null) {
                val sampleSize = samples[index].sampleSizeBytes
                val covered = subsamples.fold(0L) { total, item ->
                    Math.addExact(total, Math.addExact(item.clearBytes.toLong(), item.encryptedBytes))
                }
                if (sampleSize == null || covered != sampleSize) {
                    allSubsampleRangesCoverSamples = false
                }
            }
            parsed += SampleEncryptionMetadata(ivSize, subsamples, ivIdentity)
        }
        return ExternalAuxiliaryParseResult(true, parsed, allSubsampleRangesCoverSamples)
    }

    private fun parseTfhd(p: ByteBuffer): TfhdDefaults {
        require(p.remaining() >= 8) { "Truncated tfhd box" }
        val version = u8(p)
        require(version == 0) { "Unsupported tfhd version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        val knownFlags = 0x000001 or 0x000002 or 0x000008 or 0x000010 or 0x000020 or
            0x010000 or 0x020000
        require((flags and knownFlags.inv()) == 0) { "Unsupported tfhd flags" }
        val trackId = u32(p)
        require(trackId > 0) { "Invalid tfhd track ID" }
        val baseDataOffsetPresent = (flags and 0x000001) != 0
        val defaultBaseIsMoof = (flags and 0x020000) != 0
        require(!(baseDataOffsetPresent && defaultBaseIsMoof)) {
            "tfhd cannot set both base-data-offset-present and default-base-is-moof"
        }
        val baseDataOffset = if (baseDataOffsetPresent) readUnsignedLong(p) else null
        val sampleDescriptionIndex = if ((flags and 0x000002) != 0) {
            u32(p).also { require(it > 0) { "Invalid tfhd sample-description index" } }
        } else null
        val defaultDuration = if ((flags and 0x000008) != 0) u32(p) else null
        val defaultSampleSize = if ((flags and 0x000010) != 0) u32(p) else null
        val defaultSampleFlags = if ((flags and 0x000020) != 0) u32(p) else null
        require(!p.hasRemaining()) { "Unexpected trailing bytes in tfhd box" }
        return TfhdDefaults(
            trackId, baseDataOffset, defaultBaseIsMoof, sampleDescriptionIndex,
            defaultDuration, defaultSampleSize, defaultSampleFlags, (flags and 0x010000) != 0
        )
    }

    private fun parseTfdt(p: ByteBuffer): Long {
        require(p.remaining() >= 8) { "Truncated tfdt box" }
        val version = u8(p)
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require(flags == 0) { "Unsupported tfdt flags" }
        val time = when (version) {
            0 -> u32(p)
            1 -> readUnsignedLong(p)
            else -> throw IllegalArgumentException("Unsupported tfdt version $version")
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in tfdt box" }
        return time
    }

    private fun parseTrun(
        p: ByteBuffer,
        defaultDuration: Long?,
        defaultSampleSize: Long?,
        defaultSampleFlags: Long?,
        initialDecodeTime: Long?,
        output: MutableList<SampleTiming>
    ): Long? {
        require(p.remaining() >= 8) { "Truncated trun box" }
        val version = u8(p)
        require(version in 0..1) { "Unsupported trun version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        val knownFlags = 0x000001 or 0x000004 or 0x000100 or 0x000200 or 0x000400 or 0x000800
        require((flags and knownFlags.inv()) == 0) { "Unsupported trun flags" }
        val countLong = u32(p)
        require(countLong <= MAX_FRAGMENT_SAMPLES.toLong() - output.size) {
            "Fragment sample count exceeds limit"
        }
        val count = countLong.toInt()
        if ((flags and 0x000001) != 0) skip(p, 4) // data_offset
        require(!((flags and 0x000004) != 0 && (flags and 0x000400) != 0)) {
            "trun cannot signal both first_sample_flags and per-sample sample_flags"
        }
        val firstSampleFlags = if ((flags and 0x000004) != 0) u32(p) else null
        var cursor = initialDecodeTime
        repeat(count) {
            val duration = if ((flags and 0x000100) != 0) u32(p) else defaultDuration
            val sampleSize = if ((flags and 0x000200) != 0) u32(p) else defaultSampleSize
            val sampleFlags = when {
                (flags and 0x000400) != 0 -> u32(p)
                it == 0 && firstSampleFlags != null -> firstSampleFlags
                else -> defaultSampleFlags
            }
            val compositionOffset = if ((flags and 0x000800) != 0) {
                if (version == 1) readSignedInt(p) else u32(p)
            } else 0L
            val presentationTime = cursor?.let { Math.addExact(it, compositionOffset) }
            output += SampleTiming(cursor, presentationTime, duration, compositionOffset, sampleSize, sampleFlags)
            cursor = if (cursor != null && duration != null) Math.addExact(cursor, duration) else null
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in trun box" }
        return cursor
    }

    private data class SaizMetadata(
        val auxiliaryInfoType: String?,
        val auxiliaryInfoParameter: Long?,
        val defaultSampleInfoSize: Int,
        val sampleCount: Long,
        val sampleInfoSizes: List<Int>
    )

    private data class SaioMetadata(
        val auxiliaryInfoType: String?,
        val auxiliaryInfoParameter: Long?,
        val offsets: List<Long>
    )

    private fun parseSaiz(p: ByteBuffer): SaizMetadata {
        require(p.remaining() >= 9) { "Truncated saiz box" }
        val version = u8(p)
        require(version == 0) { "Unsupported saiz version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require((flags and 0xfffffe) == 0) { "Unsupported saiz flags" }
        val auxiliaryInfoType = if ((flags and 1) != 0) readFourCc(p) else null
        val auxiliaryInfoParameter = if ((flags and 1) != 0) u32(p) else null
        val defaultSize = u8(p)
        val count = u32(p)
        require(count <= MAX_FRAGMENT_SAMPLES.toLong()) { "saiz sample count exceeds limit" }
        val sizes = if (defaultSize == 0) {
            List(count.toInt()) { u8(p) }
        } else {
            List(count.toInt()) { defaultSize }
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in saiz box" }
        return SaizMetadata(auxiliaryInfoType, auxiliaryInfoParameter, defaultSize, count, sizes)
    }

    private fun parseSaio(p: ByteBuffer): SaioMetadata {
        require(p.remaining() >= 8) { "Truncated saio box" }
        val version = u8(p)
        require(version in 0..1) { "Unsupported saio version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require((flags and 0xfffffe) == 0) { "Unsupported saio flags" }
        val auxiliaryInfoType = if ((flags and 1) != 0) readFourCc(p) else null
        val auxiliaryInfoParameter = if ((flags and 1) != 0) u32(p) else null
        val count = u32(p)
        require(count <= MAX_FRAGMENT_SAMPLES.toLong()) { "saio entry count exceeds limit" }
        val offsets = List(count.toInt()) {
            if (version == 0) u32(p) else readUnsignedLong(p)
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in saio box" }
        return SaioMetadata(auxiliaryInfoType, auxiliaryInfoParameter, offsets)
    }

    private data class ParsedSeigDescription(
        val version: Int,
        val defaultSampleDescriptionIndex: Long,
        val entries: List<SeigProtectionEntry>
    )

    private data class ParsedSeigMapping(
        val runs: List<SampleGroupRun>
    )

    private data class SampleGroupParseResult(
        val present: Boolean,
        val complete: Boolean,
        val metadata: SampleGroupEncryptionMetadata?
    )

    private fun parseSampleGroupEncryption(
        data: ByteBuffer,
        traf: Box,
        sampleCount: Int,
        trackMetadata: TrackMetadata?,
        errors: MutableList<String>
    ): SampleGroupParseResult {
        val sgpdBoxes = traf.children.filter { it.type == "sgpd" }
        val sbgpBoxes = traf.children.filter { it.type == "sbgp" }
        var parseFailed = false
        val descriptions = sgpdBoxes.mapNotNull { box ->
            try { parseSeigSgpd(payload(data, box)) }
            catch (e: Exception) {
                parseFailed = true
                errors += "seig sample-group descriptions could not be parsed"
                null
            }
        }
        val mappings = sbgpBoxes.mapNotNull { box ->
            try { parseSeigSbgp(payload(data, box)) }
            catch (e: Exception) {
                parseFailed = true
                errors += "seig sample-to-group mapping could not be parsed"
                null
            }
        }
        val description = descriptions.singleOrNull()
        val mapping = mappings.singleOrNull()
        val trackDescription = trackMetadata?.seigSampleGroupDescription
        val trackDescriptionComplete = trackMetadata?.seigSampleGroupDescriptionStructureComplete ?: true
        val trackEntries = trackDescription?.entries.orEmpty()
        val localEntries = description?.entries.orEmpty()
        val localDefaultIndex = description?.defaultSampleDescriptionIndex ?: 0L
        val trackDefaultIndex = trackDescription?.defaultSampleDescriptionIndex ?: 0L

        // A v2 fragment sgpd supplies the default for this fragment, including an explicit
        // zero ("no group"). If the fragment has no v2 default, fall back to the track sgpd.
        val effectiveDefaultIndex = if (description?.version?.let { it >= 2 } == true) {
            if (localDefaultIndex > 0) 0x10000L + localDefaultIndex else 0L
        } else {
            trackDefaultIndex
        }
        val present = descriptions.isNotEmpty() || mappings.isNotEmpty() ||
            !trackDescriptionComplete || trackDefaultIndex > 0
        if (parseFailed) return SampleGroupParseResult(true, false, null)
        if (!present) return SampleGroupParseResult(false, true, null)
        if (descriptions.size > 1 || mappings.size > 1) {
            errors += "Multiple seig sample-group boxes are not supported"
            return SampleGroupParseResult(true, false, null)
        }
        if (!trackDescriptionComplete) {
            errors += "Track-level seig sample-group descriptions are incomplete"
            return SampleGroupParseResult(true, false, null)
        }
        if (localDefaultIndex > localEntries.size.toLong() ||
            trackDefaultIndex > trackEntries.size.toLong()) {
            errors += "seig default sample-description index is out of range"
            return SampleGroupParseResult(true, false, null)
        }

        // sgpd in traf is fragment-local; its sbgp indices occupy the 0x10001+ range.
        // Lower 1-based indices refer to sgpd entries in the track's stbl.
        val combinedEntries = buildList {
            trackEntries.forEachIndexed { index, entry ->
                add(entry.copy(entryIndex = index + 1))
            }
            localEntries.forEachIndexed { index, entry ->
                add(entry.copy(entryIndex = 0x10001 + index))
            }
        }

        val runs = mapping?.runs?.toMutableList() ?: mutableListOf()
        if (mapping != null && runs.isEmpty() && sampleCount > 0) {
            errors += "seig sample-to-group mapping is empty"
            return SampleGroupParseResult(true, false, null)
        }

        var mappedSamples = 0L
        for (run in runs) {
            require(run.sampleCount > 0) { "seig sample-to-group run has zero samples" }
            mappedSamples = Math.addExact(mappedSamples, run.sampleCount)
            require(mappedSamples <= sampleCount.toLong()) {
                "seig sample-to-group sample count exceeds fragment samples"
            }
        }
        if (mappedSamples < sampleCount.toLong()) {
            // ISO/IEC 14496-12 Amd.3: unmapped samples use the applicable sgpd default,
            // or no group when that default index is zero.
            runs += SampleGroupRun(sampleCount.toLong() - mappedSamples, effectiveDefaultIndex)
        }

        val resolvedRuns = mutableListOf<SampleGroupRun>()
        for (run in runs) {
            val index = run.groupDescriptionIndex
            if (index == 0L) {
                resolvedRuns += run
            } else if (index in 1L..0xffffL) {
                require(index <= trackEntries.size.toLong()) {
                    "seig mapping references a missing track-level description"
                }
                resolvedRuns += run
            } else if (index in 0x10001L..0x1ffffL) {
                val localIndex = index - 0x10000L
                require(localIndex <= localEntries.size.toLong()) {
                    "seig mapping references a missing fragment-local description"
                }
                resolvedRuns += run
            } else {
                throw IllegalArgumentException("Unsupported seig group-description index scope")
            }
        }

        val metadata = SampleGroupEncryptionMetadata(
            descriptionVersion = description?.version,
            defaultSampleDescriptionIndex = effectiveDefaultIndex,
            entries = combinedEntries,
            runs = resolvedRuns
        )
        return SampleGroupParseResult(true, true, metadata)
    }

    /**
     * Resolve the effective per-sample IV byte count after applying seig sample-group runs.
     * A group index of zero inherits the track tenc default. Non-zero indices resolve against
     * the already scope-qualified track/fragment entry indexes. No KID or IV value is read.
     */
    private fun resolveSampleIvSizes(
        sampleCount: Int,
        trackEncryption: TrackEncryptionMetadata?,
        sampleGroups: SampleGroupEncryptionMetadata?
    ): List<Int>? {
        val trackIvSize = trackEncryption?.let {
            if (it.defaultIsProtected) it.perSampleIvSize else 0
        }
        if (sampleGroups == null) {
            return trackIvSize?.let { ivSize -> List(sampleCount) { ivSize } }
        }

        val entriesByIndex = sampleGroups.entries.associateBy { it.entryIndex.toLong() }
        val result = ArrayList<Int>(sampleCount)
        for (run in sampleGroups.runs) {
            val ivSize = if (run.groupDescriptionIndex == 0L) {
                trackIvSize ?: return null
            } else {
                val entry = entriesByIndex[run.groupDescriptionIndex] ?: return null
                if (entry.isProtected) entry.perSampleIvSize else 0
            }
            if (run.sampleCount > (sampleCount - result.size).toLong()) return null
            repeat(run.sampleCount.toInt()) { result += ivSize }
        }
        return result.takeIf { it.size == sampleCount }
    }

    private fun parseSeigSgpd(p: ByteBuffer): ParsedSeigDescription? {
        require(p.remaining() >= 8) { "Truncated sgpd box" }
        val version = u8(p)
        require(version in 0..2) { "Unsupported sgpd version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require(flags == 0) { "Unsupported sgpd flags" }
        val groupingType = readFourCc(p)
        if (groupingType != "seig") return null
        val defaultLength = if (version >= 1) u32(p) else 0L
        val defaultIndex = if (version >= 2) u32(p) else 0L
        val entryCount = u32(p)
        require(entryCount <= MAX_FRAGMENT_SAMPLES.toLong()) { "sgpd entry count exceeds limit" }
        val entries = ArrayList<SeigProtectionEntry>(entryCount.toInt())
        repeat(entryCount.toInt()) { index ->
            val parsed = if (version >= 1 && defaultLength == 0L) {
                val descriptionLength = u32(p)
                require(descriptionLength in 20L..256L) { "Invalid seig description length" }
                val bytes = ByteArray(descriptionLength.toInt())
                try {
                    p.get(bytes)
                    parseSeigEntry(ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN), index + 1)
                } finally {
                    bytes.fill(0)
                }
            } else if (version >= 1 && defaultLength > 0L) {
                require(defaultLength in 20L..256L) { "Invalid default seig description length" }
                val bytes = ByteArray(defaultLength.toInt())
                try {
                    p.get(bytes)
                    parseSeigEntry(ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN), index + 1)
                } finally {
                    bytes.fill(0)
                }
            } else {
                parseSeigEntry(p, index + 1)
            }
            entries += parsed
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in seig sgpd" }
        return ParsedSeigDescription(version, defaultIndex, entries)
    }

    private fun parseSeigEntry(p: ByteBuffer, index: Int): SeigProtectionEntry {
        require(p.remaining() >= 20) { "Truncated seig sample-group entry" }
        // ISO/IEC 23001-7:2023 assigns the high bit to multi_key_flag. This parser models a
        // single KID per sample and intentionally rejects multi-key entries instead of
        // treating their key_count and repeated KID/IV tuples as the legacy single-key layout.
        val multiKeyAndReserved = u8(p)
        require(multiKeyAndReserved == 0) { "Unsupported seig multi-key/reserved flags" }
        val pattern = u8(p)
        val cryptByteBlock = pattern ushr 4
        val skipByteBlock = pattern and 0x0f
        val protectedValue = u8(p)
        require(protectedValue in 0..1) { "Invalid seig isProtected value" }
        val perSampleIvSize = u8(p)
        require(perSampleIvSize in setOf(0, 8, 16)) { "Unsupported seig per-sample IV size" }
        val kidIdentity = readProtectedFingerprint(p, 16, "kid")
        val isProtected = protectedValue == 1
        var constantIvSize: Int? = null
        var constantIvIdentity: ProtectedValueFingerprint? = null
        if (isProtected && perSampleIvSize == 0) {
            val size = u8(p)
            require(size == 8 || size == 16) { "Unsupported seig constant IV size" }
            constantIvIdentity = readProtectedFingerprint(p, size, "iv")
            constantIvSize = size
        }
        if (!isProtected) {
            require(perSampleIvSize == 0) { "Clear seig group must not specify a per-sample IV" }
        }
        return SeigProtectionEntry(
            entryIndex = index,
            isProtected = isProtected,
            perSampleIvSize = perSampleIvSize,
            cryptByteBlock = cryptByteBlock,
            skipByteBlock = skipByteBlock,
            constantIvSize = constantIvSize,
            kidIdentity = kidIdentity,
            constantIvIdentity = constantIvIdentity
        )
    }

    private fun parseSeigSbgp(p: ByteBuffer): ParsedSeigMapping? {
        require(p.remaining() >= 8) { "Truncated sbgp box" }
        val version = u8(p)
        require(version in 0..1) { "Unsupported sbgp version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require(flags == 0) { "Unsupported sbgp flags" }
        val groupingType = readFourCc(p)
        if (groupingType != "seig") return null
        if (version == 1) skip(p, 4) // grouping_type_parameter
        val entryCount = u32(p)
        require(entryCount <= MAX_FRAGMENT_SAMPLES.toLong()) { "sbgp entry count exceeds limit" }
        val runs = ArrayList<SampleGroupRun>(entryCount.toInt())
        repeat(entryCount.toInt()) {
            val sampleCount = u32(p)
            val groupDescriptionIndex = u32(p)
            require(sampleCount > 0) { "sbgp run has zero sample_count" }
            runs += SampleGroupRun(sampleCount, groupDescriptionIndex)
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in seig sbgp" }
        return ParsedSeigMapping(runs)
    }

    private data class SencSummary(
        val sampleCount: Long,
        val subsampleEncryption: Boolean,
        val structureComplete: Boolean,
        val samples: List<SampleEncryptionMetadata>,
        val overrideIvSize: Int?,
        val overrideKidIdentity: ProtectedValueFingerprint?
    )

    private fun parseSencSummary(
        p: ByteBuffer,
        trackEncryption: TrackEncryptionMetadata?,
        effectiveSampleIvSizes: List<Int>? = null,
        hasSeigOverrides: Boolean = false,
        forceIncomplete: Boolean = false
    ): SencSummary {
        require(p.remaining() >= 8) { "Truncated senc box" }
        val version = u8(p)
        require(version == 0) { "Unsupported senc version $version" }
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require((flags and 0xfffffc) == 0) { "Unsupported senc flags" }
        var overrideIvSize: Int? = null
        var overrideKidIdentity: ProtectedValueFingerprint? = null
        if ((flags and 0x000001) != 0) {
            skip(p, 3) // algorithm_id: not needed for structural analysis
            overrideIvSize = u8(p)
            require(overrideIvSize == 0 || overrideIvSize == 8 || overrideIvSize == 16) {
                "Unsupported senc override IV size"
            }
            overrideKidIdentity = readProtectedFingerprint(p, 16, "kid")
        }
        val sampleCount = u32(p)
        require(sampleCount <= MAX_FRAGMENT_SAMPLES.toLong()) {
            "senc sample count exceeds limit"
        }
        val subsampleEncryption = (flags and 0x000002) != 0

        // Do not parse record bytes when seig resolution is incomplete. The legacy PIFF
        // override carries one IV_size for the whole senc box, while seig can change IV size
        // per sample. Parse the combination only when the resolved per-sample widths all agree
        // with that single override width; otherwise the record boundaries are ambiguous.
        if (forceIncomplete) {
            return SencSummary(sampleCount, subsampleEncryption, false, emptyList(), overrideIvSize, overrideKidIdentity)
        }
        val overrideIvSizeValue = overrideIvSize
        if (hasSeigOverrides && overrideIvSizeValue != null) {
            val groupIvSizes = effectiveSampleIvSizes
            if (groupIvSizes == null ||
                groupIvSizes.size != sampleCount.toInt() ||
                groupIvSizes.any { it != overrideIvSizeValue }
            ) {
                return SencSummary(sampleCount, subsampleEncryption, false, emptyList(), overrideIvSize, overrideKidIdentity)
            }
        }

        // PIFF senc override supplies the single IV width for this record table. If a seig
        // mapping is also present, the equality check above proves that every mapped sample
        // uses that same width. Only process-local keyed identities are retained for comparison.
        val ivSizes: List<Int> = when {
            overrideIvSizeValue != null -> List(sampleCount.toInt()) { overrideIvSizeValue }
            effectiveSampleIvSizes != null -> effectiveSampleIvSizes
                .takeIf { it.size == sampleCount.toInt() }
            else -> trackEncryption?.let {
                val defaultSize = if (it.defaultIsProtected) it.perSampleIvSize else 0
                List(sampleCount.toInt()) { defaultSize }
            }
        } ?: return SencSummary(sampleCount, subsampleEncryption, false, emptyList(), overrideIvSize, overrideKidIdentity)

        val samples = ArrayList<SampleEncryptionMetadata>(sampleCount.toInt())
        var totalSubsampleEntries = 0L
        repeat(sampleCount.toInt()) { sampleIndex ->
            val effectiveIvSize = ivSizes[sampleIndex]
            val ivIdentity = if (effectiveIvSize > 0) {
                readProtectedFingerprint(p, effectiveIvSize, "iv")
            } else null
            val ranges: List<SubsampleEncryptionRange>? = if (subsampleEncryption) {
                val count = u16(p)
                totalSubsampleEntries = Math.addExact(totalSubsampleEntries, count.toLong())
                require(totalSubsampleEntries <= MAX_TOTAL_SUBSAMPLE_ENTRIES) {
                    "senc subsample entry count exceeds limit"
                }
                val entries = ArrayList<SubsampleEncryptionRange>(count)
                repeat(count) {
                    val clearBytes = u16(p)
                    val encryptedBytes = u32(p)
                    entries.add(SubsampleEncryptionRange(clearBytes, encryptedBytes))
                }
                entries
            } else null
            samples += SampleEncryptionMetadata(effectiveIvSize, ranges, ivIdentity)
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in senc box" }
        return SencSummary(sampleCount, subsampleEncryption, true, samples, overrideIvSize, overrideKidIdentity)
    }

    private fun skip(p: ByteBuffer, count: Int) {
        require(count >= 0 && p.remaining() >= count) { "Truncated ISO-BMFF field" }
        p.position(p.position() + count)
    }

    private fun readUnsignedLong(p: ByteBuffer): Long {
        require(p.remaining() >= 8) { "Truncated 64-bit time field" }
        val value = p.long
        require(value >= 0) { "64-bit media time exceeds supported signed range" }
        return value
    }

    private fun readSignedInt(p: ByteBuffer): Long {
        require(p.remaining() >= 4) { "Truncated signed composition offset" }
        return p.int.toLong()
    }

    private const val MAX_FRAGMENT_SAMPLES = 100_000
    private const val MAX_TOTAL_SUBSAMPLE_ENTRIES = 1_000_000L

    private fun parseHevcConfiguration(p: ByteBuffer): HevcConfiguration {
        require(p.remaining() >= 23) { "Truncated hvcC record" }
        val version = u8(p)
        require(version == 1) { "Unsupported hvcC configuration version $version" }
        val profileByte = u8(p)
        val profileSpace = profileByte ushr 6
        val tierFlag = ((profileByte ushr 5) and 1) != 0
        val profileIdc = profileByte and 0x1f
        val compatibility = u32(p)
        val constraints = (u32(p) shl 16) or u16(p).toLong()
        val level = u8(p)
        val segmentationField = u16(p)
        require((segmentationField and 0xf000) == 0xf000) { "Invalid hvcC spatial segmentation reserved bits" }
        val parallelismField = u8(p)
        require((parallelismField and 0xfc) == 0xfc) { "Invalid hvcC parallelism reserved bits" }
        val chromaField = u8(p)
        require((chromaField and 0xfc) == 0xfc) { "Invalid hvcC chroma reserved bits" }
        val lumaDepthField = u8(p)
        require((lumaDepthField and 0xf8) == 0xf8) { "Invalid hvcC luma bit-depth reserved bits" }
        val chromaDepthField = u8(p)
        require((chromaDepthField and 0xf8) == 0xf8) { "Invalid hvcC chroma bit-depth reserved bits" }
        val averageFrameRate = u16(p)
        val packed = u8(p)
        val constantFrameRate = packed ushr 6
        val temporalLayers = (packed ushr 3) and 0x07
        val temporalIdNested = ((packed ushr 2) and 1) != 0
        val nalLengthSize = (packed and 0x03) + 1
        val arrayCount = u8(p)
        require(arrayCount <= 64) { "hvcC contains too many NAL arrays" }

        val vpsNals = mutableListOf<ByteArray>()
        val spsNals = mutableListOf<ByteArray>()
        val ppsNals = mutableListOf<ByteArray>()
        repeat(arrayCount) {
            require(p.remaining() >= 3) { "Truncated hvcC NAL array header" }
            val arrayHeader = u8(p)
            require((arrayHeader and 0x40) == 0) { "Invalid hvcC NAL array reserved bit" }
            val declaredType = arrayHeader and 0x3f
            val nalCount = u16(p)
            require(nalCount <= 1024) { "hvcC NAL array contains too many entries" }
            repeat(nalCount) {
                require(p.remaining() >= 2) { "Truncated hvcC NAL length" }
                val nalLength = u16(p)
                require(nalLength >= 2 && nalLength <= p.remaining()) { "Invalid hvcC NAL length" }
                val nal = ByteArray(nalLength)
                p.get(nal)
                val header = HevcBitstream.parseNalHeader(nal)
                require(header.type == declaredType) { "hvcC array type does not match its NAL header" }
                when (declaredType) {
                    32 -> vpsNals += nal
                    33 -> spsNals += nal
                    34 -> ppsNals += nal
                }
            }
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in hvcC record" }

        val parameterErrors = mutableListOf<String>()
        val vps = vpsNals.mapNotNull { nal ->
            try { HevcParameterSets.parseVps(nal) }
            catch (e: Exception) { parameterErrors += "VPS parse failed: ${e.message ?: e.javaClass.simpleName}"; null }
        }
        val sps = spsNals.mapNotNull { nal ->
            try { HevcParameterSets.parseSps(nal) }
            catch (e: Exception) { parameterErrors += "SPS parse failed: ${e.message ?: e.javaClass.simpleName}"; null }
        }
        val pps = ppsNals.mapNotNull { nal ->
            try {
                val preliminary = HevcParameterSets.parsePps(nal)
                val matchingSps = sps.firstOrNull { it.spsId == preliminary.spsId }
                if (matchingSps == null) {
                    parameterErrors += "PPS ${preliminary.ppsId} has no matching parsed SPS"
                    preliminary
                } else HevcParameterSets.parsePps(nal, matchingSps)
            } catch (e: Exception) {
                parameterErrors += "PPS parse failed: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        val parameterSetFingerprints = (
            vpsNals.map { parameterSetFingerprint("vps", it) } +
                spsNals.map { parameterSetFingerprint("sps", it) } +
                ppsNals.map { parameterSetFingerprint("pps", it) }
        ).sorted()
        return HevcConfiguration(
            version, profileSpace, tierFlag, profileIdc, compatibility, constraints, level,
            segmentationField and 0x0fff, parallelismField and 0x03, chromaField and 0x03,
            (lumaDepthField and 0x07) + 8, (chromaDepthField and 0x07) + 8,
            averageFrameRate, constantFrameRate, temporalLayers, temporalIdNested, nalLengthSize,
            vpsNals.size, spsNals.size, ppsNals.size, vps, sps, pps, parameterErrors,
            parameterSetFingerprints,
            vpsNals.map { it.copyOf() },
            spsNals.map { it.copyOf() },
            ppsNals.map { it.copyOf() }
        )
    }

    private fun parameterSetFingerprint(kind: String, nal: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(nal)
        val encoded = buildString(digest.size * 2) {
            digest.forEach { value -> append("%02x".format(value.toInt() and 0xff)) }
        }
        return "$kind:$encoded"
    }

    /**
     * Reads track-level encryption shape and derives process-local keyed identities for
     * default_KID and constant-IV equality. Raw temporary value buffers are zeroed immediately.
     */
    private fun parseTrackEncryption(p: ByteBuffer): TrackEncryptionMetadata {
        require(p.remaining() >= 4 + 1 + 2 + 16) { "Truncated tenc box" }
        val version = u8(p)
        val flags = (u8(p) shl 16) or (u8(p) shl 8) or u8(p)
        require(version in 0..1) { "Unsupported tenc version $version" }
        require(flags == 0) { "Unsupported tenc flags" }
        val reserved = u8(p)
        require(reserved == 0) { "Invalid tenc reserved byte" }
        val pattern = if (version == 1) u8(p) else 0
        val cryptBlocks = if (version == 1) pattern ushr 4 else 0
        val skipBlocks = if (version == 1) pattern and 0x0f else 0
        require(p.remaining() >= 2 + 16) { "Truncated tenc protection defaults" }
        val isProtected = u8(p)
        val ivSize = u8(p)
        require(isProtected in 0..1) { "Invalid tenc default_isProtected value" }
        require(ivSize == 0 || ivSize == 8 || ivSize == 16) { "Unsupported tenc per-sample IV size" }
        val defaultKidIdentity = readProtectedFingerprint(p, 16, "kid")
        var constantIvSize: Int? = null
        var constantIvIdentity: ProtectedValueFingerprint? = null
        if (isProtected == 1 && ivSize == 0) {
            require(p.hasRemaining()) { "Missing tenc constant IV size" }
            constantIvSize = u8(p)
            require(constantIvSize == 8 || constantIvSize == 16) { "Unsupported tenc constant IV size" }
            require(p.remaining() >= constantIvSize) { "Truncated tenc constant IV" }
            constantIvIdentity = readProtectedFingerprint(p, constantIvSize, "iv")
        }
        require(!p.hasRemaining()) { "Unexpected trailing bytes in tenc box" }
        return TrackEncryptionMetadata(
            version, isProtected == 1, ivSize, cryptBlocks, skipBlocks, constantIvSize,
            defaultKidIdentity, constantIvIdentity
        )
    }

    private fun readProtectedFingerprint(
        p: ByteBuffer,
        size: Int,
        domain: String
    ): ProtectedValueFingerprint {
        require(size > 0 && p.remaining() >= size) { "Truncated protected-value identity field" }
        val raw = ByteArray(size)
        return try {
            p.get(raw)
            ProtectedValueFingerprint.fromBytes(domain, raw)
        } finally {
            raw.fill(0)
        }
    }

    private fun u8(p: ByteBuffer): Int {
        require(p.hasRemaining()) { "Unexpected end of ISO-BMFF field" }
        return p.get().toInt() and 0xff
    }

    private fun u16(p: ByteBuffer): Int {
        require(p.remaining() >= 2) { "Unexpected end of ISO-BMFF 16-bit field" }
        return p.short.toInt() and 0xffff
    }

    private fun u32(p: ByteBuffer): Long {
        require(p.remaining() >= 4) { "Unexpected end of ISO-BMFF 32-bit field" }
        return p.int.toLong() and 0xffffffffL
    }

    private fun readTimescale(p: ByteBuffer): Long? {
        if (p.remaining() < 4) return null
        val version = p.get(p.position()).toInt() and 0xff
        val offset = if (version == 1) 20 else 12
        if (p.remaining() < offset + 4) return null
        p.position(p.position() + offset)
        return p.int.toLong() and 0xffffffffL
    }

    private fun parseBoxes(data: ByteBuffer, start: Int, end: Int, depth: Int, count: IntArray,
                           errors: MutableList<String>): List<Box> {
        require(depth <= MAX_DEPTH) { "ISO-BMFF nesting exceeds limit" }
        val result = mutableListOf<Box>()
        var pos = start
        while (pos < end) {
            if (end - pos < 8) { errors += "Trailing bytes after final complete box"; break }
            if (++count[0] > MAX_BOXES) throw IllegalArgumentException("ISO-BMFF box count exceeds limit")
            val size32 = uint32(data, pos)
            val type = readFourCc(region(data, pos + 4, 4))
            var header = 8
            val size = when (size32) {
                0L -> (end - pos).toLong()
                1L -> {
                    if (end - pos < 16) throw IllegalArgumentException("Truncated extended box header")
                    header = 16
                    uint64(data, pos + 8)
                }
                else -> size32
            }
            if (size < header || size > (end - pos).toLong()) throw IllegalArgumentException("Invalid box size for $type")
            val boxEnd = pos + size.toInt()
            var childStart = pos + header
            if (type == "meta") childStart += 4
            val children = if (type in containers && childStart <= boxEnd)
                parseBoxes(data, childStart, boxEnd, depth + 1, count, errors) else emptyList()
            result += Box(type, pos, size.toInt(), header, children)
            pos = boxEnd
        }
        return result
    }

    private fun flatten(box: Box): List<Box> = listOf(box) + box.children.flatMap { flatten(it) }
    private fun payload(data: ByteBuffer, box: Box): ByteBuffer =
        region(data, box.start + box.headerSize, box.size - box.headerSize)
    private fun region(data: ByteBuffer, start: Int, size: Int): ByteBuffer {
        require(start >= 0 && size >= 0 && start <= data.limit()-size)
        return data.duplicate().apply { position(start); limit(start+size) }
            .slice().order(ByteOrder.BIG_ENDIAN)
    }
    private fun uint32(data: ByteBuffer, p: Int): Long =
        ((data[p].toLong() and 255) shl 24) or ((data[p+1].toLong() and 255) shl 16) or
            ((data[p+2].toLong() and 255) shl 8) or (data[p+3].toLong() and 255)
    private fun uint64(data: ByteBuffer, p: Int): Long {
        val hi = uint32(data, p)
        val lo = uint32(data, p + 4)
        require(hi <= Int.MAX_VALUE.toLong()) { "Box size exceeds supported signed range" }
        return (hi shl 32) or lo
    }
    private fun readFourCc(p: ByteBuffer): String {
        val bytes = ByteArray(4); p.get(bytes); return String(bytes, Charsets.ISO_8859_1)
    }
}
