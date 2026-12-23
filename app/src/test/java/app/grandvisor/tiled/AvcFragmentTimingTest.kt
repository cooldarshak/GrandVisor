package app.grandvisor.tiled

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AvcFragmentTimingTest {
    @Test fun transportTraceOnlyAcceptsOneParameterSetAndNoPicturePayload() {
        val sps = byteArrayOf(0, 0, 1, 0x67, 0x4d, 0x40, 0x1f)
        val pps = byteArrayOf(0, 0, 0, 1, 0x68, 0x33)
        assertEquals("000001674d401f", AvcTransportTrace.parameter(sps, 7))
        assertEquals("000000016833", AvcTransportTrace.parameter(pps, 8))
        assertEquals("INVALID_TYPE", AvcTransportTrace.parameter(pps, 7))
        assertEquals("MULTIPLE_NALS", AvcTransportTrace.parameter(sps + byteArrayOf(0,0,1,0x65,0x33), 7))
        assertEquals("UNAVAILABLE", AvcTransportTrace.parameter(sps + ByteArray(4100), 7))
        assertEquals("UNAVAILABLE", AvcTransportTrace.parameter(byteArrayOf(0,0,1,0x65,0x22), 5))
        val packet = ByteArray(188) { 0x33 }
        byteArrayOf(0x47, 0x41, 0, 0x10).copyInto(packet)
        assertEquals("47410010", AvcTransportTrace.transportHeader(packet, 0))
        packet[3] = 0x30
        packet[4] = 1
        packet[5] = 0
        assertEquals("474100300100", AvcTransportTrace.transportHeader(packet, 0))
        packet[3] = 0xb0.toByte()
        assertEquals("UNAVAILABLE", AvcTransportTrace.transportHeader(packet, 0))
        assertEquals("UNAVAILABLE", AvcTransportTrace.transportHeader(packet, 1))
    }

    @Test fun transportSamplesKeepReorderedPresentationTimeAndRejectShiftedOrigin() {
        val samples = listOf(0L, 40_000L, 20_000L, 60_000L).mapIndexed { index, time ->
            AvcFragmentTiming.TransportSample(time, 10L + index, index == 0)
        }
        assertArrayEquals(longArrayOf(1_000_000L, 0, 80_000, 4,
            0, 0, 20_000, 0, 0, 10,
            20_000, 40_000, 20_000, 20_000, 0x10000, 11,
            40_000, 20_000, 20_000, -20_000, 0x10000, 12,
            60_000, 60_000, 20_000, 0, 0x10000, 13),
            AvcFragmentTiming.transportTable(80_000, samples))
        for (bad in listOf(samples.dropLast(1), samples.map { it.copy(ptsUs = it.ptsUs + 1) },
            samples.map { it.copy(sync = false) })) {
            assertThrows(IllegalArgumentException::class.java) { AvcFragmentTiming.transportTable(80_000, bad) }
        }
    }

    @Test fun transportPacketsRejectScramblingAndTruncationBeforeExtraction() {
        val packet = ByteArray(188).apply { this[0] = 0x47; this[3] = 0x10 }
        val body = packet + packet + packet
        AvcLegacyTsDemux.validatePackets(body) { true }
        val scrambled = body.copyOf().apply { this[191] = 0x90.toByte() }
        assertThrows(IllegalArgumentException::class.java) { AvcLegacyTsDemux.validatePackets(scrambled) { true } }
        assertThrows(IllegalArgumentException::class.java) {
            AvcLegacyTsDemux.validatePackets(body.copyOf(body.size - 1)) { true }
        }
    }

    @Test fun splitPesHeadersAndExactDuplicatesPreserveContinuity() {
        // One video PES split after four bytes, with a counter wrap and
        // identical retransmission. Only the last payload completes it.
        fun packet(counter: Int, start: Boolean, payload: ByteArray) = ByteArray(188) {
            0xff.toByte()
        }.apply {
            this[0] = 0x47
            this[1] = if (start) 0x41 else 1
            this[2] = 0
            this[3] = (0x30 or counter).toByte()
            this[4] = (183 - payload.size).toByte()
            this[5] = 0
            payload.copyInto(this, size - payload.size)
        }
        val first = packet(15, true, byteArrayOf(0, 0, 1, 0xe0.toByte()))
        val second = packet(0, false, byteArrayOf(0, 8, 0x80.toByte(), 0, 0, 0, 0, 1, 0x65, 1))
        fun verify(bytes: ByteArray) {
            AvcLegacyTsDemux.validatePackets(bytes) { true }
            AvcLegacyTsDemux.verifyVideoEnd(bytes, 256) { true }
        }
        verify(first + first + second)
        fun rejected(bytes: ByteArray) = assertThrows(AvcTransportInput.Unsupported::class.java) {
            verify(bytes)
        }.proof
        val clock = packet(15, false, byteArrayOf()).apply {
            this[3] = 0x2f
            this[4] = 7
            this[5] = 0x10
        }
        verify(first + clock + second)
        val zeroPadded = clock.copyOf().apply { fill(0, 12) }
        verify(first + zeroPadded + second)
        verify(first + zeroPadded.copyOf().apply { this[4] = 1; this[5] = 0x40; fill(0, 6) } + second)
        assertEquals(AvcTransportInput.Proof.ADAPTATION_LENGTH,
            rejected(first + zeroPadded.copyOf().apply { this[15] = 1 } + second))
        val nullPacket = ByteArray(188) { -1 }.apply {
            this[0] = 0x47; this[1] = 0x1f; this[3] = 0x30
        }
        verify(first + nullPacket + second)
        assertEquals(AvcTransportInput.Proof.ADAPTATION_LENGTH,
            rejected(first + nullPacket.copyOf().apply { this[1] = 1; this[2] = 0 } + second))
        val empty = packet(0, false, byteArrayOf())
        verify(first + empty + second.copyOf().apply { this[3] = 0x31 })
        assertEquals(AvcTransportInput.Proof.TS_CONTINUITY, rejected(first + empty + second))
        for (bad in listOf(clock.copyOf().apply { this[12] = 1 },
            clock.copyOf().apply { this[4] = 5 }, empty.copyOf().apply { this[1] = 0x41 },
            empty.copyOf().apply { this[4] = 184.toByte() })) {
            assertEquals(AvcTransportInput.Proof.ADAPTATION_LENGTH, rejected(first + bad + second))
        }
        val changed = first.copyOf().apply { this[lastIndex] = 42 }
        assertEquals(AvcTransportInput.Proof.TS_CONTINUITY, rejected(first + changed + second))
        assertEquals(AvcTransportInput.Proof.PES_LENGTH,
            rejected(first + first + second.copyOf().apply { this[179] = 9 }))
        assertEquals(AvcTransportInput.Proof.PES_HEADER, rejected(first + first + first))
    }

    @Test fun unboundedVideoEndsOnlyWithProvedPaddingAfterAdaptationFields() {
        val prefix = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = 0x41
            this[3] = 0x1e
            byteArrayOf(0, 0, 1, 0xe0.toByte(), 0, 0, 0x80.toByte(), 0, 0).copyInto(this, 4)
        }
        val middle = prefix.copyOf().apply { this[1] = 1; this[3] = 0x1f }
        fun packet(fields: ByteArray): ByteArray {
            val tail = ByteArray(188) { 0xff.toByte() }
            tail[0] = 0x47
            tail[1] = 1
            tail[2] = 0
            tail[3] = 0x30
            tail[4] = fields.size.toByte()
            fields.copyInto(tail, 5)
            return prefix + middle + tail
        }
        fun verify(fields: ByteArray) {
            val bytes = packet(fields)
            AvcLegacyTsDemux.validatePackets(bytes) { true }
            AvcLegacyTsDemux.verifyVideoEnd(bytes, 256) { true }
        }
        verify(byteArrayOf(0))
        val metadata = byteArrayOf(0x1f) + ByteArray(13) + byteArrayOf(2, 8, 9, 1, 0)
        verify(metadata + byteArrayOf(-1, -1))
        for (bad in listOf(metadata, metadata + byteArrayOf(-1, 0), byteArrayOf(2, -1),
            byteArrayOf(0x10), byteArrayOf(3, 1, -1))) {
            assertEquals(AvcTransportInput.Proof.PES_END,
                assertThrows(AvcTransportInput.Unsupported::class.java) { verify(bad) }.proof)
        }
    }

    private fun fragment(
        count: Int = 6,
        duration: Long = 1_800L,
        sync: Set<Int> = setOf(0),
        missing: Set<Int> = emptySet(),
        order: List<Int> = emptyList()
    ): CmafBoxInspector.FragmentMetadata {
        val samples = List(count) { i ->
            val decode = 90_000L + i * duration
            val pts = 90_000L + (order.getOrNull(i) ?: i) * duration
            val flags = when (i) {
                in missing -> null
                in sync -> 0x0200_0000L
                else -> 0x0101_0000L
            }
            CmafBoxInspector.SampleTiming(decode, pts, duration, pts - decode, sampleFlags = flags)
        }
        return CmafBoxInspector.FragmentMetadata(
            trackId = 1, timescale = 90_000, baseDecodeTimeTicks = 90_000,
            sampleCount = count, totalDurationTicks = duration * count, sampleTimings = samples,
            timingComplete = true, sampleEncryptionBoxPresent = false,
            subsampleEncryptionSignalled = null, sampleEncryptionCount = null,
            sampleAuxiliarySizesPresent = false, sampleAuxiliaryOffsetsPresent = false,
            sampleGroupDescriptionPresent = false, sampleToGroupPresent = false
        )
    }

    private fun reject(input: CmafBoxInspector.FragmentMetadata) {
        assertThrows(IllegalArgumentException::class.java) { ReferenceAvcFragmentTiming.measure(input) }
    }

    @Test fun shiftedExtractorOriginRequiresEverySampleIncludingReorderedTimesAndFinalEos() {
        val base = fragment(count = 4, order = listOf(0, 2, 1, 3))
        val table = base.copy(sampleTimings = base.sampleTimings.mapIndexed { index, sample ->
            sample.copy(sampleSizeBytes = 80L + index)
        })
        val times = listOf(80_000L, 120_000L, 100_000L, 140_000L)
        fun verify(metadata: CmafBoxInspector.FragmentMetadata = table, origin: Long = 80_000L,
                   pts: List<Long> = times, count: Int = 4, wrongSize: Int = -1, wrongSync: Int = -1,
                   shifted: Boolean = true): CmafBoxInspector.FragmentMetadata {
            var i = 0
            return AvcHlsSegments.verifyExtractorSamples(metadata, origin, shifted, time = { pts[i] },
                size = { 80L + i + if (i == wrongSize) 1L else 0L },
                flags = { if ((i == 0) != (i == wrongSync)) 1 else 0 }, advance = { ++i < count })
        }
        assertEquals(table, verify())
        assertThrows(IllegalArgumentException::class.java) { verify(origin = -1L) }
        assertThrows(IllegalArgumentException::class.java) { verify(origin = 79_999L) }
        assertThrows(IllegalArgumentException::class.java) { verify(pts = times.dropLast(1) + 140_001L) }
        assertThrows(IllegalArgumentException::class.java) { verify(pts = times.sorted()) }
        assertThrows(IllegalArgumentException::class.java) { verify(count = 3) }
        assertThrows(IllegalArgumentException::class.java) { verify(count = 5) }
        assertThrows(IllegalArgumentException::class.java) { verify(wrongSize = 3) }
        assertThrows(IllegalArgumentException::class.java) { verify(wrongSync = 2) }
        assertThrows(IllegalArgumentException::class.java) { verify(base) }
        val missing = table.copy(sampleTimings = table.sampleTimings.map { it.copy(sampleFlags = null) })
        assertThrows(IllegalArgumentException::class.java) { verify(missing) }
        assertEquals(table.sampleTimings, verify(base, shifted = false).sampleTimings)
    }

    @Test fun timingTablePreservesExactOffsetsSizesAndMissingFields() {
        val pair = fragment(count = 2, missing = setOf(1))
        val measured = pair.copy(sampleTimings = listOf(pair.sampleTimings.first().copy(sampleSizeBytes = 80),
            pair.sampleTimings[1]))
        assertArrayEquals(longArrayOf(90_000, 90_000, 3_600, 2,
            90_000, 90_000, 1_800, 0, 0x0200_0000, 80,
            91_800, 91_800, 1_800, 0, -1, -1), AvcFragmentTiming.inputTable(measured))
        assertThrows(IllegalArgumentException::class.java) {
            AvcFragmentTiming.inputTable(measured.copy(sampleTimings =
                measured.sampleTimings.map { it.copy(sampleFlags = -1L) }))
        }
    }

    @Test fun timingReceiptKeepsRelativeGroupsAndRejectsMalformedWireRecords() {
        val wire = longArrayOf(20_000, 3, 0, 3, 120, 60_000, 2, -1)
        val result = AvcFragmentTiming.readReceipt(wire)
        assertEquals(20_000L, result.cadenceUs)
        assertEquals(3, result.largestGroup)
        assertEquals(listOf(AvcFragmentTiming.Group(0, 3, 120), AvcFragmentTiming.Group(60_000, 2, -1)),
            result.groups)
        assertThrows(IllegalArgumentException::class.java) { AvcFragmentTiming.readReceipt(wire.copyOf(7)) }
        assertThrows(IllegalArgumentException::class.java) {
            AvcFragmentTiming.readReceipt(wire.copyOf().also { it[6] = 4L })
        }
    }

    @Test fun transportReconstructsFractionalClockWithoutDrift() {
        for (duration in listOf(2_000_000L, 2_002_000L)) {
            val samples = List(60) { i -> AvcFragmentTiming.TransportSample(i * duration / 60, 8L, i == 0) }
            val table = AvcFragmentTiming.transportTable(duration, samples)
            assertEquals(3_000_000L, table[0])
            assertEquals(duration * 3, table[2])
            assertEquals(duration / 20, table[6])
            assertEquals(table[2], table[4 + 59 * 6] + table[6])
            assertThrows(IllegalArgumentException::class.java) {
                AvcFragmentTiming.transportTable(duration, samples.dropLast(1) +
                    samples.last().copy(ptsUs = samples.last().ptsUs + 100))
            }
        }
    }

    @Test fun measuresReorderedFramesAndIncludesLastGroup() {
        val reordered = fragment(sync = setOf(0, 2), order = listOf(0, 1, 2, 5, 3, 4))
        assertEquals(20_000L to 4, ReferenceAvcFragmentTiming.measure(reordered))
        assertEquals(40_000L to 100, ReferenceAvcFragmentTiming.measure(fragment(102, 3_600, setOf(0, 100))))
    }

    @Test fun missingFlagsRequireSpaceForTheEntireFragment() {
        val partial = fragment(sync = setOf(0, 3), missing = setOf(2))
        assertEquals(20_000L to 6, ReferenceAvcFragmentTiming.measure(partial))
        assertEquals(20_000L to 6, ReferenceAvcFragmentTiming.measure(fragment(missing = (0..5).toSet())))
        reject(fragment(241, sync = setOf(0, 50), missing = setOf(1)))
    }

    @Test fun rejectsUnsupportedGroupsAndPresentationTimes() {
        reject(fragment(sync = setOf(1)))
        reject(fragment(sync = setOf(0, 5)))
        reject(fragment(241))
        reject(fragment(order = listOf(0, 2, 2)))
        reject(fragment(sync = setOf(0, 3), order = listOf(0, 1, 4, 3, 2, 5)))
    }

    @Test fun rejectsInconsistentOrInexactCadence() {
        val valid = fragment()
        reject(valid.copy(timingComplete = false))
        reject(valid.copy(sampleCount = 5))
        reject(valid.copy(totalDurationTicks = 10_799))
        reject(valid.copy(timescale = 0))
        reject(valid.copy(timescale = 1))
        reject(fragment(duration = 0))
        assertEquals(33_333L to 6, ReferenceAvcFragmentTiming.measure(fragment(duration = 3_000)))
        val first = valid.sampleTimings.first()
        fun replace(sample: CmafBoxInspector.SampleTiming) =
            valid.copy(sampleTimings = listOf(sample) + valid.sampleTimings.drop(1))
        reject(replace(first.copy(durationTicks = null)))
        reject(replace(first.copy(decodeTimeTicks = 90_001)))
        reject(replace(first.copy(compositionOffsetTicks = 1)))
        assertThrows(ArithmeticException::class.java) {
            ReferenceAvcFragmentTiming.measure(replace(first.copy(presentationTimeTicks = Long.MAX_VALUE)))
        }
    }
}

