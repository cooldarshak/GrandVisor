package app.grandvisor

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.source.CompositeSequenceableLoaderFactory
import androidx.media3.exoplayer.source.DefaultCompositeSequenceableLoaderFactory
import androidx.media3.exoplayer.source.SequenceableLoader

/** Observe the actual selected child loaders at the pinned Media3 composite
 * scheduler boundary. Delegate every loading and queue operation exactly once;
 * this does not replace the scheduler or impose a mandatory byte/time limit.
 * A child can start before its app-looper load event arrives, so mismatched
 * loader and callback inventory is unknown and fails open. */
@OptIn(UnstableApi::class)
internal class ArchiveSchedulerFactory(
    private val window: ArchiveForwardBufferPolicy.SchedulerWindow,
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
) : CompositeSequenceableLoaderFactory {
    private val delegate = DefaultCompositeSequenceableLoaderFactory()

    override fun empty(): SequenceableLoader {
        window.begin()
        return delegate.empty()
    }

    @Suppress("DEPRECATION")
    override fun createCompositeSequenceableLoader(vararg loaders: SequenceableLoader): SequenceableLoader {
        window.begin() // Unknown track types cannot qualify the experiment.
        return delegate.createCompositeSequenceableLoader(*loaders)
    }

    override fun create(loaders: List<SequenceableLoader>, loaderTrackTypes: List<List<Int>>): SequenceableLoader {
        val actual = delegate.create(loaders,loaderTrackTypes)
        val epoch = window.begin()
        if (loaders.size != loaderTrackTypes.size || loaders.size !in 2..3) return actual
        val bits = IntArray(loaders.size)
        var present = 0
        for (i in loaders.indices) {
            val bit = when (loaderTrackTypes[i].singleOrNull()) {
                C.TRACK_TYPE_VIDEO -> 1
                C.TRACK_TYPE_AUDIO -> 2
                C.TRACK_TYPE_TEXT -> 4
                else -> return actual
            }
            if (present and bit != 0) return actual
            bits[i] = bit
            present = present or bit
        }
        fun observe() {
            // Observing additional public loader state must never change the
            // outcome of a real Media3 scheduler or loading call.
            val now = clock()
            try {
                var loading = 0
                for (i in loaders.indices) if (loaders[i].isLoading) loading = loading or bits[i]
                window.observe(epoch,now,present,loading)
            } catch (_: RuntimeException) { window.observe(epoch,now,0,0) }
        }
        return object : SequenceableLoader {
            override fun getBufferedPositionUs(): Long = actual.bufferedPositionUs.also { observe() }
            override fun getNextLoadPositionUs(): Long = actual.nextLoadPositionUs
            override fun isLoading(): Boolean = actual.isLoading.also { observe() }
            override fun reevaluateBuffer(positionUs: Long) {
                actual.reevaluateBuffer(positionUs)
                observe()
            }
            override fun continueLoading(loadingInfo: LoadingInfo): Boolean {
                observe() // before any selected child can be enqueued
                return actual.continueLoading(loadingInfo).also { observe() }
            }
        }
    }
}
