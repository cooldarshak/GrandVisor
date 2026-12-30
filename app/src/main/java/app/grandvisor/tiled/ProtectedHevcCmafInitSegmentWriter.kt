package app.grandvisor.tiled

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Rewrites only the HEVC decoder configuration and dimensions in a protected source init.
 * Protection boxes and all non-video metadata are retained byte-for-byte.
 */
internal object ProtectedHevcCmafInitSegmentWriter {
    internal data class Box(val type: String, val start: Int, val size: Long, val header: Int) {
        val payloadStart get() = start + header
        val end get() = Math.addExact(start.toLong(), size).toInt()
    }

    fun rewrite(
        source: ByteArray,
        output: HevcOutputParameterSetWriter.Output,
        context: String = "Protected HEVC init rewrite",
        requireNativeOutput: Boolean = false
    ): ByteArray {
        require(source.isNotEmpty() && source.size <= MAX_INIT_BYTES) {
            "$context: source init is empty or exceeds its size bound"
        }
        val before = CmafBoxInspector.inspect(source)
        require(before.errors.isEmpty() && before.initializationSegmentPresent) {
            "$context: source initialization metadata is incomplete: " +
                before.errors.joinToString("; ")
        }
        val videoTracks = before.tracks.filter { it.handler == "vide" }
        require(videoTracks.size == 1) { "$context: exactly one video track is required" }
        val sourceTrack = videoTracks.single()
        require(sourceTrack.encrypted && sourceTrack.sampleEntry == "encv" &&
            sourceTrack.originalFormat in setOf("hvc1", "hev1") &&
            sourceTrack.protectionScheme == "cbcs" &&
            sourceTrack.trackEncryption?.defaultIsProtected == true) {
            "$context: source is not a protected CBCS HEVC video track"
        }
        // The output preserves the original init but does not emit source
        // fragment-level seig mappings. The inherited default must therefore
        // describe the same CBCS identity/pattern as tenc.
        ProtectedCmafSampleGroupCompatibility.requireTrackSafe(
            sourceTrack, context, outputInitialization = true
        )

        val outputVps = HevcParameterSets.parseVps(output.vps)
        val outputSps = HevcParameterSets.parseSps(output.sps)
        val outputPps = HevcParameterSets.parsePps(output.pps, outputSps)
        require(outputSps.vpsId == outputVps.vpsId && outputPps.spsId == outputSps.spsId &&
            outputSps.width == output.codedWidth && outputSps.height == output.codedHeight) {
            "$context: output VPS/SPS/PPS or coded dimensions are inconsistent"
        }
        require(outputSps.displayWidth in 1..0xffff && outputSps.displayHeight in 1..0xffff) {
            "$context: output display dimensions exceed visual sample-entry limits"
        }
        val replacement = if (requireNativeOutput) {
            val sets = listOf(output.vps, output.sps, output.pps)
            require(sets.all { it.size in 3..16 * 1024 }) { "$context: invalid parameter-set extent" }
            val request = ByteBuffer.allocate(16 + sets.sumOf { it.size }).order(ByteOrder.BIG_ENDIAN)
            request.putInt(0x47424331) // GBC1
            sets.forEach { request.putInt(it.size).put(it) }
            try {
                requireNotNull(NativeStitchingEngine.protectedPlan(request.array(), 5)) {
                    "$context: native HEVC configuration rejected"
                }
            } finally { request.array().fill(0) }
        } else HevcClearCmafInitSegmentWriter.writeHevcConfiguration(output, outputSps)

        val top = parseBoxes(source, 0, source.size)
        val moov = top.singleOrNull { it.type == "moov" }
            ?: throw IllegalArgumentException("$context: source must contain one moov")
        val traks = children(source, moov).filter { it.type == "trak" }
        val videoTraks = traks.filter { trak ->
            val mdia = children(source, trak).singleOrNull { it.type == "mdia" } ?: return@filter false
            val hdlr = children(source, mdia).singleOrNull { it.type == "hdlr" }
                ?: return@filter false
            handlerType(source, hdlr) == "vide"
        }
        val trak = videoTraks.singleOrNull()
            ?: throw IllegalArgumentException("$context: could not locate the unique video trak")
        val mdia = children(source, trak).single { it.type == "mdia" }
        val minf = children(source, mdia).single { it.type == "minf" }
        val stbl = children(source, minf).single { it.type == "stbl" }
        val stsd = children(source, stbl).single { it.type == "stsd" }
        val stsdPayload = payload(source, stsd)
        require(stsdPayload.remaining() >= 8) { "$context: truncated stsd" }
        require(u8(stsdPayload) == 0 && readFlags(stsdPayload) == 0) {
            "$context: unsupported stsd version or flags"
        }
        require(u32(stsdPayload) == 1L) { "$context: exactly one sample description is supported" }
        val entries = parseBoxes(source, stsd.payloadStart + 8, stsd.end)
        val entry = entries.singleOrNull()?.takeIf { it.type == "encv" }
            ?: throw IllegalArgumentException("$context: active description is not one encv sample entry")
        require(entry.header == 8 && entry.size >= 86L) {
            "$context: unsupported protected visual sample-entry header"
        }
        val entryChildren = parseBoxes(source, entry.payloadStart + 78, entry.end)
        val hvcC = entryChildren.singleOrNull { it.type == "hvcC" }
            ?: throw IllegalArgumentException("$context: protected sample entry must have one hvcC")
        val tkhd = children(source, trak).single { it.type == "tkhd" }
        require(tkhd.payloadStart < tkhd.end)
        val payloadLength = when (source[tkhd.payloadStart].toInt()) {
            0 -> 84
            1 -> 96
            else -> throw IllegalArgumentException("$context: unsupported tkhd version")
        }
        require(tkhd.end - tkhd.payloadStart == payloadLength) { "$context: invalid tkhd extent" }

        val delta = replacement.size.toLong() - hvcC.size
        val ancestors = listOf(entry, stsd, stbl, minf, mdia, trak, moov)
        ancestors.forEach { ancestor ->
            val updated = Math.addExact(ancestor.size, delta)
            require(updated >= ancestor.header.toLong() && updated <= MAX_BOX_SIZE) {
                "$context: an ancestor box exceeds supported ISO-BMFF size limits"
            }
        }
        val length = Math.addExact(source.size.toLong(), delta)
        require(length in 1..MAX_INIT_BYTES.toLong()) { "$context: rewritten init exceeds size limit" }
        val result = if (requireNativeOutput) {
            val fields = intArrayOf(hvcC.start, hvcC.end, entry.start + entry.header + 24,
                tkhd.end - 8, outputSps.displayWidth, outputSps.displayHeight) +
                ancestors.flatMap { listOf(it.start, it.header, Math.toIntExact(it.size + delta)) }.toIntArray()
            requireNotNull(NativeStitchingEngine.protectedInit(source, replacement, fields)) {
                "$context: native init packing rejected"
            }.also { require(it.size == length.toInt()) }
        } else {
            ByteArray(length.toInt()).also { result ->
                source.copyInto(result, 0, 0, hvcC.start)
                replacement.copyInto(result, hvcC.start)
                source.copyInto(result, hvcC.start + replacement.size, hvcC.end, source.size)
                ancestors.forEach { ancestor ->
                    writeBoxSize(result, ancestor.start, ancestor.header, ancestor.size + delta)
                }
                writeU16(result, entry.start + entry.header + 24, outputSps.displayWidth)
                writeU16(result, entry.start + entry.header + 26, outputSps.displayHeight)
                val tkhdEnd = if (tkhd.start >= hvcC.end) Math.toIntExact(tkhd.end.toLong() + delta) else tkhd.end
                writeU32(result, tkhdEnd - 8, outputSps.displayWidth.toLong() shl 16)
                writeU32(result, tkhdEnd - 4, outputSps.displayHeight.toLong() shl 16)
            }
        }

        val after = CmafBoxInspector.inspect(result)
        require(after.errors.isEmpty() && after.initializationSegmentPresent) {
            "$context: rewritten protected init failed independent CMAF inspection: " +
                after.errors.joinToString("; ")
        }
        val outputTrack = after.tracks.singleOrNull { it.handler == "vide" }
            ?: throw IllegalArgumentException("$context: rewritten init lost its unique video track")
        require(outputTrack.trackId == sourceTrack.trackId &&
            outputTrack.timescale == sourceTrack.timescale &&
            outputTrack.sampleEntry == "encv" &&
            outputTrack.originalFormat == sourceTrack.originalFormat &&
            outputTrack.encrypted && outputTrack.protectionScheme == "cbcs" &&
            outputTrack.trackEncryption == sourceTrack.trackEncryption) {
            "$context: rewriting changed or lost source Widevine/CBCS track defaults"
        }
        val parsedOutput = requireNotNull(outputTrack.hevcConfiguration)
        require(parsedOutput.parameterSetErrors.isEmpty() &&
            parsedOutput.vps.singleOrNull() == outputVps &&
            parsedOutput.sps.singleOrNull() == outputSps &&
            parsedOutput.pps.singleOrNull() == outputPps) {
            "$context: output hvcC does not contain the requested grid parameter sets"
        }
        requireProtectedSignallingPreserved(source, result, context)
        return result
    }

