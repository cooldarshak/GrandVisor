package app.grandvisor

import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.source.CompositeSequenceableLoader
import androidx.media3.exoplayer.source.SequenceableLoader
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SampleQueue
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.FixedTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import app.grandvisor.tiled.HevcArchiveVodSession
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/**
 * Real pinned Media3 classes, actual SampleQueue allocator ownership and the
 * production LoadControl wrapper. The caller drives the decision boundary
 * and synthetic timestamps; this is NOT a real ExoPlayer scheduler/network
 * trace, decoded playback, physical PSS test or candidate promotion.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ArchiveMeasuredLoadControlMedia3Test {
    private class Route(guard: Boolean, wrapped: Boolean = true) : AutoCloseable {
        val backing = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
        val ledger = Media3SourceAllocationLedger()
        val policy = ArchiveForwardBufferPolicy(guardInFlightService = guard)
        private val delegate = DefaultLoadControl.Builder().setAllocator(backing)
            .setBufferDurationsMs(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
                DefaultLoadControl.DEFAULT_MAX_BUFFER_MS, 1000, 2000).build()
        val control: LoadControl = if (wrapped)
            ArchiveMeasuredLoadControl(delegate, policy) { backing.totalBytesAllocated.toLong() }
            else delegate
        private val id = PlayerId("m66-test")
        private val timeline = SinglePeriodTimeline(600_000_000L, true, false, false,
            null, MediaItem.Builder().setUri(HevcArchiveVodSession.MANIFEST_URI).build())
        private val period = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))
        private val videoFormat = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265)
            .setWidth(1920).setHeight(1080).build()
        private val audioFormat = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC)
            .setSampleRate(48000).setChannelCount(2).build()
        private val videoGroup = TrackGroup("video", videoFormat)
        private val audioGroup = TrackGroup("audio", audioFormat)
        private val production = ArchiveForwardBufferPolicy.ProductionWindow()
        private val video: SampleQueue
        private val audio: SampleQueue
        private val block = ByteArray(C.DEFAULT_BUFFER_SEGMENT_SIZE)
        init {
            control.onPrepared(id)
            control.onTracksSelected(parameters(0), TrackGroupArray(videoGroup, audioGroup),
                arrayOf(FixedTrackSelection(videoGroup, 0), FixedTrackSelection(audioGroup, 0)))
            // Both real source queues borrow the same player allocator but
            // must retire their independent source-owned blocks.
            video = SampleQueue.createWithoutDrm(ledger.allocator(control.getAllocator(id),
                Media3SourceAllocationLedger.Kind.ARCHIVE_VIDEO))
            audio = SampleQueue.createWithoutDrm(ledger.allocator(control.getAllocator(id),
                Media3SourceAllocationLedger.Kind.PROGRAMME_AUDIO_SOURCE))
            video.format(videoFormat)
            audio.format(audioFormat)
            policy.bindProduction(production)
            policy.select(true, 1, -1)
        }
        private fun parameters(bufferedUs: Long, speed: Float = 1f,
            play: Boolean = true, rebuffer: Boolean = false,
            lastRebufferMs: Long = C.TIME_UNSET, liveOffset: Long = C.TIME_UNSET) =
            LoadControl.Parameters(id, timeline, period, 0L, bufferedUs, speed, play,
                rebuffer, liveOffset, lastRebufferMs)

        private fun append(queue: SampleQueue, atUs: Long) {
            queue.sampleData(ParsableByteArray(block), block.size)
            queue.sampleMetadata(atUs, C.BUFFER_FLAG_KEY_FRAME, block.size, 0, null)
        }
        fun queueFiveGroups() {
            repeat(5) { i ->
                val atUs = (i + 1L) * 6_000_000
                append(video, atUs)
                append(audio, atUs)
            }
        }
        fun bufferedUs(): Long = minOf(video.largestQueuedTimestampUs, audio.largestQueuedTimestampUs)
            .coerceAtLeast(0L)
        fun continueLoading(speed: Float = 1f, play: Boolean = true,
            rebuffer: Boolean = false, lastRebufferMs: Long = C.TIME_UNSET,
            liveOffset: Long = C.TIME_UNSET): Boolean = control.shouldContinueLoading(
            parameters(bufferedUs(), speed, play, rebuffer, lastRebufferMs, liveOffset))
        fun start(bufferedUs: Long, speed: Float, rebuffer: Boolean): Boolean =
            control.shouldStartPlayback(parameters(bufferedUs, speed, rebuffer = rebuffer))
        fun qualify() {
            val now = SystemClock.elapsedRealtime()
            repeat(6) { i ->
                production.record(500, 6000, now)
                val v = 10L + i
                val a = 20L + i
                policy.startChild(v, 0, startedMs = now)
                policy.startChild(a, 1, startedMs = now)
                policy.complete(v, 500, 6000, now)
                policy.complete(a, 500, 6000, now)
            }
        }
        fun resetForSeek() {
            policy.reset()
            video.reset()
            audio.reset()
        }
        override fun close() {
            try {
                video.release()
                audio.release()
                assertTrue(ledger.isEmpty())
                assertEquals(0, backing.totalBytesAllocated)
            } finally {
                control.onReleased(id)
                backing.trim()
            }
        }
    }

    @Test fun cameraHoldStopsOnlyDistantWorkAndReleasesBeforeClaimOrExpiry() {
        Route(guard = false).use { route ->
            route.queueFiveGroups()
            val now = SystemClock.elapsedRealtime()
            assertTrue(route.continueLoading())
            val allocated = route.backing.totalBytesAllocated
            route.policy.beginCameraEdit(now)
            assertFalse(route.continueLoading())
            assertTrue(route.continueLoading(play = false))
            assertTrue(route.continueLoading(rebuffer = true))
            assertTrue(route.continueLoading(lastRebufferMs = now))
            assertTrue(route.continueLoading(liveOffset = 1_000))
            assertTrue(route.continueLoading(speed = 2f))
            assertEquals(allocated, route.backing.totalBytesAllocated)
            route.policy.startChild(14L,1,startedMs = now)
            assertTrue(route.continueLoading())
            route.policy.cancel(14L)
            assertFalse(route.continueLoading())
            route.policy.endCameraEdit()
            assertTrue(route.continueLoading())
            route.policy.beginCameraEdit(now)
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_500L))
            assertTrue(route.continueLoading())
        }
    }

    @Test fun build27ProtectsAudioDuringTrace15AndNeverHoldsAStaleClock() {
        val policy = ArchiveForwardBufferPolicy()
        val scheduler = ArchiveForwardBufferPolicy.SchedulerWindow()
        val epoch = scheduler.begin()
        policy.bindProduction(ArchiveForwardBufferPolicy.ProductionWindow(),scheduler)
        policy.select(true,1,-1)
        val at = 963867680L
        policy.beginCameraEdit(at - 2364L)
        assertFalse(policy.deferDistantLoad(at,16_630_637L,1f))
        scheduler.observe(epoch,at,3,0)
        assertTrue(policy.deferDistantLoad(at,16_630_637L,1f))
        assertFalse(policy.deferDistantLoad(at,7_478_426L,1f))
        assertFalse(policy.deferDistantLoad(at,16_630_637L,1.5f))
        assertFalse(policy.deferDistantLoad(at + 136L,16_630_637L,1f))
        policy.beginCameraEdit(at)
        scheduler.observe(epoch,at,3,2)
        assertFalse(policy.deferDistantLoad(at,16_630_637L,1f))
        scheduler.observe(epoch,at,3,0)
        policy.reset()
        assertFalse(policy.deferDistantLoad(at,16_630_637L,1f))
    }

    @Test fun distantPressureCannotReopenTheSameColdLoadOrHoldAudioAndSeeks() {
        Route(guard=false).use { route ->
            val scheduler=ArchiveForwardBufferPolicy.SchedulerWindow()
            val epoch=scheduler.begin()
            val production=ArchiveForwardBufferPolicy.ProductionWindow()
            route.policy.bindProduction(production,scheduler)
            route.policy.select(true,1,-1)
            route.queueFiveGroups()
            val now=SystemClock.elapsedRealtime()
            val bytes=route.backing.totalBytesAllocated
            production.noteDistantPressure(now)
            assertTrue(route.continueLoading()) // no independent scheduler confirmation
            scheduler.observe(epoch,now,3,0)
            assertFalse(route.continueLoading())
            assertTrue(route.continueLoading(play=false))
            assertTrue(route.continueLoading(rebuffer=true))
            assertTrue(route.continueLoading(lastRebufferMs=now))
            assertTrue(route.continueLoading(speed=2f))
            assertTrue(route.continueLoading(liveOffset=1L))
            assertFalse(route.policy.deferDistantLoad(now,19_999_999L,1f))
            scheduler.observe(epoch,now,3,2)
            assertTrue(route.continueLoading())
            scheduler.observe(epoch,now,3,0)
            route.policy.startChild(19L,1,startedMs=now)
            assertTrue(route.continueLoading())
            route.policy.cancel(19L)
            assertFalse(route.continueLoading())
            ShadowSystemClock.advanceBy(Duration.ofMillis(2_000))
            assertTrue(route.continueLoading()) // no new signal, never poll-renewed
            assertEquals(bytes,route.backing.totalBytesAllocated)
            val later=SystemClock.elapsedRealtime()
            scheduler.observe(epoch,later,3,0)
            production.noteDistantPressure(later)
            assertFalse(route.continueLoading())
            route.policy.reset()
            assertTrue(route.continueLoading())
            production.noteDistantPressure(later)
            route.policy.retargetProduction(ArchiveForwardBufferPolicy.ProductionWindow())
            assertTrue(route.continueLoading())
        }
    }

    @Test fun realDelegateAndSampleQueuesPreserveFallbackAndRetireAcrossSeek() {
        Route(guard = true).use { candidate ->
            Route(guard = false, wrapped = false).use { reference ->
                for (route in listOf(candidate, reference)) {
                    route.queueFiveGroups()
                    assertEquals(30_000_000L, route.bufferedUs())
                    assertEquals(10 * C.DEFAULT_BUFFER_SEGMENT_SIZE, route.backing.totalBytesAllocated)
                }
                // Unknown qualification returns the actual delegate decision.
                assertTrue(reference.continueLoading())
                assertEquals(reference.continueLoading(), candidate.continueLoading())
                candidate.qualify()
                // This is the existing qualified optional hold, not a new
                // cap: no allocation is evicted by this load decision.
                val bytes = candidate.backing.totalBytesAllocated
                assertFalse(candidate.continueLoading(play = false))
                assertEquals(bytes, candidate.backing.totalBytesAllocated)
                // In-flight overrun invalidates the isolated guard. Real
                // delegate must resume, at either supported playback speed.
                candidate.policy.startChild(99L, 0, startedMs = SystemClock.elapsedRealtime())
                ShadowSystemClock.advanceBy(Duration.ofMillis(501))
                assertTrue(candidate.continueLoading(speed = 1.5f))
                assertNull(candidate.policy.target(SystemClock.elapsedRealtime(), 1.5f))
                assertEquals(bytes, candidate.backing.totalBytesAllocated)
                candidate.resetForSeek()
                reference.resetForSeek()
                assertEquals(0, candidate.backing.totalBytesAllocated)
                assertTrue(candidate.ledger.isEmpty())
                assertEquals(reference.continueLoading(), candidate.continueLoading())
                for (speed in listOf(1f, 1.5f)) {
                    for (rebuffer in listOf(false, true)) {
                        for (duration in listOf(0L, 1_000_000L, 3_000_000L)) {
                            assertEquals(reference.start(duration, speed, rebuffer),
                                candidate.start(duration, speed, rebuffer))
                        }
                    }
                }
            }
        }
    }

    private class ControlledLane(
        private val track: Int, private val policy: ArchiveForwardBufferPolicy,
        private val ledger: Media3SourceAllocationLedger,
        private val backing: DefaultAllocator, private val bytesPerGroup: Int,
        private val child: Int, private val durationUs: Long,
    ) : SequenceableLoader, AutoCloseable {
        private var frontier = 0L
        private var pending = false
        private var task = child * 1000L
        private val queue = SampleQueue.createWithoutDrm(ledger.allocator(backing, when (track) {
            C.TRACK_TYPE_VIDEO -> Media3SourceAllocationLedger.Kind.ARCHIVE_VIDEO
            C.TRACK_TYPE_AUDIO -> Media3SourceAllocationLedger.Kind.PROGRAMME_AUDIO_SOURCE
            else -> Media3SourceAllocationLedger.Kind.CAPTION_SOURCE
        })).apply {
            format(Format.Builder().setSampleMimeType(when (track) {
                C.TRACK_TYPE_VIDEO -> MimeTypes.VIDEO_H265
                C.TRACK_TYPE_AUDIO -> MimeTypes.AUDIO_AAC
                else -> MimeTypes.TEXT_VTT
            }).build())
        }
        override fun getBufferedPositionUs() = frontier
        override fun getNextLoadPositionUs() = frontier
        override fun isLoading() = pending
        override fun reevaluateBuffer(positionUs: Long) = Unit
        override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
            if (pending) return false
            pending = true
            policy.startChild(++task, child, startedMs = SystemClock.elapsedRealtime(),
                requestedBytes = bytesPerGroup.toLong())
            // Real composite scheduler does not move a frontier until completion.
            return false
        }
        fun complete(serviceMs: Long) {
            check(pending)
            val data = ByteArray(bytesPerGroup)
            queue.sampleData(ParsableByteArray(data), data.size)
            frontier += durationUs
            queue.sampleMetadata(frontier, C.BUFFER_FLAG_KEY_FRAME, data.size, 0, null)
            policy.complete(task, serviceMs, durationUs / 1000, SystemClock.elapsedRealtime(), data.size.toLong())
            pending = false
        }
        override fun close() { if (pending) policy.cancel(task); queue.release(); pending = false }
    }

    @Test fun actualCompositeLoaderTracksIndependentPendingAndCaptionLag() {
        val block = C.DEFAULT_BUFFER_SEGMENT_SIZE
        val backing = DefaultAllocator(true, block)
        val ledger = Media3SourceAllocationLedger()
        val policy = ArchiveForwardBufferPolicy(guardInFlightService = true)
        val production = ArchiveForwardBufferPolicy.ProductionWindow()
        val scheduler = ArchiveForwardBufferPolicy.SchedulerWindow()
        policy.bindProduction(production,scheduler)
        policy.select(true, 1, 2)
        ControlledLane(C.TRACK_TYPE_VIDEO, policy, ledger, backing, 2*block, 0, 6_000_000L).use { v ->
            ControlledLane(C.TRACK_TYPE_AUDIO, policy, ledger, backing, block, 1, 6_000_000L).use { a ->
                ControlledLane(C.TRACK_TYPE_TEXT, policy, ledger, backing, block, 2, 6_000_000L).use { t ->
                    val loader = ArchiveSchedulerFactory(scheduler).create(listOf(v,a,t),
                        listOf(listOf(C.TRACK_TYPE_VIDEO),listOf(C.TRACK_TYPE_AUDIO),listOf(C.TRACK_TYPE_TEXT)))
                    val loading = LoadingInfo.Builder().setPlaybackPositionUs(0).setPlaybackSpeed(1.5f).build()
                    repeat(6) {
                        loader.continueLoading(loading)
                        assertTrue(v.isLoading() && a.isLoading() && t.isLoading())
                        ShadowSystemClock.advanceBy(Duration.ofMillis(500))
                        v.complete(500); a.complete(500)
                        // Media3 aggregate A/V coverage excludes lagging text;
                        // selected caption qualification is independently required.
                        assertEquals((it + 1L)*6_000_000L, loader.bufferedPositionUs)
                        assertEquals(it*6_000_000L, t.getBufferedPositionUs())
                        t.complete(500)
                        production.record(500,6000,SystemClock.elapsedRealtime())
                    }
                    // Actual scheduler state is refreshed after the last
                    // independent caption completion, not inferred from A/V.
                    assertNull(policy.target(SystemClock.elapsedRealtime(),1.5f))
                    assertFalse(loader.isLoading)
                    assertNotNull(policy.target(SystemClock.elapsedRealtime(),1.5f))
                    val idle = policy.transferForecast(SystemClock.elapsedRealtime())!!
                    assertEquals(0L,idle.pending)
                    assertEquals(4L*block,idle.next)
                    loader.continueLoading(loading)
                    val pending = policy.transferForecast(SystemClock.elapsedRealtime())!!
                    assertEquals(4L*block,pending.pending)
                    assertEquals(4L*block,pending.declaredPending)
                    assertEquals(0L,pending.next)
                    val active = backing.totalBytesAllocated
                    ShadowSystemClock.advanceBy(Duration.ofMillis(501))
                    assertTrue(loader.isLoading)
                    assertNull(policy.target(SystemClock.elapsedRealtime(),1.5f))
                    assertNull(policy.transferForecast(SystemClock.elapsedRealtime()))
                    assertEquals(active,backing.totalBytesAllocated)
                }
            }
        }
        assertTrue(ledger.isEmpty())
        assertEquals(0,backing.totalBytesAllocated)
    }

    @Test fun realDelegateBypassesOptionalHoldOnRebufferLiveAndSelectionReset() {
        Route(guard = true).use { route ->
            route.queueFiveGroups()
            route.qualify()
            assertFalse(route.continueLoading())
            assertTrue(route.continueLoading(rebuffer = true))
            assertTrue(route.continueLoading(lastRebufferMs = SystemClock.elapsedRealtime()))
            assertTrue(route.continueLoading(liveOffset = 5_000_000L))
            route.policy.select(true, 2, -1)
            assertTrue(route.continueLoading())
            assertEquals(10 * C.DEFAULT_BUFFER_SEGMENT_SIZE, route.backing.totalBytesAllocated)
        }
    }
}
