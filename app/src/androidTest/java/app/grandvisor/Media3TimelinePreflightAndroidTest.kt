package app.grandvisor

import android.net.Uri
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.SilenceMediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.cast.local.ReceiverReplayWindow
import app.grandvisor.cast.local.ReceiverProgrammeWindows
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Actual Android Media3 ownership transfer on the existing playback looper.
 * Synthetic source-only fixture, not physical video cadence qualification. */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class Media3TimelinePreflightAndroidTest {
    private class Source(tag:String):WrappingMediaSource(SilenceMediaSource.Factory().setTag(tag)
        .setDurationUs(10_000_000).createMediaSource()) {
        val prepared=AtomicInteger()
        val released=AtomicInteger()
        override fun prepareSourceInternal(){super.prepareSourceInternal();prepared.incrementAndGet()}
        override fun releaseSourceInternal(){super.releaseSourceInternal();released.incrementAndGet()}
    }
    @Test fun realAndroidSamePlayerTimelineLeaseTransfersWithoutRepreparing() {
        val instrument=InstrumentationRegistry.getInstrumentation()
        val prior=Source("prior")
        val successor=Source("successor")
        lateinit var player:ExoPlayer
        lateinit var lease:Media3TimelinePreflight
        instrument.runOnMainSync {
            val bandwidth=DefaultBandwidthMeter.getSingletonInstance(instrument.targetContext)
            player=ExoPlayer.Builder(instrument.targetContext).setBandwidthMeter(bandwidth).build()
            player.trackSelectionParameters=player.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).setTrackTypeDisabled(C.TRACK_TYPE_VIDEO,true).build()
            player.setMediaSource(prior,1000);player.prepare()
            lease=Media3TimelinePreflight(successor,player.playbackLooper,bandwidth)
        }
        try {
            val deadline=android.os.SystemClock.elapsedRealtime()+5_000L
            while(prior.prepared.get()==0&&android.os.SystemClock.elapsedRealtime()<deadline)
                android.os.SystemClock.sleep(10)
            assertEquals(1,prior.prepared.get())
            assertTrue(runBlocking { withTimeout(5000L){lease.begin().await()} })
            assertFalse(lease.playerAttached.isCompleted)
            instrument.runOnMainSync {
                assertEquals(prior.mediaItem,player.currentMediaItem)
                assertEquals(0,prior.released.get())
                player.setMediaSource(lease.source,1500);player.prepare()
            }
            runBlocking { withTimeout(5000L){lease.playerAttached.await()} }
            assertTrue(runBlocking { withTimeout(5000L){lease.retire().await()} })
            assertEquals(1,successor.prepared.get())
            assertEquals(0,successor.released.get())
        } finally {
            lease.retire()
            instrument.runOnMainSync { player.release() }
        }
        assertEquals(1,successor.released.get())
        verifyQueuedProgrammeLease()
    }

    private fun verifyQueuedProgrammeLease() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val prior = Source("queued-prior")
        val successor = Source("queued-successor")
        val currentReady = CompletableDeferred<Unit>()
        val slid = CompletableDeferred<Unit>()
        val activeCutEnd = CompletableDeferred<Long>()
        val nextWindow = CompletableDeferred<Pair<Long, Long>>()
        val rolling = object : WrappingMediaSource(prior) {
            private lateinit var original: Timeline

            override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
                original = newTimeline
                super.onChildSourceInfoRefreshed(newTimeline)
            }

            fun slide(offsetUs: Long) {
                refreshSourceInfo(object : ForwardingTimeline(original) {
                    override fun getWindow(windowIndex: Int, window: Timeline.Window,
                                           defaultPositionProjectionUs: Long): Timeline.Window =
                        super.getWindow(windowIndex, window, defaultPositionProjectionUs).apply {
                            positionInFirstPeriodUs += offsetUs
                            durationUs -= offsetUs
                        }

                    override fun getPeriod(periodIndex: Int, period: Timeline.Period, setIds: Boolean): Timeline.Period =
                        super.getPeriod(periodIndex, period, setIds).apply { positionInWindowUs -= offsetUs }
                })
            }
        }
        val programmeSource = ReceiverProgrammeWindows.Source(rolling)
        lateinit var player: ExoPlayer
        lateinit var lease: Media3TimelinePreflight
        lateinit var endCut: ReceiverProgrammeWindows.Cut
        instrument.runOnMainSync {
            val bandwidth = DefaultBandwidthMeter.getSingletonInstance(instrument.targetContext)
            player = ExoPlayer.Builder(instrument.targetContext).setBandwidthMeter(bandwidth).build()
            player.volume = 0f
            player.addListener(object : Player.Listener {
                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (timeline.isEmpty || player.currentMediaItemIndex != 0) return
                    val window = timeline.getWindow(0, Timeline.Window())
                    if (window.positionInFirstPeriodUs != 1_000_000L) return
                    slid.complete(Unit)
                    // Media3 can rebase a dormant clip after it releases the
                    // outgoing period. Verify the applied cut while it plays.
                    val endUs = window.positionInFirstPeriodUs + window.durationUs
                    if (reason == Player.TIMELINE_CHANGE_REASON_SOURCE_UPDATE && endUs != 10_000_000L)
                        activeCutEnd.complete(endUs)
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY && player.currentMediaItem?.localConfiguration?.tag == "queued-prior")
                        currentReady.complete(Unit)
                }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (mediaItem?.localConfiguration?.tag != "queued-successor" ||
                        reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) return
                    val window = player.currentTimeline.getWindow(player.currentMediaItemIndex, Timeline.Window())
                    nextWindow.complete(window.positionInFirstPeriodUs to window.defaultPositionUs)
                }
            })
            player.setMediaSource(programmeSource, 2_000L)
            player.prepare()
            lease = Media3TimelinePreflight(successor, player.playbackLooper, bandwidth)
        }
        try {
            assertTrue(runBlocking { withTimeout(5_000L) { lease.begin().await() } })
            runBlocking { withTimeout(5_000L) { currentReady.await() } }
            assertTrue(Handler(player.playbackLooper).post { rolling.slide(1_000_000L) })
            runBlocking { withTimeout(5_000L) { slid.await() } }
            lateinit var refusedCut: ReceiverProgrammeWindows.Cut
            instrument.runOnMainSync {
                val original = checkNotNull(player.currentMediaItem)
                refusedCut = checkNotNull(programmeSource.prepareEndCut(original, 3_000_000L) { false })
                player.replaceMediaItem(0, refusedCut.item)
            }
            assertFalse(runBlocking { withTimeout(5_000L) { refusedCut.receipt.await() } })
            instrument.runOnMainSync {
                val original = checkNotNull(player.currentMediaItem)
                assertEquals("queued-prior", original.localConfiguration?.tag)
                val window = player.currentTimeline.getWindow(0, Timeline.Window())
                assertEquals(10_000_000L, window.positionInFirstPeriodUs + window.durationUs)
                val queuedSource = ReceiverProgrammeWindows.Source(lease.source, 4_000_000L, queued = true)
                player.addMediaSource(queuedSource)
                assertEquals(0L, programmeSource.activePeriodStartUs)
                endCut = checkNotNull(programmeSource.prepareEndCut(original, 3_000_000L))
                assertEquals(3_000_000L, endCut.item.clippingConfiguration.endPositionUs)
                // Queue a metadata-only update before the clip update reaches the playback looper.
                player.replaceMediaItem(0, original.buildUpon().setMediaMetadata(
                    original.mediaMetadata.buildUpon().setTitle("New programme title").build()).build())
                player.replaceMediaItem(0, endCut.item)
            }
            assertTrue(runBlocking { withTimeout(5_000L) { endCut.receipt.await() } })
            assertEquals(3_000_000L, runBlocking { withTimeout(5_000L) { activeCutEnd.await() } })
            instrument.runOnMainSync { player.play() }
            assertEquals(4_000_000L to 0L, runBlocking { withTimeout(8_000L) { nextWindow.await() } })
            runBlocking { withTimeout(5_000L) { lease.playerAttached.await() } }
            assertTrue(runBlocking { withTimeout(5_000L) { lease.retire().await() } })
            instrument.runOnMainSync {
                assertEquals(1, player.currentMediaItemIndex)
                player.removeMediaItem(0)
                assertEquals("queued-successor", player.currentMediaItem?.localConfiguration?.tag)
            }
            assertEquals(1, prior.prepared.get())
            assertEquals(1, successor.prepared.get())
        } finally {
            lease.retire()
            instrument.runOnMainSync { player.release() }
        }
        assertEquals(1, prior.released.get())
        assertEquals(1, successor.released.get())
    }

    @Test fun actualRollingDashWindowReanchorsTheReceiverWithoutStartingADecoder() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val uri = Uri.parse("https://receiver-fixture.invalid/manifest.mpd")
        val availability = Instant.now().minusSeconds(20)
        fun manifest(firstVideoTick: Int, firstAudioTick: Int) = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="dynamic" availabilityStartTime="$availability"
                 minimumUpdatePeriod="PT20S" timeShiftBufferDepth="PT30S" minBufferTime="PT1S">
              <Period start="PT0S">
                <AdaptationSet contentType="video" mimeType="video/mp4" codecs="hvc1.1.6.L123.B0">
                  <Representation id="atlas" width="1280" height="720" bandwidth="3000000">
                    <SegmentList timescale="1000" presentationTimeOffset="10000">
                      <Initialization sourceURL="init.mp4"/>
                      <SegmentTimeline><S t="$firstVideoTick" d="3000" r="1"/></SegmentTimeline>
                      <SegmentURL media="v1.m4s"/><SegmentURL media="v2.m4s"/>
                    </SegmentList>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4" codecs="mp4a.40.2">
                  <Representation id="pitwall-audio-0" bandwidth="128000" audioSamplingRate="48000">
                    <SegmentList timescale="1000" presentationTimeOffset="30000">
                      <Initialization sourceURL="audio-init.mp4"/>
                      <SegmentTimeline><S t="$firstAudioTick" d="3000" r="1"/></SegmentTimeline>
                      <SegmentURL media="a1.m4s"/><SegmentURL media="a2.m4s"/>
                    </SegmentList>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val preflight = DashManifestParser().parse(uri, manifest(14_000, 34_200).byteInputStream())
        val bytes = manifest(16_000, 36_200).toByteArray()
        val mpd = DashMediaSource.Factory { ByteArrayDataSource(bytes) }.createMediaSource(
            MediaItem.Builder().setUri(uri).setMimeType(MimeTypes.APPLICATION_MPD).build())
        val received = CompletableDeferred<Timeline.Window>()
        val observed = object : WrappingMediaSource(mpd) {
            override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
                super.onChildSourceInfoRefreshed(newTimeline)
                if (!newTimeline.isEmpty) {
                    val window = newTimeline.getWindow(0, Timeline.Window())
                    if (!window.isPlaceholder) received.complete(window)
                }
            }
        }
        lateinit var player: ExoPlayer
        lateinit var lease: Media3TimelinePreflight
        instrument.runOnMainSync {
            val bandwidth = DefaultBandwidthMeter.getSingletonInstance(instrument.targetContext)
            player = ExoPlayer.Builder(instrument.targetContext).setBandwidthMeter(bandwidth).build()
            lease = Media3TimelinePreflight(observed, player.playbackLooper, bandwidth)
        }
        try {
            assertTrue(runBlocking { withTimeout(5000L) { lease.begin().await() } })
            val window = runBlocking { withTimeout(5000L) { received.await() } }
            val loaded = window.manifest as DashManifest
            assertEquals(6_200_000L, window.positionInFirstPeriodUs)
            assertEquals(2_800L, ReceiverReplayWindow.startPositionMs(preflight, 10_000L, 17_000L))
            assertEquals(800L, ReceiverReplayWindow.startPositionMs(loaded, 10_000L, 17_000L, window.positionInFirstPeriodUs))
            assertNull(ReceiverReplayWindow.startPositionMs(loaded, 10_000L, 15_000L, window.positionInFirstPeriodUs))
            assertFalse(lease.playerAttached.isCompleted)
        } finally {
            try {
                runBlocking { withTimeout(5000L) { lease.retire().await() } }
            } finally {
                instrument.runOnMainSync { player.release() }
            }
        }
    }
}
