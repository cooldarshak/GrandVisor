package app.grandvisor

import android.media.MediaCodec
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter

/** Input PTS high-water and decoded PTS on the same codec clock. The
 * extractor cache and surface queue are deliberately outside this interval. */
@UnstableApi
internal class DecoderQueueWindow(private val seekTrace: SeekTextureTrace? = null) {
    private var first=-1L
    private var decoded=-1L
    private var accepted=-1L

    @Synchronized fun sample(input:Boolean,pts:Long) {
        if (pts<0L) return
        if (input) accepted=maxOf(accepted,pts)
        else {
            if (first<0L) first=pts
            decoded=pts
        }
    }

    @Synchronized fun progressUs(): Long = if (first < 0L) -1L else decoded - first

    @Synchronized fun snapshot():LongArray? = if (first<0L || accepted<0L) null
        else longArrayOf(first,decoded,accepted)

    @Synchronized private fun reset() {
        first=-1L
        decoded=-1L
        accepted=-1L
    }

    fun wrap(factory:MediaCodecAdapter.Factory)=MediaCodecAdapter.Factory { configuration ->
        val adapter=factory.createAdapter(configuration)
        reset()
        object:MediaCodecAdapter by adapter {
            override fun queueInputBuffer(index:Int,offset:Int,size:Int,presentationTimeUs:Long,flags:Int) {
                adapter.queueInputBuffer(index,offset,size,presentationTimeUs,flags)
                if (size>0 && flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) sample(true,presentationTimeUs)
            }
            override fun dequeueOutputBufferIndex(info:MediaCodec.BufferInfo):Int {
                val index=adapter.dequeueOutputBufferIndex(info)
                if (index>=0 && info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0)
                    sample(false,info.presentationTimeUs)
                return index
            }
            override fun releaseOutputBuffer(index: Int, renderTimeStampNs: Long) {
                // Frame metadata precedes the codec call. The adapter receives
                // the final timestamp after any release-time adjustment.
                seekTrace?.immediateRelease(renderTimeStampNs)
                adapter.releaseOutputBuffer(index, renderTimeStampNs)
            }
            override fun releaseOutputBuffer(index: Int, render: Boolean) {
                if (render && seekTrace != null) {
                    val stamp = System.nanoTime()
                    seekTrace.immediateRelease(stamp)
                    adapter.releaseOutputBuffer(index, stamp)
                } else adapter.releaseOutputBuffer(index, render)
            }
            override fun flush() {
                adapter.flush()
                reset()
            }
        }
    }
}
