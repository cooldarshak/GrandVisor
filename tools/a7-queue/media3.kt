package androidx.media3.exoplayer.mediacodec
import java.nio.ByteBuffer
import android.media.MediaCodec
interface MediaCodecAdapter {
 fun getOutputFormat():android.media.MediaFormat
 fun dequeueOutputBufferIndex(bufferInfo:MediaCodec.BufferInfo):Int
 fun dequeueInputBufferIndex():Int
 fun getInputBuffer(index:Int):ByteBuffer?
 fun queueInputBuffer(index:Int,offset:Int,size:Int,ptsUs:Long,flags:Int)
 fun releaseOutputBuffer(index:Int,render:Boolean)
 fun releaseOutputBuffer(index:Int,renderTimeStampNs:Long)
 fun release()
 fun flush()
}
open class ForwardingMediaCodecAdapter(val inner:MediaCodecAdapter):MediaCodecAdapter {
 override fun getOutputFormat() = inner.getOutputFormat()
 override fun dequeueOutputBufferIndex(bufferInfo:MediaCodec.BufferInfo)=inner.dequeueOutputBufferIndex(bufferInfo)
 override fun dequeueInputBufferIndex()=inner.dequeueInputBufferIndex()
 override fun getInputBuffer(index:Int)=inner.getInputBuffer(index)
 override fun queueInputBuffer(index:Int,offset:Int,size:Int,ptsUs:Long,flags:Int)=inner.queueInputBuffer(index,offset,size,ptsUs,flags)
 override fun releaseOutputBuffer(index:Int,render:Boolean)=inner.releaseOutputBuffer(index,render)
 override fun releaseOutputBuffer(index:Int,renderTimeStampNs:Long)=inner.releaseOutputBuffer(index,renderTimeStampNs)
 override fun release()=inner.release()
 override fun flush()=inner.flush()
}
