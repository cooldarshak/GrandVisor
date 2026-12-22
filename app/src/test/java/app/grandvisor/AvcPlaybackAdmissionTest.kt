package app.grandvisor

import app.grandvisor.tiled.NativeStitchingDeviceBudget.Headroom
import org.junit.Assert.*
import org.junit.Test

class AvcPlaybackAdmissionTest {
    @Test fun staggeredStartupAccountsForDecodeWorkBeforeTheFirstVisibleFrame() {
        val groups = List(4) { 100 }
        assertEquals(2_000_000L, AvcPlaybackAdmission.phaseLeadUs(groups, List(4) { 20_000L }, 1f, 350_000L))
        assertEquals(3_000_000L, AvcPlaybackAdmission.phaseLeadUs(groups, List(4) { 33_333L }, 2f, 350_000L))
        assertEquals(350_000L, AvcPlaybackAdmission.phaseLeadUs(listOf(6), listOf(33_333L), 1f, 350_000L))
    }

    @Test fun laterCutRequiresFreshClockAndRoomForTheNextProgrammeFetch() {
        val sample = AvcPlaybackAdmission.ClockSample(3_000_000L, 12_000L, 10_000_000_000L)
        fun admit(clock: AvcPlaybackAdmission.ClockSample = sample, ageNs: Long = 100_000_000L,
                  lastPresented: Long = 3_150_000L, nextReadNs: Long = 450_000_000L, speed: Float = 1f,
                  reads: Int = 1) =
            AvcPlaybackAdmission.canWaitForLaterCut(clock, sample.observedNs + ageNs, lastPresented, 4_000_000L,
                4_600_000L, nextReadNs, speed, reads)
        assertTrue(admit())
        assertFalse(admit(ageNs = -1L))
        assertFalse(admit(ageNs = 201_000_000L))
        assertFalse(admit(clock = sample.copy(positionUs = Long.MAX_VALUE)))
        assertFalse(admit(clock = sample.copy(bufferedMs = 11_999L)))
        assertFalse(admit(lastPresented = 3_940_000L))
        assertFalse(admit(nextReadNs = 0L))
        assertFalse(admit(nextReadNs = 540_000_000L))
        assertFalse(admit(reads = 2))
        val faster = sample.copy(bufferedMs = 18_000L)
        assertTrue(admit(clock = faster, nextReadNs = 330_000_000L, speed = 1.5f))
        assertFalse(admit(clock = faster, nextReadNs = 340_000_000L, speed = 1.5f))
        assertFalse(admit(clock = faster, speed = 2f))
    }

    private fun span(w: Int, h: Int) = AvcSampleWindow.Span(0, 500000, 25, w, h, 20000, true)
    private val mixed = listOf(span(1920,1080), span(1280,720), span(960,540), span(1280,720))
    private val rates = listOf(8000000, 4000000, 2000000, 4000000)
    @Test fun phasedTransportBoundsScratchWithoutDroppingTheSuccessorOrBypassingAdmission() {
        val input = AvcPlaybackAdmission.inputAllowance(rates, 6_000_000L, embeddedInit = true)
        val staging = app.grandvisor.tiled.AvcArchiveSamples.stagingBytes(2).toLong()
        val full = Headroom(false, false, 4_000_000_000L, 500_000_000L, (3 * input + staging) * 4)
        fun budget(h: Headroom) = AvcPlaybackAdmission.phasedInputBudget(input, staging, h)
        assertEquals(input * 3, budget(full))
        assertEquals(input * 3 - 1, budget(full.copy(jvmHeadroom = full.jvmHeadroom - 1)))
        val bounded = full.copy(jvmHeadroom = (2 * input + staging) * 4)
        assertEquals(input * 2, budget(bounded))
        assertNull(budget(bounded.copy(jvmHeadroom = bounded.jvmHeadroom - 1)))
        assertNull(budget(full.copy(lowMemory = true)))
        assertNull(budget(full.copy(available = full.threshold + staging)))
        assertNull(AvcPlaybackAdmission.phasedInputBudget(Long.MAX_VALUE, staging, full))
    }

    @Test fun transportChargesInBandHeadersOnceAndKeepsTheDemuxCopy() {
        val mp4 = requireNotNull(AvcPlaybackAdmission.cost(mixed, 6_000_000, rates, 1920, 1080))
        val ts = requireNotNull(AvcPlaybackAdmission.cost(mixed, 6_000_000, rates, 1920, 1080,
            usesTransportStream = true))
        assertEquals(mixed.size.toLong() * app.grandvisor.tiled.F1HlsFeedCapture.MAX_INIT_BYTES, mp4.input - ts.input)
        assertEquals(ts.input * 3 + app.grandvisor.tiled.AvcArchiveSamples.stagingBytes(mixed.size), ts.heap)
        assertEquals(mp4.pictures, ts.pictures)
        assertEquals(mp4.codecRate, ts.codecRate)
    }

