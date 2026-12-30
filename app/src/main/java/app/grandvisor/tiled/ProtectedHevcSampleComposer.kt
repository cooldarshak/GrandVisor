package app.grandvisor.tiled


/**
 * Builds one length-prefixed HEVC CMAF sample from rewritten protected slice NALs.
 *
 * Each input NAL's protection ranges are carried into the output sample without merging adjacent
 * encrypted spans. That boundary is significant for CBCS because each protected subsample starts
 * its own cipher-block chain. NAL length prefixes are always emitted as clear bytes.
 *
 * This creates sample bytes and the senc-compatible subsample range list only. It does not create
 * senc/saiz/saio boxes, select a sample IV, compare source key identities, or build an init segment.
 */
internal object ProtectedHevcSampleComposer {
    data class Result(
        val sampleBytes: ByteArray,
        val nalLengthSize: Int,
        val nalCount: Int,
        val subsampleRanges: List<CmafBoxInspector.SubsampleEncryptionRange>,
        val encryptedByteCount: Long
    )

    internal class Plan internal constructor(
        val size: Int,
        val nalLengthSize: Int,
        val nalCount: Int,
        val subsampleRanges: List<CmafBoxInspector.SubsampleEncryptionRange>,
        val encryptedByteCount: Long,
        private val slices: List<Slice>
    ) : AutoCloseable {
        private var closed = false
        fun copyInto(output: ByteArray, offset: Int) {
            check(!closed)
            require(offset >= 0 && offset <= output.size - size)
            var cursor = offset
            for (slice in slices) {
                for (shift in nalLengthSize - 1 downTo 0)
                    output[cursor++] = ((slice.size ushr (shift * 8)) and 0xff).toByte()
                slice.copyInto(output, cursor)
                cursor = Math.addExact(cursor, slice.size)
            }
            check(cursor == offset + size)
        }
        /** Same ordered length prefixes and independently verified borrowed
         * bytes, directly into the final owner. No intermediate full sample. */
        fun writeTo(output: java.nio.ByteBuffer) {
            check(!closed)
            require(output.remaining() >= size)
            val start = output.position()
            for (slice in slices) {
                for (shift in nalLengthSize-1 downTo 0)
                    output.put(((slice.size ushr (shift*8)) and 0xff).toByte())
                val writer = requireNotNull(slice.writeTo) { "Missing bounded sample writer" }
                val before = output.position()
                writer(output)
                require(output.position()-before == slice.size)
            }
            check(output.position()-start == size)
        }

        /** Native copies the exact validated length-prefixed picture, with
         * bounded private direct output and no full-sample JVM allocation. */
        fun writeNativeTo(output: java.nio.ByteBuffer) {
            check(!closed)
            val empty = ByteArray(0)
            val arrays = Array(slices.size * 2) { empty }
            val ranges = IntArray(slices.size * 4)
            slices.forEachIndexed { index, slice ->
                requireNotNull(slice.nativeParts).appendNativeSpans(arrays, ranges, index)
            }
            check(NativeStitchingEngine.writeProtectedSample(output, size, nalLengthSize,
                arrays, ranges)) { "Native protected payload assembly rejected" }
        }

        fun materialize(): Result {
            val output = ByteArray(size)
            try {
                copyInto(output, 0)
                return Result(output, nalLengthSize, nalCount, subsampleRanges, encryptedByteCount)
            } catch (failure: Throwable) { output.fill(0); throw failure }
        }
        override fun close() {
            if (closed) return
            closed = true
            slices.forEach { it.close() }
        }
    }

    internal class Slice(
        val size: Int,
        val protectionRanges: List<ProtectedHevcSampleLayout.ProtectionRange>,
        val encryptedByteCount: Long,
        val header: () -> HevcBitstream.NalHeader,
        val copyInto: (ByteArray, Int) -> Unit,
        val close: () -> Unit,
        val writeTo: ((java.nio.ByteBuffer) -> Unit)? = null,
        val nativeParts: HevcSliceHeaderRewriter.Parts? = null
    )

