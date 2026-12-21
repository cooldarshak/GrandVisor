package app.grandvisor.tiled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AvcFragmentTimingTest {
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
        assertThrows(IllegalArgumentException::class.java) { AvcFragmentTiming.measure(input) }
    }

    @Test fun measuresReorderedFramesAndIncludesLastGroup() {
        val reordered = fragment(sync = setOf(0, 2), order = listOf(0, 1, 2, 5, 3, 4))
        assertEquals(20_000L to 4, AvcFragmentTiming.measure(reordered))
        assertEquals(40_000L to 100, AvcFragmentTiming.measure(fragment(102, 3_600, setOf(0, 100))))
    }

    @Test fun missingFlagsRequireSpaceForTheEntireFragment() {
        val partial = fragment(sync = setOf(0, 3), missing = setOf(2))
        assertEquals(20_000L to 6, AvcFragmentTiming.measure(partial))
        assertEquals(20_000L to 6, AvcFragmentTiming.measure(fragment(missing = (0..5).toSet())))
        reject(fragment(101, sync = setOf(0, 50), missing = setOf(1)))
    }

    @Test fun rejectsUnsupportedGroupsAndPresentationTimes() {
        reject(fragment(sync = setOf(1)))
        reject(fragment(sync = setOf(0, 5)))
        reject(fragment(101))
        reject(fragment(order = listOf(0, 2, 2)))
        reject(fragment(sync = setOf(0, 3), order = listOf(0, 1, 4, 3, 2, 5)))
    }

    @Test fun rejectsInconsistentOrInexactCadence() {
        val valid = fragment()
        reject(valid.copy(timingComplete = false))
        reject(valid.copy(sampleCount = 5))
        reject(valid.copy(totalDurationTicks = 10_799))
        reject(valid.copy(timescale = 0))
        reject(valid.copy(timescale = 89_999)) // Rounds down to 20,000 us.
        reject(fragment(duration = 0))
        reject(fragment(duration = 3_000))
        val first = valid.sampleTimings.first()
        fun replace(sample: CmafBoxInspector.SampleTiming) =
            valid.copy(sampleTimings = listOf(sample) + valid.sampleTimings.drop(1))
        reject(replace(first.copy(durationTicks = null)))
        reject(replace(first.copy(decodeTimeTicks = 90_001)))
        reject(replace(first.copy(compositionOffsetTicks = 1)))
        assertThrows(ArithmeticException::class.java) {
            AvcFragmentTiming.measure(replace(first.copy(presentationTimeTicks = Long.MAX_VALUE)))
        }
    }
}