    @Test fun mixedSourcesChargeBothSegmentsAndRequireAggregateCapacity() {
        val plan = requireNotNull(AvcPlaybackAdmission.cost(mixed, 2000000, rates, 1920, 1080))
        val large = requireNotNull(AvcPlaybackAdmission.cost(mixed, 2000000, rates, 3840, 2160))
        assertEquals(12L * (3840 * 2160 - 1920 * 1080), large.total - plan.total)
        assertNull(AvcPlaybackAdmission.cost(mixed, 2000000, rates, 0, 0))
        assertEquals(200, plan.fps)
        assertTrue(plan.codecRate in 50 until plan.fps)
        assertEquals(172972800L, plan.pictures)
        assertTrue(plan.heap > 2 * plan.input)
        assertTrue(plan.total > plan.heap + plan.pictures)
        val m = Headroom(false, false, plan.total * 2 + 1024, 1024, plan.heap * 2)
        assertTrue(AvcPlaybackAdmission.fits(plan, m))
        assertFalse(AvcPlaybackAdmission.fits(plan, m.copy(lowMemory=true)))
        assertFalse(AvcPlaybackAdmission.fits(plan, m.copy(available=m.available-1)))
        assertFalse(AvcPlaybackAdmission.fits(plan, m.copy(jvmHeadroom=m.jvmHeadroom-1)))
        val low = requireNotNull(AvcPlaybackAdmission.cost(List(4) { mixed[2] }, 1000000, rates, 1920, 1080))
        assertTrue(low.pictures < plan.pictures && low.input < plan.input)
    }
    @Test fun missingCadenceOrTimebaseNeverTriggersHandoff() {
        val sample = mixed.first()
        for (bad in listOf(sample.copy(cadenceUs=null), sample.copy(end=1), sample.copy(count=0),
            sample.copy(start=100), sample.copy(width=0), sample.copy(height=1079))) {
            assertNull(AvcPlaybackAdmission.cost(mixed.drop(1)+bad, 2000000, rates, 1920, 1080))
        }
        assertNull(AvcPlaybackAdmission.cost(mixed, 2000000, rates.drop(1)+(-1), 1920, 1080))
    }

    @Test fun acceleratedPlaybackRequiresMatchingAggregateThroughput() {
        fun plan(speed: Float) = AvcPlaybackAdmission.cost(mixed, 2000000, rates, 1920, 1080, speed)
        assertEquals(300, requireNotNull(plan(1.5f)).fps)
        assertEquals(200, requireNotNull(plan(0.5f)).fps)
        assertNull(plan(Float.NaN))
        assertNull(plan(0f))
    }

    private val base = requireNotNull(AvcPlaybackAdmission.cost(mixed, 2_000_000, rates, 1920, 1080, 1.5f))
    private val ample = Headroom(false, false, Long.MAX_VALUE, 0, Long.MAX_VALUE)

    private fun expand(memory: Headroom = ample, supports: (AvcPlaybackAdmission.Cost) -> Boolean) =
        AvcPlaybackAdmission.reserveExpansion(base, mixed.size, 25, 20_000, 2_000_000,
            rates, 1920, 1080, 1.5f, memory, supportsRate = supports)

    @Test fun lowRamCanAdmitMeasuredBaseWithoutOptionalOverlap() {
        val threshold = 64L * 1024 * 1024
        val device = Headroom(true, false, threshold + 8L * base.total, threshold, 4L * base.heap)
        assertTrue(AvcPlaybackAdmission.canInspectInput(base.input, device))
        assertTrue(AvcPlaybackAdmission.fits(base, device))
        assertFalse(AvcPlaybackAdmission.fits(base, device.copy(available = device.available - 1)))
        assertFalse(AvcPlaybackAdmission.fits(base, device.copy(jvmHeadroom = device.jvmHeadroom - 1)))
        assertFalse(AvcPlaybackAdmission.canInspectInput(base.input, device.copy(lowMemory = true)))
        assertEquals(AvcPlaybackAdmission.ExpansionBudget(base, mixed.size, 0),
            expand(device) { error("Low-RAM admission must not reserve a decoder overlap") })
        val replacement = base.copy(heap = base.heap + base.input, total = base.total + base.input)
        val enoughForReplacement = device.copy(available = threshold + 8L * replacement.total,
            jvmHeadroom = 4L * replacement.heap)
        assertEquals(AvcPlaybackAdmission.ExpansionBudget(replacement, mixed.size, 0, canReplace = true),
            expand(enoughForReplacement) { error("Low-RAM admission must not reserve extra camera slots") })
    }