    fun compose(
        slices: List<ProtectedHevcSliceHeaderRewriter.Result>,
        nalLengthSize: Int,
        context: String = "Protected HEVC sample composition"
    ): Result = plan(slices.map { slice ->
        Slice(slice.nal.size, slice.protectionRanges, slice.encryptedByteCount,
            { HevcBitstream.readNalHeader(slice.nal) },
            { output, offset -> slice.nal.copyInto(output, offset) }, {},
            { output -> output.put(slice.nal); Unit })
    }, nalLengthSize, context).use { it.materialize() }

    /** Ownership of the rewritten clear prefixes transfers only on success. */
    fun planBorrowed(
        slices: List<ProtectedHevcSliceHeaderRewriter.Borrowed>,
        nalLengthSize: Int,
        context: String,
        nativePlan: NativeProtectedPlan? = null, ivSize:Int=16
    ): Plan = plan(slices.map { slice ->
        Slice(slice.size, slice.protectionRanges, slice.encryptedByteCount,
            { slice.parts.header() }, slice::copyInto, slice::close, slice.parts::writeVerifiedTo, slice.parts)
    }, nalLengthSize, context, nativePlan, ivSize)

    private fun plan(slices: List<Slice>, nalLengthSize: Int, context: String,
                     nativePlan: NativeProtectedPlan? = null, ivSize:Int=16): Plan {
        require(ivSize == 0 || ivSize == 8 || ivSize == 16)
        val entryLimit=(255-ivSize-2)/6
        require(slices.isNotEmpty()) { "$context: no protected slice NALs were supplied" }
        require(slices.size <= MAX_NAL_UNITS) { "$context: too many slice NALs" }
        require(nalLengthSize in 1..4) { "$context: unsupported NAL length size" }

        val maximumNalLength = if (nalLengthSize == 4) {
            0xffff_ffffL
        } else {
            (1L shl (nalLengthSize * 8)) - 1L
        }
        var totalSampleBytes = 0L
        slices.forEachIndexed { index, slice ->
            require(slice.size >= 2 && slice.size.toLong() <= maximumNalLength) {
                "$context: NAL $index does not fit the selected length-prefix width"
            }
            require(slice.size <= MAX_SAMPLE_BYTES) {
                "$context: NAL $index exceeds the sample inspection limit"
            }
            validateNalProtectionMap(slice, index, context)
            totalSampleBytes = Math.addExact(totalSampleBytes, nalLengthSize.toLong() + slice.size)
            require(totalSampleBytes <= MAX_SAMPLE_BYTES.toLong()) {
                "$context: composed sample exceeds the inspection limit"
            }
        }

        // The native map is checked against every original validated range,
        // including adjacent CBCS boundaries, without building a second list.
        if (nativePlan?.direct == true) {
            val nativeRanges = nativePlan.directMap(slices, nalLengthSize, totalSampleBytes.toInt(),ivSize)
            if (nativeRanges != null) {
                val encryptedTotal = slices.sumOf { it.encryptedByteCount }
                require(nativeRanges.sumOf { it.encryptedBytes } == encryptedTotal &&
                    nativeRanges.sumOf { it.clearBytes.toLong() + it.encryptedBytes } == totalSampleBytes)
                return Plan(totalSampleBytes.toInt(), nalLengthSize, slices.size,
                    nativeRanges, encryptedTotal, slices.toList())
            }
        }
        check(nativePlan?.requireNativeOutput != true) { "Native protected encryption-map rejected; reference map prohibited" }
        // Compute exact CENC metadata before materializing any ciphertext.
        val subsampleRanges = ArrayList<CmafBoxInspector.SubsampleEncryptionRange>()
        var pendingClearBytes = 0L
        var encryptedTotal = 0L

        fun appendSubsample(clearBytes: Long, encryptedBytes: Long) {
            require(clearBytes in 0L..MAX_CLEAR_BYTES) {
                "$context: clear-byte count exceeds the CENC 16-bit field"
            }
            require(encryptedBytes in 0L..MAX_ENCRYPTED_BYTES) {
                "$context: encrypted-byte count exceeds the CENC 32-bit field"
            }
            require(subsampleRanges.size < entryLimit) {
                "$context: generated subsample map contains too many entries"
            }
            subsampleRanges += CmafBoxInspector.SubsampleEncryptionRange(
                clearBytes = clearBytes.toInt(),
                encryptedBytes = encryptedBytes
            )
        }

        fun flushEncryptedRange(encryptedBytes: Long) {
            require(encryptedBytes in 1L..MAX_ENCRYPTED_BYTES) {
                "$context: encrypted range has an unsupported length"
            }
            // clear_bytes is uint16. Represent long clear runs as clear-only subsample entries
            // rather than changing the following protected range's byte position.
            while (pendingClearBytes > MAX_CLEAR_BYTES) {
                appendSubsample(MAX_CLEAR_BYTES, 0L)
                pendingClearBytes -= MAX_CLEAR_BYTES
            }
            appendSubsample(pendingClearBytes, encryptedBytes)
            pendingClearBytes = 0L
            encryptedTotal = Math.addExact(encryptedTotal, encryptedBytes)
        }

        slices.forEach { slice ->
            // The length prefix is part of the clear run preceding this NAL's first encrypted
            // span, and is therefore recorded in the output CENC subsample map.
            pendingClearBytes = Math.addExact(pendingClearBytes, nalLengthSize.toLong())
            slice.protectionRanges.forEach { range ->
                if (range.isClear) {
                    pendingClearBytes = Math.addExact(pendingClearBytes, range.lengthBytes.toLong())
                } else {
                    flushEncryptedRange(range.lengthBytes.toLong())
                }
            }
        }

        while (pendingClearBytes > MAX_CLEAR_BYTES) {
            appendSubsample(MAX_CLEAR_BYTES, 0L)
            pendingClearBytes -= MAX_CLEAR_BYTES
        }
        if (pendingClearBytes > 0L) appendSubsample(pendingClearBytes, 0L)

        require(subsampleRanges.isNotEmpty()) {
            "$context: output sample has no CENC subsample map"
        }
        val mappedSampleBytes = subsampleRanges.sumOf {
            Math.addExact(it.clearBytes.toLong(), it.encryptedBytes)
        }
        require(mappedSampleBytes == totalSampleBytes) {
            "$context: generated CENC subsample map does not cover the output sample"
        }
        val mappedEncryptedBytes = subsampleRanges.sumOf { it.encryptedBytes }
        require(mappedEncryptedBytes == encryptedTotal) {
            "$context: generated CENC subsample map changed the encrypted byte count"
        }

        val verifiedRanges = nativePlan?.takeUnless { it.direct }?.matchingMap(slices, nalLengthSize,
            totalSampleBytes.toInt(), subsampleRanges, ivSize) ?: subsampleRanges
        return Plan(totalSampleBytes.toInt(), nalLengthSize, slices.size,
            verifiedRanges, encryptedTotal, slices.toList())
    }

