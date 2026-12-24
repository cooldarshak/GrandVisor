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

@OptIn(UnstableApi::class)
internal object ReceiverProgrammeWindows {
    class Source(source: MediaSource, val startUs: Long = 0L, private val queued: Boolean = false) :
        WrappingMediaSource(ClippingMediaSource.Builder(source)
            .setStartPositionUs(startUs)
            .setEnableInitialDiscontinuity(false)
            .setEnableClippingInMediaPeriod(true)
            .build()) {
        private val periodStarts = IdentityHashMap<MediaPeriod, Long>()
        private var publishedStartUs = C.TIME_UNSET
        @Volatile var activePeriodStartUs = C.TIME_UNSET
            private set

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
            val anchor = periodStarts.values.firstOrNull() ?: publishedStartUs
            val period = super.createPeriod(id, allocator, startPositionUs)
            periodStarts[period] = anchor
            activePeriodStartUs = periodStarts.values.singleOrNull() ?: C.TIME_UNSET
            return period
        }

        override fun releasePeriod(mediaPeriod: MediaPeriod) {
            periodStarts.remove(mediaPeriod)
            activePeriodStartUs = periodStarts.values.singleOrNull() ?: C.TIME_UNSET
            super.releasePeriod(mediaPeriod)
        }

        /** An open Media3 clipping period keeps its first anchor even after
         * a refreshed live window advertises a later available start. */
        fun itemEndingAt(item: MediaItem, endInPeriodUs: Long): MediaItem? {
            val anchor = activePeriodStartUs
            if (anchor < 0L || endInPeriodUs <= anchor) return null
            return itemClip(item, Math.addExact(startUs, endInPeriodUs - anchor))
        }

        fun itemClip(item: MediaItem, endUs: Long = C.TIME_END_OF_SOURCE): MediaItem =
            item.buildUpon().setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
                .setStartPositionUs(startUs).setEndPositionUs(endUs).build()).build()
    }
}