    /** Compare captured DRM boxes by their raw bytes, not ByteArray object identity. */
    internal fun requireProtectedSignallingPreserved(
        source: ByteArray, rewritten: ByteArray, context: String
    ) {
        val original = signallingBoxes(source).groupBy { it.type }
        val output = signallingBoxes(rewritten).groupBy { it.type }
        for (type in listOf("sinf", "tenc", "pssh")) {
            val before = original[type].orEmpty()
            val after = output[type].orEmpty()
            require(before.size == after.size) {
                "$context: $type box count changed during protected init rewrite " +
                    "(before=${before.size}, after=${after.size})"
            }
            before.forEachIndexed { index, left ->
                val right = after[index]
                require(left.size == right.size && (0 until left.size.toInt()).all {
                    source[left.start + it] == rewritten[right.start + it]
                }) { "$context: $type box $index contents changed during protected init rewrite" }
            }
        }
    }
    private fun handlerType(data: ByteArray, box: Box): String {
        val p = payload(data, box)
        require(p.remaining() >= 12) { "Truncated hdlr" }
        p.position(p.position() + 8)
        val bytes = ByteArray(4)
        p.get(bytes)
        return String(bytes, Charsets.ISO_8859_1)
    }

    /** Walk actual child extents once. Unknown payloads are opaque, including
     * arbitrary encrypted data that happens to contain a box name. */
    internal fun signallingBoxes(data: ByteArray): List<Box> {
        require(data.size in 8..MAX_INIT_BYTES)
        val result = mutableListOf<Box>()
        var remaining = MAX_BOX_COUNT
        fun walk(start: Int, end: Int, depth: Int, parent: String?) {
            require(depth <= 16) { "Excessive initialization nesting" }
            val siblings = parseBoxes(data, start, end, remaining)
            remaining -= siblings.size
            for (child in siblings) {
                when (child.type) {
                    "sinf" -> result += child
                    "tenc" -> if (parent == "schi") result += child
                    "pssh" -> if (parent == null || parent == "moov") result += child
                }
                if (child.type !in CONTAINERS) continue
                val skip = when (child.type) {
                    "stsd" -> 8
                    "meta" -> 4
                    "encv", "avc1", "hvc1", "hev1" -> 78
                    "enca" -> 28
                    else -> 0
                }
                require(child.end - child.payloadStart >= skip) { "Truncated container fields" }
                if (child.type == "stsd") {
                    require(readU32(data, child.payloadStart) == 0L) { "Unsupported stsd version or flags" }
                }
                walk(child.payloadStart + skip, child.end, depth + 1, child.type)
            }
        }
        walk(0, data.size, 0, null)
        return result
    }

