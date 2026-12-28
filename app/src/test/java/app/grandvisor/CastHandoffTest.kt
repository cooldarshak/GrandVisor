package app.grandvisor

import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CastHandoffTest {
    @Test @Config(sdk = [36]) fun diagnosticEnabledStartupHandlesSynchronousPlaceholderTimeline() {
        val recording = DiagnosticLogs::class.java.getDeclaredField("recording").apply { isAccessible = true }
        val previous = recording.getBoolean(DiagnosticLogs)
        recording.setBoolean(DiagnosticLogs, true)
        try {
            for ((suffix, type) in listOf("m3u8" to "HLS", "mpd" to "DASH")) {
                val feed = FeedPlayer(RuntimeEnvironment.getApplication(),
                    PlayInfo("https://127.0.0.1:1/unused.$suffix", null, type),
                    "", "", "Pitwall-test", false, true, "en")
                try {
                    assertNull(feed.windowStartMs())
                    assertTrue(feed.player.mediaItemCount > 0)
                } finally { feed.release() }
            }
        } finally { recording.setBoolean(DiagnosticLogs, previous) }
    }

    @Test fun externalDisplayRequires720pAndRestoresTheSavedQualityCap() {
        val feed = FeedPlayer(RuntimeEnvironment.getApplication(),
            PlayInfo("https://127.0.0.1:1/unused.mpd", null, "DASH"), "", "", "Pitwall-test", false, true, "en",
            videoQuality = VideoQuality.P720)
        try {
            feed.setExternalQualityFloor(true)
            assertEquals(720, feed.player.trackSelectionParameters.minVideoHeight)
            assertEquals(720, feed.player.trackSelectionParameters.maxVideoHeight)
            feed.setVideoQuality(VideoQuality.P1080)
            assertEquals(720, feed.player.trackSelectionParameters.minVideoHeight)
            assertEquals(1080, feed.player.trackSelectionParameters.maxVideoHeight)
            feed.setExternalQualityFloor(false)
            assertEquals(0, feed.player.trackSelectionParameters.minVideoHeight)
            assertEquals(1080, feed.player.trackSelectionParameters.maxVideoHeight)
        } finally { feed.release() }
    }
    @Test fun protectedExternalOutputRequiresBothSecureAndProtectedBufferFlags() {
        val secure = android.view.Display.FLAG_SECURE
        val buffers = android.view.Display.FLAG_SUPPORTS_PROTECTED_BUFFERS
        assertFalse(app.grandvisor.cast.local.ExternalDisplayController.supportsProtectedDisplay(0))
        assertFalse(app.grandvisor.cast.local.ExternalDisplayController.supportsProtectedDisplay(secure))
        assertFalse(app.grandvisor.cast.local.ExternalDisplayController.supportsProtectedDisplay(buffers))
        assertTrue(app.grandvisor.cast.local.ExternalDisplayController.supportsProtectedDisplay(secure or buffers))
        val controller = app.grandvisor.cast.local.ExternalDisplayController
        assertTrue(controller.canRetainPresentation(2, false, 2, false, 0))
        assertFalse(controller.canRetainPresentation(2, false, 2, true, secure or buffers))
        assertFalse(controller.canRetainPresentation(2, true, 2, false, secure or buffers))
        assertFalse(controller.canRetainPresentation(2, true, 2, true, secure))
        assertFalse(controller.canRetainPresentation(2, true, 2, true, buffers))
        assertTrue(controller.canRetainPresentation(2, true, 2, true, secure or buffers))
        assertFalse(controller.canRetainPresentation(2, true, 3, true, secure or buffers))
    }
    @Test fun pausedDirectorRollbackStaysIdleUntilTheSelectedProgrammeResumes() {
        val feed = FeedPlayer(RuntimeEnvironment.getApplication(),
            PlayInfo("https://127.0.0.1:1/unused.m3u8", null, "HLS"), "", "", "Pitwall-test", false, true, "en")
        try {
            feed.stopProtectedComposedPlayback(5905787L, playWhenReady = false, enableVideo = false,
                deferPausedRollback = true)
            feed.setAudible(false)
            assertEquals(androidx.media3.common.Player.STATE_IDLE, feed.player.playbackState)
            assertEquals(5905787L, feed.player.currentPosition)
            feed.player.playWhenReady = true
            assertEquals(androidx.media3.common.Player.STATE_IDLE, feed.player.playbackState)
            feed.keepVideo()
            assertEquals(androidx.media3.common.Player.STATE_BUFFERING, feed.player.playbackState)
            feed.stopProtectedComposedPlayback(5905787L, playWhenReady = false, enableVideo = true,
                deferPausedRollback = true)
            feed.player.playWhenReady = true
            assertEquals(androidx.media3.common.Player.STATE_BUFFERING, feed.player.playbackState)
        } finally { feed.release() }
    }

    @Test fun replacingAParkedDirectorItemDoesNotPrepareTheReplacement() {
        val feed = FeedPlayer(RuntimeEnvironment.getApplication(),
            PlayInfo("https://127.0.0.1:1/unused.m3u8", null, "HLS"), "", "", "Pitwall-test", false, true, "en")
        try {
            feed.stopProtectedComposedPlayback(1234L, playWhenReady = false, enableVideo = true,
                deferPausedRollback = true)
            feed.player.setMediaItem(androidx.media3.common.MediaItem.fromUri("https://127.0.0.1:1/new.m3u8"))
            feed.player.playWhenReady = true
            assertEquals(androidx.media3.common.Player.STATE_IDLE, feed.player.playbackState)
        } finally { feed.release() }
    }

    @Test fun handoffDisablesActualMedia3TracksAndBudgetOrAudioChangesCannotReactivateThem() {
        val feed = FeedPlayer(RuntimeEnvironment.getApplication(),
            PlayInfo("https://127.0.0.1:1/unused.mpd", null, "DASH"), "", "", "Pitwall-test", false, true, "en")
        try {
            feed.setAudible(true)
            feed.player.playWhenReady = true
            feed.suspendForRemotePlayback(true)
            feed.setVideo(true, 1920, 1080)
            feed.keepVideo()
            feed.setAudible(true)
            assertFalse(feed.player.playWhenReady)
            assertFalse(feed.showingVideo)
            assertEquals(0f, feed.player.volume, 0f)
            assertTrue(feed.player.trackSelectionParameters.disabledTrackTypes.containsAll(setOf(C.TRACK_TYPE_VIDEO, C.TRACK_TYPE_AUDIO, C.TRACK_TYPE_TEXT)))
            // Removing/replacing a composed host can restore its original media source during casting.
            // That path must stay suppressed, and disconnect must still be able to re-enable it.
            feed.stopProtectedComposedPlayback(positionMs = 100L, playWhenReady = true, enableVideo = true)
            assertFalse(feed.showingVideo)
            assertFalse(feed.player.playWhenReady)
            assertTrue(C.TRACK_TYPE_VIDEO in feed.player.trackSelectionParameters.disabledTrackTypes)
            feed.suspendForRemotePlayback(false)
            feed.setVideo(true, 1920, 1080)
            feed.setAudible(true)
            assertTrue(feed.showingVideo)
            assertFalse(C.TRACK_TYPE_VIDEO in feed.player.trackSelectionParameters.disabledTrackTypes)
            assertFalse(C.TRACK_TYPE_AUDIO in feed.player.trackSelectionParameters.disabledTrackTypes)
            assertFalse(C.TRACK_TYPE_TEXT in feed.player.trackSelectionParameters.disabledTrackTypes)
        } finally { feed.release() }
    }
}