    @Test fun expansionUsesFullGeometryAndAnOverlappingInputWindow() {
        val reserve = expand { true }
        assertEquals(8, reserve.maxCameras)
        assertTrue(reserve.canReplace)
        assertEquals(8_000_000, reserve.additionalRate)
        val worst = requireNotNull(AvcPlaybackAdmission.cost(List(8) { span(1920, 1080) },
            2_000_000, rates + List(4) { 8_000_000 }, 1920, 1080, 1.5f))
        assertEquals(worst.copy(heap = worst.heap + worst.input, total = worst.total + worst.input), reserve.cost)
        assertEquals(600, reserve.cost.codecRate)
        val exact = ample.copy(available = reserve.cost.total * 2, jvmHeadroom = reserve.cost.heap * 2)
        assertEquals(reserve, expand(exact) { true })
        assertEquals(7, expand(exact.copy(available = exact.available - 1)) { true }.maxCameras)
        assertEquals(7, expand(exact.copy(jvmHeadroom = exact.jvmHeadroom - 1)) { true }.maxCameras)
    }

    @Test fun reserveStopsAtTheCurrentDecoderThroughputAndKeepsAnAdmittedBase() {
        val checks = mutableListOf<Int>()
        val reserve = expand {
            checks.add(it.codecRate)
            it.codecRate <= 450
        }
        assertEquals(listOf(600, 525, 450), checks)
        assertEquals(6, reserve.maxCameras)
        assertTrue(reserve.canReplace)
        val unchanged = AvcPlaybackAdmission.ExpansionBudget(base, mixed.size, 0)
        assertEquals(unchanged, expand(ample.copy(lowMemory = true)) { error("No hardware probe expected") })
        assertEquals(unchanged, AvcPlaybackAdmission.reserveExpansion(base, mixed.size, 25, 20_000,
            2_000_000, rates.dropLast(1), 1920, 1080, 1.5f, ample) { error("Missing lane") })
    }

    @Test fun replacementKeepsMixedLanesWhenTheDecoderCannotExpand() {
        val replacement = base.copy(heap = base.heap + base.input, total = base.total + base.input)
        val expected = AvcPlaybackAdmission.ExpansionBudget(replacement, mixed.size, 0, canReplace = true)
        assertEquals(expected, expand { false })
        val exact = ample.copy(available = replacement.total * 2, jvmHeadroom = replacement.heap * 2)
        assertEquals(expected, expand(exact) { error("No expansion fits") })
        val unchanged = AvcPlaybackAdmission.ExpansionBudget(base, mixed.size, 0)
        assertFalse(unchanged.canReplace)
        assertEquals(unchanged, expand(exact.copy(available = exact.available - 1)) { true })
        assertEquals(unchanged, expand(exact.copy(jvmHeadroom = exact.jvmHeadroom - 1)) { true })
    }

    @Test fun expansionDoesNotChargeExistingSmallerPicturesAsFullResolution() {
        val sizes = mixed.zip(rates) { lane, rate ->
            app.grandvisor.tiled.AvcRenditions.Size(lane.width, lane.height, rate)
        }
        val fromMixed = AvcPlaybackAdmission.reserveExpansion(base, mixed.size, 25, 20_000, 2_000_000,
            rates, 1920, 1080, 1.5f, ample, existingSizes = sizes) { true }
        val fromLargest = expand { true }
        assertEquals(fromLargest.maxCameras, fromMixed.maxCameras)
        assertTrue(fromMixed.cost.pictures < fromLargest.cost.pictures)
        assertTrue(fromMixed.cost.codecRate < fromLargest.cost.codecRate)
        assertEquals(fromLargest.cost.input, fromMixed.cost.input)
    }

    @Test fun selectionBeyondEightStillPricesEveryLaneAndRespectsHeadroom() {
        val limit = AppState.MAX_SINGLE_DECODER_FEEDS
        for (count in 5..limit) {
            val sizes = List(count) { span(320, 180) }
            val bits = List(count) { 400_000 }
            val cost = requireNotNull(AvcPlaybackAdmission.cost(sizes, 2_000_000, bits, 1920, 1080))
            assertEquals(50 * count, cost.codecRate)
            assertFalse(AvcPlaybackAdmission.fits(cost, ample.copy(jvmHeadroom = cost.heap)))
            val reserve = AvcPlaybackAdmission.reserveExpansion(cost, count, 25, 20_000, 2_000_000,
                bits, 1920, 1080, 1f, ample) { true }
            assertEquals(minOf(limit, maxOf(8, count + 1)), reserve.maxCameras)
        }
        assertNull(AvcPlaybackAdmission.cost(List(limit + 1) { span(320, 180) },
            2_000_000, List(limit + 1) { 400_000 }, 1920, 1080))
    }

    @Test fun fullGenerationCanReplaceWithoutAnotherCodec() {
        val eight = requireNotNull(AvcPlaybackAdmission.cost(mixed + mixed, 2_000_000, rates + rates, 1920, 1080))
        val reserve = AvcPlaybackAdmission.reserveExpansion(eight, 8, 25, 20_000, 2_000_000,
            rates + rates, 1920, 1080, 1f, ample, "unused")
        val replacement = eight.copy(heap = eight.heap + eight.input, total = eight.total + eight.input)
        assertEquals(AvcPlaybackAdmission.ExpansionBudget(replacement, 8, 0, canReplace = true), reserve)
    }
}