    private fun parseBoxes(data: ByteArray, start: Int, end: Int, limit: Int = MAX_BOX_COUNT): List<Box> {
        require(start >= 0 && end >= start && end <= data.size) { "Invalid ISO-BMFF parent bounds" }
        val result = mutableListOf<Box>()
        var offset = start
        while (offset < end) {
            require(end - offset >= 8 && result.size < limit) {
                "Truncated or excessive ISO-BMFF box sequence"
            }
            val size32 = readU32(data, offset)
            val type = String(data, offset + 4, 4, Charsets.ISO_8859_1)
            var header = 8
            val size = when (size32) {
                0L -> (end - offset).toLong()
                1L -> {
                    require(end - offset >= 16) { "Truncated extended box header" }
                    header = 16
                    ByteBuffer.wrap(data, offset + 8, 8).order(ByteOrder.BIG_ENDIAN).long
                        .also { require(it >= 0L) { "Extended box size exceeds signed range" } }
                }
                else -> size32
            }
            require(size >= header.toLong() && size <= (end - offset).toLong()) {
                "Invalid ISO-BMFF box size for " + type
            }
            result += Box(type, offset, size, header)
            offset = Math.addExact(offset, size.toInt())
        }
        require(offset == end) { "ISO-BMFF boxes do not cover their parent exactly" }
        return result
    }

