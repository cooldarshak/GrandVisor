package app.grandvisor.tiled

/** Metadata bound for the clear AVC staging budget. The extractor and native
 * packet reader still have to establish actual sync samples and camera alignment. */
internal object AvcFragmentTiming {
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
        val cadenceUs = micros / scale
        require(micros % scale == 0L && (cadenceUs == 20_000L || cadenceUs == 40_000L))
        val span = Math.multiplyExact(step, samples.size.toLong())
        require(fragment.totalDurationTicks == span)
        var decode = requireNotNull(fragment.baseDecodeTimeTicks)
        val first = requireNotNull(samples.first().presentationTimeTicks)
        require(decode >= 0 && first >= 0)
        Math.addExact(first, span)

        // Without complete flags reserve the entire fragment as one group.
        val complete = samples.all { it.sampleFlags != null }
        val seen = BooleanArray(100) // AvcArchiveSamples.read group limit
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
