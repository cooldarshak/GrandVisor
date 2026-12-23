package app.grandvisor

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    private val other = TrackSelectionOverride(TrackGroup("2:audio", audio), 0)
    private fun tracks(vararg selected: TrackSelectionOverride) = Tracks(listOf(primary, alternate, other).map {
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

    @Test fun timedOutAlternateAfterCaptionToggleRestoresExactlyTheLastConfirmedCamera() {
        val confirmed = AvcCommentaryText.Committed(primary)
        assertTrue(confirmed.commit(11, alternate, alternate, tracks(alternate)))
        // A pending child may report no tracks, a previous observation,
        // or even a late track event after rollback was dispatched.
        assertFalse(confirmed.commit(12, other, other, tracks()))
        assertFalse(confirmed.commit(12, other, other, tracks(alternate)))
        assertFalse(confirmed.commit(12, other, alternate, tracks(other)))
        assertEquals(alternate, confirmed.rollback(11))
        assertNull(confirmed.rollback(12))
        assertNull(confirmed.rollback(null))
        assertFalse(AvcCommentaryText.ownsText(primary, confirmed.rollback(11), tracks(primary)))
        assertFalse(AvcCommentaryText.ownsText(primary, confirmed.rollback(11), tracks(other)))
        assertFalse(AvcCommentaryText.canSelect(true, primary, other, tracks(other), confirmed.matches(12, other)))
        assertFalse(AvcCommentaryText.canSelect(true, primary, alternate, tracks(alternate),
            confirmed.matches(12, alternate)))
        assertTrue(confirmed.commit(null, primary, primary, tracks(primary)))
        assertNull(confirmed.rollback(11))
        assertTrue(AvcCommentaryText.ownsText(primary, confirmed.rollback(null), tracks(primary)))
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