    private fun children(data: ByteArray, parent: Box) =
        parseBoxes(data, parent.payloadStart, parent.end)

    private fun payload(data: ByteArray, box: Box) =
        ByteBuffer.wrap(data, box.payloadStart, box.size.toInt() - box.header)
            .slice().order(ByteOrder.BIG_ENDIAN)

    private fun readFlags(p: ByteBuffer) =
        (u8(p) shl 16) or (u8(p) shl 8) or u8(p)

    private fun u8(p: ByteBuffer) = p.get().toInt() and 0xff

    private fun u32(p: ByteBuffer) = p.int.toLong() and UINT32_MAX

    private fun readU32(data: ByteArray, offset: Int): Long {
        require(offset >= 0 && offset <= data.size - 4)
        return ((data[offset].toLong() and 0xffL) shl 24) or
            ((data[offset + 1].toLong() and 0xffL) shl 16) or
            ((data[offset + 2].toLong() and 0xffL) shl 8) or
            (data[offset + 3].toLong() and 0xffL)
    }

    private fun writeU32(data: ByteArray, offset: Int, value: Long) {
        require(value in 0..UINT32_MAX && offset >= 0 && offset <= data.size - 4)
        ByteBuffer.wrap(data, offset, 4).order(ByteOrder.BIG_ENDIAN).putInt(value.toInt())
    }

    private fun writeU16(data: ByteArray, offset: Int, value: Int) {
        require(value in 0..0xffff && offset >= 0 && offset <= data.size - 2)
        ByteBuffer.wrap(data, offset, 2).order(ByteOrder.BIG_ENDIAN).putShort(value.toShort())
    }

    private fun writeBoxSize(data: ByteArray, offset: Int, header: Int, value: Long) {
        if (header == 8) {
            require(value <= UINT32_MAX) { "Updated box requires an extended size" }
            writeU32(data, offset, value)
        } else {
            require(header == 16 && value in 16L..MAX_BOX_SIZE && readU32(data, offset) == 1L) {
                "Extended box size cannot be represented after the patch"
            }
            ByteBuffer.wrap(data, offset + 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(value)
        }
    }

    private val CONTAINERS = setOf(
        "moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex",
        "moof", "traf", "sinf", "schi", "udta", "meta", "stsd", "encv", "enca",
        "avc1", "hvc1", "hev1"
    )
    private const val UINT32_MAX = 0xffff_ffffL
    private const val MAX_BOX_SIZE = Int.MAX_VALUE.toLong()
    private const val MAX_INIT_BYTES = 8 * 1024 * 1024
    private const val MAX_BOX_COUNT = 20_000
}
