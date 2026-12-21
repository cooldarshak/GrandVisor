package app.grandvisor

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AvcCommentaryTextTest {
    private val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()
    private val primary = TrackSelectionOverride(TrackGroup("0:audio", audio), 0)
    private val alternate = TrackSelectionOverride(TrackGroup("1:audio", audio), 0)
    private fun tracks(vararg selected: TrackSelectionOverride) = Tracks(listOf(primary, alternate).map {
        Tracks.Group(it.mediaTrackGroup, false, intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(it in selected))
    })

    @Test fun enabledCaptionsRequireExactProgrammeOrAlreadySelectedCamera() {
        val original = tracks(primary)
        val onboard = tracks(alternate)
        assertTrue(AvcCommentaryText.canSelect(false, primary, alternate, original, false))
        assertFalse(AvcCommentaryText.canSelect(true, primary, alternate, original, false))
        assertFalse(AvcCommentaryText.canSelect(true, primary, alternate, original, true))
        assertTrue(AvcCommentaryText.canSelect(true, primary, primary, onboard, false))
        assertTrue(AvcCommentaryText.canSelect(true, primary, alternate, onboard, true))
        // Another camera sharing the same audio URI still has no verified text.
        assertFalse(AvcCommentaryText.canSelect(true, primary, alternate, onboard, false))
    }

    @Test fun toggleDuringDispatchAndReturnNeverExposesUnrelatedCues() {
        val original = tracks(primary)
        val onboard = tracks(alternate)
        assertTrue(AvcCommentaryText.ownsText(primary, primary, original))
        assertFalse(AvcCommentaryText.ownsText(primary, alternate, original))
        assertFalse(AvcCommentaryText.ownsText(primary, alternate, onboard))
        assertFalse(AvcCommentaryText.ownsText(primary, primary, onboard))
        assertFalse(AvcCommentaryText.ownsText(primary, primary, tracks(primary, alternate)))
        assertFalse(AvcCommentaryText.ownsText(primary, primary, tracks()))
        assertFalse(AvcCommentaryText.ownsText(primary, null, original))
        assertTrue(AvcCommentaryText.ownsText(primary, primary, original))
    }
}
