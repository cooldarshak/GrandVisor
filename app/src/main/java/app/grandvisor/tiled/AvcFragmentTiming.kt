package app.grandvisor.tiled

/** Marshals scoped CMAF metadata for the Rust AVC timing and GOP planner. */
internal object AvcFragmentTiming {
    private const val MAX_SAMPLES = 100_000
    private const val INPUT_HEADER = 4
    private const val INPUT_FIELDS = 6
    private const val RECEIPT_HEADER = 2
    private const val RECEIPT_FIELDS = 3

    data class Group(val startUs: Long, val frames: Int, val sampleWireBytes: Long)
    data class Plan(val cadenceUs: Long, val largestGroup: Int, val groups: List<Group>)
    internal data class TransportSample(val ptsUs: Long, val size: Long, val sync: Boolean)

    fun plan(fragment: CmafBoxInspector.FragmentMetadata): Plan =
        readReceipt(requireNotNull(NativeAvcSequence.planFragment(inputTable(fragment), null)))

    // The TS reader supplies decode order and original presentation times.
    // Give the common planner an exact nominal decode grid so it can check
    // completeness, all presentation slots and sync boundaries as for CMAF.
    internal fun transportTable(durationUs: Long, samples: List<TransportSample>): LongArray {
        require(samples.size in 2..MAX_SAMPLES && durationUs > 0 &&
            samples.first().ptsUs == 0L && samples.first().sync)
        val count = samples.size
        AvcCadence.nominal(durationUs, count)
        // Reduce the rational step to integral ticks for the Rust planner.
        // Convert each original PTS independently and reject off-grid input.
        var divisor = count.toLong()
        var remainder = durationUs % divisor
        while (remainder != 0L) {
            val next = divisor % remainder
            divisor = remainder
            remainder = next
        }
        val multiplier = count / divisor
        val ticks = durationUs / divisor
        require(multiplier <= 4294 && ticks <= 0xffff_ffffL)
        return LongArray(INPUT_HEADER + INPUT_FIELDS * samples.size).apply {
            this[0] = 1_000_000L * multiplier
            this[1] = 0L
            this[2] = durationUs * multiplier
            this[3] = samples.size.toLong()
            samples.forEachIndexed { index, sample ->
                require(sample.ptsUs in 0 until durationUs && sample.size > 0)
                val at = INPUT_HEADER + INPUT_FIELDS * index
                val slot = ((sample.ptsUs * count + durationUs / 2) / durationUs).toInt()
                require(AvcCadence.onGrid(sample.ptsUs, durationUs, count, slot))
                this[at] = index * ticks
                this[at + 1] = slot * ticks
                this[at + 2] = ticks
                this[at + 3] = (slot - index) * ticks
                this[at + 4] = if (sample.sync) 0L else 0x10000L
                this[at + 5] = sample.size
            }
        }
    }

    internal fun inputTable(fragment: CmafBoxInspector.FragmentMetadata): LongArray {
        val samples = fragment.sampleTimings
        require(fragment.timingComplete && !fragment.durationIsEmpty && samples.size == fragment.sampleCount &&
            samples.size in 2..MAX_SAMPLES)
        return LongArray(INPUT_HEADER + INPUT_FIELDS * samples.size).apply {
            this[0] = requireNotNull(fragment.timescale)
            this[1] = requireNotNull(fragment.baseDecodeTimeTicks)
            this[2] = requireNotNull(fragment.totalDurationTicks)
            this[3] = samples.size.toLong()
            samples.forEachIndexed { index, sample ->
                val at = INPUT_HEADER + INPUT_FIELDS * index
                this[at] = requireNotNull(sample.decodeTimeTicks)
                this[at + 1] = requireNotNull(sample.presentationTimeTicks)
                this[at + 2] = requireNotNull(sample.durationTicks)
                this[at + 3] = sample.compositionOffsetTicks ?: 0L
                this[at + 4] = sample.sampleFlags?.also { require(it >= 0L) } ?: -1L
                this[at + 5] = sample.sampleSizeBytes?.also { require(it > 0L) } ?: -1L
            }
        }
    }

    internal fun readReceipt(receipt: LongArray): Plan {
        require(receipt.size >= RECEIPT_HEADER + RECEIPT_FIELDS &&
            (receipt.size - RECEIPT_HEADER) % RECEIPT_FIELDS == 0)
        val cadence = receipt[0]
        val largest = receipt[1]
        require(AvcCadence.valid(cadence) && largest in 2L..AvcCadence.MAX_GROUP.toLong())
        val groups = List((receipt.size - RECEIPT_HEADER) / RECEIPT_FIELDS) { index ->
            val at = RECEIPT_HEADER + index * RECEIPT_FIELDS
            val start = receipt[at]
            val frames = receipt[at + 1]
            val bytes = receipt[at + 2]
            require(start >= 0L && frames in 2L..largest && (bytes > 0L || bytes == -1L))
            Group(start, frames.toInt(), bytes)
        }
        return Plan(cadence, largest.toInt(), groups)
    }
}
