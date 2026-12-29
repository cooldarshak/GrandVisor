package android.media
class MediaCodec {
 companion object {
 const val BUFFER_FLAG_END_OF_STREAM=4
 const val BUFFER_FLAG_KEY_FRAME=1
 const val BUFFER_FLAG_CODEC_CONFIG=2
 const val BUFFER_FLAG_DECODE_ONLY=32
 const val INFO_TRY_AGAIN_LATER=-1
 const val INFO_OUTPUT_FORMAT_CHANGED=-2
 }
 class BufferInfo {
 var offset=0
 var size=0
 var presentationTimeUs=0L
 var flags=0
 fun set(off:Int,len:Int,t:Long,f:Int){offset=off;size=len;presentationTimeUs=t;flags=f}
 }
}
class MediaCodecInfo {
 class VideoCapabilities(val rate:Double) {
  class Rate(val upper:Double,val lower:Double)
  fun getSupportedFrameRatesFor(w:Int,h:Int)=Rate(rate,1.0)
  fun getAchievableFrameRatesFor(w:Int,h:Int):Rate?=Rate(rate,rate)
 }
}

class MediaFormat(val values: MutableMap<String,Any>) {
 val keys get() = values.keys
 fun getString(key: String) = values[key] as? String
 fun getInteger(key: String) = values[key] as Int
 fun getInteger(key: String, default: Int) = values[key] as? Int ?: default
 fun getByteBuffer(key: String) = values[key] as? java.nio.ByteBuffer
 fun containsFeature(key: String) = values.containsKey("feature-$key")
 fun getFeatureEnabled(key: String) = values["feature-$key"] == 1
}