// JVM reference for the original box-timing rules. Production uses the Rust planner.
private object ReferenceAvcFragmentTiming {
    private const val NON_SYNC = 0x0001_0000L

    /** Returns the exact frame interval in microseconds and largest group in frames. */
    fun measure(fragment: CmafBoxInspector.FragmentMetadata): Pair<Long, Int> {
        val samples = fragment.sampleTimings
        require(fragment.timingComplete && !fragment.durationIsEmpty &&
            samples.size == fragment.sampleCount && samples.size >= 2)
        val scale = requireNotNull(fragment.timescale)
        val step = requireNotNull(samples.first().durationTicks)
        require(scale in 1..0xffff_ffffL && step in 1..0xffff_ffffL)
        val micros = Math.multiplyExact(step, 1_000_000L)
        val cadenceUs = (micros + scale / 2) / scale
        require(cadenceUs in 8_333L..1_000_000L)
        val span = Math.multiplyExact(step, samples.size.toLong())
        require(fragment.totalDurationTicks == span)
        var decode = requireNotNull(fragment.baseDecodeTimeTicks)
        val first = requireNotNull(samples.first().presentationTimeTicks)
        require(decode >= 0 && first >= 0)
        Math.addExact(first, span)

        // Without complete flags reserve the entire fragment as one group.
        val complete = samples.all { it.sampleFlags != null }
        val seen = BooleanArray(240) // AvcArchiveSamples.read group limit
        var largest = 0
        var start = 0
        while (start < samples.size) {
            var end = if (complete) start + 1 else samples.size
            while (end < samples.size && requireNotNull(samples[end].sampleFlags) and NON_SYNC != 0L) end++
            val count = end - start
            require(count in 2..seen.size)
            largest = maxOf(largest, count)
            seen.fill(false, 0, count)
            for (index in start until end) {
                val sample = samples[index]
                sample.sampleFlags?.let { flags ->
                    require(flags in 0..0x0fff_ffffL)
                    if (index == start) require(flags and NON_SYNC == 0L)
                }
                require(sample.decodeTimeTicks == decode && sample.durationTicks == step)
                val pts = requireNotNull(sample.presentationTimeTicks)
                require(pts >= first && pts == Math.addExact(decode, sample.compositionOffsetTicks ?: 0L))
                decode = Math.addExact(decode, step)

                // B frames may be out of decode order, but every presentation
                // slot must occur once within the same sync group.
                val relative = Math.subtractExact(pts, first)
                val slot = relative / step - start
                require(relative % step == 0L && slot in 0L until count.toLong())
                require((index != start || slot == 0L) && !seen[slot.toInt()])
                seen[slot.toInt()] = true
            }
            start = end
        }
        return cadenceUs to largest
    }
}
