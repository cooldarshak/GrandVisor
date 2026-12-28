package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DynamicPolicyTest {
    @Test fun adaptiveHevcKeepsTheDecoderOnAnIncompatibleSameSizeCropChange() {
        val decoded = 1920 to 1088
        assertFalse(AdaptiveCodecEnvelope.permitsHevcCropTransition(1920 to 1080, decoded, 1280 to 720, decoded))
        assertTrue(AdaptiveCodecEnvelope.permitsHevcCropTransition(1920 to 1080, decoded, 1920 to 1080, decoded))
        assertTrue(AdaptiveCodecEnvelope.permitsHevcCropTransition(1920 to 1080, decoded, 1280 to 720, 1280 to 768))
    }

    @Test fun missingMedia3RateUsesPreparedArchiveForOnboardCapacity() {
        val rate = requireNotNull(AdaptiveCodecEnvelope.playbackRate(sequenceOf(-1f), 50.0))
        val size = AdaptiveCodecEnvelope.choose(1920, 1080, 4096, 16, 16,
            { 2176 }, { w, h -> w * h * rate <= 3840 * 2176 * 50 })
        assertEquals(3840 to 2176, size)
        assertEquals(29.97, AdaptiveCodecEnvelope.playbackRate(sequenceOf(-1f), 29.97))
        assertEquals(60.0, AdaptiveCodecEnvelope.playbackRate(sequenceOf(60f), 50.0))
        assertNull(AdaptiveCodecEnvelope.playbackRate(sequenceOf(-1f, Float.NaN), 0.0))
    }

    @Test fun envelopeRespectsVendorLimitsAlignmentAndThroughput() {
        assertEquals(3072 to 1536, AdaptiveCodecEnvelope.choose(1024, 768, 3081, 16, 16,
            { 1541 }, { w,h -> w % 16 == 0 && h % 16 == 0 }))
        assertEquals(2560 to 1440, AdaptiveCodecEnvelope.choose(1280, 720, 8192, 16, 16,
            { if (it > 2560) error("unsupported") else 2160 }, { w,h -> w*h <= 2560*1440 }))
        assertNull(AdaptiveCodecEnvelope.choose(1920, 1080, 4096, 16, 16, { 2160 }, { _,_ -> false }))
        assertNull(AdaptiveCodecEnvelope.choose(-1, 1080, 4096, 16, 16, { 2160 }, { _,_ -> true }))
    }

    @Test fun catalogueUsesFourDigitYearsAndPreservesHistoricalVenueBoundaries() {
        assertTrue(CatalogueSearch("Silverstone 2101").matches(2101, "British Grand Prix"))
        assertFalse(CatalogueSearch("Silverstone 2101").matches(2024, "British Grand Prix"))
        assertFalse(CatalogueSearch("Silverstone").matches(1982, "British Grand Prix"))
        assertFalse(CatalogueSearch("Silverstone").matches(-1, "British Grand Prix"))
    }

    @Test fun manualSampleCannotCrossSessionsOrJumpAcrossASeek() {
        val history = PlanA401.ManualOrder()
        val channels = listOf(Channel("F1 Live", 98)) + (11..15).map { Channel("Driver", it, racingNumber = it) }
        for (size in 2..5) history.record(33, channels.take(size), size*1600L)
        assertEquals(channels.take(5), history.capturedOrder(33, channels)?.channels)
        history.record(34, channels.take(2), 4100)
        assertNull(history.capturedOrder(33, channels))
        for (size in 3..5) history.record(34, channels.take(size), size*1000L)
        assertNull(history.capturedOrder(34, channels))
    }
}