    private fun validateNalProtectionMap(
        slice: Slice,
        nalIndex: Int,
        context: String
    ) {
        val ranges = slice.protectionRanges
        require(ranges.isNotEmpty()) {
            "$context: NAL $nalIndex has no clear/encrypted protection map"
        }
        var coveredUntil = 0
        var encryptedBytes = 0L
        ranges.forEachIndexed { rangeIndex, range ->
            require(range.offset == coveredUntil && range.lengthBytes > 0) {
                "$context: NAL $nalIndex protection range $rangeIndex has a gap, overlap or empty span"
            }
            require(range.endExclusive <= slice.size) {
                "$context: NAL $nalIndex protection range $rangeIndex exceeds its byte bounds"
            }
            coveredUntil = range.endExclusive
            if (!range.isClear) {
                encryptedBytes = Math.addExact(encryptedBytes, range.lengthBytes.toLong())
            }
        }
        require(coveredUntil == slice.size) {
            "$context: NAL $nalIndex protection map does not cover the complete NAL"
        }
        require(ranges.first().offset == 0 && ranges.first().isClear &&
            ranges.first().lengthBytes >= 2) {
            "$context: NAL $nalIndex does not expose a fully clear HEVC NAL header"
        }
        require(encryptedBytes == slice.encryptedByteCount) {
            "$context: NAL $nalIndex encrypted-byte count differs from its protection map"
        }
        val parsedHeader = slice.header()
        require(parsedHeader.type in 0..31) {
            "$context: NAL $nalIndex is not a VCL slice NAL"
        }
    }

    private const val MAX_SAMPLE_BYTES = 64 * 1024 * 1024
    private const val MAX_NAL_UNITS = 4096
    private const val MAX_CLEAR_BYTES = 0xffffL
    private const val MAX_ENCRYPTED_BYTES = 0xffff_ffffL
}
