package app.grandvisor.cast.local

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ForwardingTimeline
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.WrappingMediaSource

@OptIn(UnstableApi::class)
internal object ReceiverProgrammeWindows {
    fun clipped(source: MediaSource, startUs: Long = 0L): ClippingMediaSource =
        ClippingMediaSource.Builder(source)
            .setStartPositionUs(startUs)
            .setEnableInitialDiscontinuity(false)
            .setEnableClippingInMediaPeriod(true)
            .build()

    fun itemClip(item: MediaItem, startUs: Long, endUs: Long = C.TIME_END_OF_SOURCE): MediaItem =
        item.buildUpon().setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
            .setStartPositionUs(startUs).setEndPositionUs(endUs).build()).build()

    /** Media3 starts the next playlist window at its default position. The
     * clipped start is the agreed cut even when live-edge projection moves. */
    fun queued(source: MediaSource, startUs: Long): MediaSource = object : WrappingMediaSource(clipped(source, startUs)) {
        override fun onChildSourceInfoRefreshed(newTimeline: Timeline) {
            refreshSourceInfo(object : ForwardingTimeline(newTimeline) {
                override fun getWindow(windowIndex: Int, window: Timeline.Window,
                                       defaultPositionProjectionUs: Long): Timeline.Window =
                    super.getWindow(windowIndex, window, 0L).apply { defaultPositionUs = 0L }
            })
        }
    }
}
