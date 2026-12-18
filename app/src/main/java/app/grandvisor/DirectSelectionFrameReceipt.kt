package app.grandvisor

/** Media3's first-frame callback on the exact direct SurfaceHolder generation.
 * It is not proof of moving pixels or physical scanout. The callback time and
 * renderer's elapsed-realtime value deliberately retain their separate clocks. */
internal data class DirectSelectionFrameReceipt(
    val sourceLabel:String,
    val ownerId:Long,
    val frameSerial:Long,
    val surfaceGeneration:Long,
    val seekSerial:Int,
    val renderedElapsedMs:Long,
    val callbackNs:Long,
    val prepareDispatchNs:Long?=null,
    val prepareReturnNs:Long?=null,
) {
    fun matches(tapElapsedMs:Long,tapNs:Long,label:String,generation:Long,seek:Int):Boolean =
        sourceLabel==label && frameSerial>0L && ownerId>0L &&
            surfaceGeneration==generation && seekSerial==seek &&
            renderedElapsedMs>=tapElapsedMs && callbackNs>=tapNs
}
