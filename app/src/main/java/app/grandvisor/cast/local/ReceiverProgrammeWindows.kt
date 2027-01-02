package app.grandvisor.cast.local

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.upstream.Allocator
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

@OptIn(UnstableApi::class)
internal object ReceiverProgrammeWindows {
    class PeriodAnchor(val startUs: Long)

    class Cut internal constructor(val item: MediaItem, internal val anchor: PeriodAnchor,
                                   internal val endInPeriodUs: Long, internal val canApply: () -> Boolean) {
        private val applied = CompletableDeferred<Boolean>()
        val receipt: Deferred<Boolean> get() = applied
        @Volatile var installed = false
            private set

        internal fun complete(value: Boolean) {
            installed = value
            applied.complete(value)
        }

        fun cancel() { applied.cancel() }
    }

    class Source(source: MediaSource, val startUs: Long = 0L, private val queued: Boolean = false) :
        WrappingMediaSource(ClippingMediaSource.Builder(source)
            .setStartPositionUs(startUs)
            .setEnableInitialDiscontinuity(false)
            .setEnableClippingInMediaPeriod(true)
            .build()) {
        private val periods = IdentityHashMap<MediaPeriod, PeriodAnchor>()
        private val proposedCut = AtomicReference<Cut?>()
        private var publishedStartUs = C.TIME_UNSET
        @Volatile private var activePeriod: PeriodAnchor? = null
        val activePeriodStartUs: Long get() = activePeriod?.startUs ?: C.TIME_UNSET

        override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
            publishedStartUs = if (newTimeline.isEmpty) C.TIME_UNSET
            else newTimeline.getWindow(0, Timeline.Window()).let { if (it.isPlaceholder) C.TIME_UNSET else it.positionInFirstPeriodUs }
            // The queued period enters at its clip boundary, even when the
            // underlying live manifest advertises a later default position.
            refreshSourceInfo(if (!queued) newTimeline else object : ForwardingTimeline(newTimeline) {
                override fun getWindow(windowIndex: Int, window: Timeline.Window,
                                       defaultPositionProjectionUs: Long): Timeline.Window =
                    super.getWindow(windowIndex, window, 0L).apply { defaultPositionUs = 0L }
            })
        }

        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod {
            val start = periods.values.firstOrNull()?.startUs ?: publishedStartUs
            val period = super.createPeriod(id, allocator, startPositionUs)
            periods[period] = PeriodAnchor(start)
            activePeriod = periods.values.singleOrNull()
            return period
        }

        override fun releasePeriod(mediaPeriod: MediaPeriod) {
            periods.remove(mediaPeriod)
            activePeriod = periods.values.singleOrNull()
            super.releasePeriod(mediaPeriod)
        }

        /** An open Media3 clipping period keeps its first anchor even after
         * a refreshed live window advertises a later available start. */
        fun prepareEndCut(item: MediaItem, endInPeriodUs: Long, canApply: () -> Boolean = { true }): Cut? {
            val anchor = activePeriod ?: return null
            if (anchor.startUs < 0L || endInPeriodUs <= anchor.startUs) return null
            val clipped = itemClip(item, Math.addExact(startUs, endInPeriodUs - anchor.startUs))
            val cut = Cut(clipped, anchor, endInPeriodUs, canApply)
            return cut.takeIf { proposedCut.compareAndSet(null, it) }
        }

        /** Only for a cut that has never been passed to replaceMediaItem. */
        fun discardUnpostedEndCut(cut: Cut) {
            if (proposedCut.compareAndSet(cut, null)) cut.cancel()
        }

        /** replaceMediaItem queues this call on the playback looper. The
         * original period must still own the cut when Media3 applies it. */
        override fun updateMediaItem(mediaItem: MediaItem) {
            // Metadata updates can already be queued ahead of replaceMediaItem.
            // Only the exact item that owns this handoff can consume the cut.
            val cut = proposedCut.get()
            if (cut == null || cut.item !== mediaItem) {
                super.updateMediaItem(mediaItem)
                return
            }
            if (!proposedCut.compareAndSet(cut, null)) return
            if (cut.receipt.isCancelled || activePeriod !== cut.anchor || publishedStartUs == C.TIME_UNSET ||
                publishedStartUs >= cut.endInPeriodUs || !cut.canApply()) {
                cut.complete(false)
                return
            }
            try {
                super.updateMediaItem(mediaItem)
                cut.complete(true)
            } catch (failure: RuntimeException) {
                cut.complete(false)
                throw failure
            }
        }

        override fun releaseSourceInternal() {
            proposedCut.getAndSet(null)?.complete(false)
            periods.clear()
            activePeriod = null
            publishedStartUs = C.TIME_UNSET
            super.releaseSourceInternal()
        }

        fun itemClip(item: MediaItem, endUs: Long = C.TIME_END_OF_SOURCE): MediaItem =
            item.buildUpon().setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionUs(startUs).setEndPositionUs(endUs).build()).build()
    }
}
