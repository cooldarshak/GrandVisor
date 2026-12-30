package app.grandvisor.cast.local

import app.grandvisor.VideoQuality
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.TrackGroup
import androidx.media3.common.DrmInitData
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReceiverCodecSelectorTest {
    @Test fun aSoftwareAacDecoderSurvivesWhileSoftwareVideoFallbackIsRejectedAndSecureFlagsAreForwarded() {
        fun codec(name: String, mime: String, hardware: Boolean) = MediaCodecInfo.newInstance(name, mime, mime, null,
            hardware, !hardware, hardware, false, false)
        val aac = codec("c2.android.aac.decoder", "audio/mp4a-latm", false)
        val hevc = codec("OMX.amlogic.hevc.decoder.awesome2", "video/hevc", true)
        val softHevc = codec("c2.android.hevc.decoder", "video/hevc", false)
        val calls = mutableListOf<Triple<String, Boolean, Boolean>>()
        val selector = ReceiverCodecSelector(MediaCodecSelector { mime, secure, tunnel ->
            calls += Triple(mime, secure, tunnel)
            if (mime == "video/hevc") listOf(hevc, softHevc) else listOf(aac)
        })
        assertEquals(listOf(aac), selector.getDecoderInfos("audio/mp4a-latm", false, false))
        assertEquals(listOf(hevc), selector.getDecoderInfos("video/hevc", true, true))
        assertEquals(Triple("video/hevc", true, true), calls.last())
    }

    @Test fun directRecoveryUsesOnlySeamlessSameProtectionHevcInsideTheManualCeiling() {
        fun drm(key: Byte) = DrmInitData(DrmInitData.SchemeData(C.WIDEVINE_UUID, "video/mp4", byteArrayOf(key)))
        fun format(width: Int, height: Int, key: Byte?) = Format.Builder().setSampleMimeType("video/hevc")
            .setWidth(width).setHeight(height).setFrameRate(50f).setCodecs("hvc1.1.6.L93.B0")
            .setDrmInitData(key?.let(::drm)).build()
        for (secure in listOf(true, false)) {
            val key: Byte? = if (secure) 1 else null
            val target = format(960, 540, key)
            val lower = format(640, 360, key)
            val tracks = listOf(lower, target, format(1280, 720, key), format(480, 270, 2),
                lower.buildUpon().setFrameRate(25f).build(),
                lower.buildUpon().setSampleMimeType("video/avc").setCodecs("avc1.640028").build(),
                lower.buildUpon().setCodecs("hvc1.2.4.L93.B0").build())
            val exact = listOf(1)
            fun admitted(quality: VideoQuality, allow: Boolean, secureRoute: Boolean) =
                DirectQualityProtocol.recoveryTracks(quality, exact, tracks.indices.toList(), secureRoute, tracks::get) {
                    assertArrayEquals(intArrayOf(0, 1), it)
                    allow
                }
            assertEquals(listOf(0, 1), admitted(VideoQuality.P540, true, secure))
            assertEquals(exact, admitted(VideoQuality.P540, false, secure))
            assertEquals(exact, admitted(VideoQuality.P540, true, !secure))
            assertEquals(exact, admitted(VideoQuality.AUTO, true, secure))
            assertEquals(exact, DirectQualityProtocol.recoveryTracks(VideoQuality.P540, exact,
                listOf(1), secure, tracks::get) { fail("Unsupported tracks cannot be added"); false })
        }
    }

    @Test fun passiveRecoveryRanksOnlyThePlayingGroupAndRequiresItsActiveLowerTrack() {
        fun track(id: String, width: Int, height: Int, bitrate: Int) = Format.Builder()
            .setId(id).setSampleMimeType("video/hevc").setCodecs("hvc1.1.6.L93.B0")
            .setWidth(width).setHeight(height).setFrameRate(50f).setAverageBitrate(bitrate).build()
        val low = track("low", 640, 360, 700_000)
        val target = track("target", 960, 540, 1_200_000)
        val incompatible = low.buildUpon().setId("other").setFrameRate(25f).build()
        fun group(id: String, active: Int, high: Format) = Tracks.Group(
            TrackGroup(id, low, high, incompatible), true, IntArray(3) { C.FORMAT_HANDLED },
            BooleanArray(3) { it == active })
        val incumbent = group("playing", 0, target)
        val rival = group("rival", -1, track("rival-high", 960, 540, 2_000_000))
        val groups = listOf(rival, incumbent)
        val choice = requireNotNull(DirectQualityProtocol.chooseTracks(groups, 540, 960, true))
        assertSame(incumbent, choice.first)
        assertSame(rival, DirectQualityProtocol.chooseTracks(groups, 540, 960, false)?.first)
        assertNull(DirectQualityProtocol.chooseTracks(listOf(rival), 540, 960, true))
        val admitted = DirectQualityProtocol.recoveryTracks(VideoQuality.P540, choice.second,
            listOf(0, 1, 2), false, incumbent::getTrackFormat) { true }
        assertEquals(listOf(0, 1), admitted)
        assertTrue(DirectQualityProtocol.retainsInput(incumbent, admitted, low))
        assertFalse(DirectQualityProtocol.retainsInput(incumbent, admitted, null))
        assertFalse(DirectQualityProtocol.retainsInput(incumbent, admitted, low.buildUpon().setId("stale").build()))
        assertFalse(DirectQualityProtocol.retainsInput(incumbent, admitted, low.buildUpon().setWidth(480).build()))
        val wrongRung = group("playing", 2, target)
        assertFalse(DirectQualityProtocol.retainsInput(wrongRung, admitted, incompatible))
        assertFalse(DirectQualityProtocol.retainsInput(wrongRung, admitted, low))
    }

    @Test fun media3ExclusionExpiryPromotesWithoutRecreatingTheSelection() {
        fun track(width: Int, height: Int, bitrate: Int) = Format.Builder().setSampleMimeType("video/hevc")
            .setWidth(width).setHeight(height).setFrameRate(50f).setCodecs("hvc1.1.6.L93.B0")
            .setAverageBitrate(bitrate).setPeakBitrate(bitrate).build()
        val group = androidx.media3.common.TrackGroup("camera",
            track(480, 270, 350_000), track(640, 360, 700_000), track(960, 540, 1_200_000))
        val definition = androidx.media3.exoplayer.trackselection.ExoTrackSelection.Definition(
            group, intArrayOf(0, 1, 2), 0)
        val meter = androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(
            RuntimeEnvironment.getApplication()).build()
        val fit = app.grandvisor.TileFit().apply { qualityHeight = 540 }
        val factory = app.grandvisor.TileFitSelectionFactory(fit, directReceiver = true)
        val selection = requireNotNull(factory.createTrackSelections(arrayOf(definition), meter,
            androidx.media3.exoplayer.source.MediaSource.MediaPeriodId("camera"), androidx.media3.common.Timeline.EMPTY).single())
        fun activeHeight(): Int {
            selection.updateSelectedTrack(0L, 5_000_000L, C.TIME_UNSET, emptyList(),
                Array(3) { androidx.media3.exoplayer.source.chunk.MediaChunkIterator.EMPTY })
            return selection.selectedFormat.height
        }
        selection.enable()
        try {
            assertEquals(540, activeHeight())
            assertTrue(selection.excludeTrack(selection.selectedIndex, 1_000L))
            assertEquals(360, activeHeight())
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1_001L))
            assertEquals(540, activeHeight())
        } finally { selection.disable() }
    }

    @Test fun replacementVideoRequiresAuthorizedEncryptionAndAnAdvertisedHardwareDecoder() {
        val software = MediaCodecInfo.newInstance("c2.android.hevc.decoder", "video/hevc", "video/hevc",
            null, false, true, false, false, false)
        val secureQueries = mutableListOf<Boolean>()
        val selector = ReceiverCodecSelector(MediaCodecSelector { _, secure, _ ->
            secureQueries += secure
            listOf(software)
        })
        val protected = Format.Builder().setSampleMimeType("video/hevc")
            .setDrmInitData(DrmInitData(DrmInitData.SchemeData(C.WIDEVINE_UUID, "video/mp4", byteArrayOf(1))))
            .build()

        val context = RuntimeEnvironment.getApplication()
        assertFalse(selector.offersVideoFormat(context, protected, protectedOffer = false))
        assertTrue(secureQueries.isEmpty())
        assertFalse(selector.offersVideoFormat(context, protected, protectedOffer = true))
        assertEquals(listOf(true, false), secureQueries)
    }
}
