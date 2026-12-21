package app.grandvisor.tiled

/** Correlates the actual Media3 first-render callback with the last received
 * source byte and the final exact Rust parent proof, for one generation.
 * A DataSource read or a codec-ready callback alone is not presentation.
 * All times use Android elapsedRealtime milliseconds at their source. */
internal class ProgressiveFirstFrameEvidence(
    private val publish:(Long,Long,Long,Boolean)->Unit
){
    private var earlyRead=-1L
    private var parentReceived=-1L
    private var rendered=-1L
    private var validated=false
    private var emitted=false
    @Synchronized fun read(at:Long){if(earlyRead<0 && at>=0)earlyRead=at;emit()}
    @Synchronized fun received(at:Long){if(parentReceived<0 && at>=0)parentReceived=at;emit()}
    @Synchronized fun rendered(at:Long){if(rendered<0 && at>=0)rendered=at;emit()}
    @Synchronized fun validated(){validated=true;emit()}
    private fun emit(){
        if(emitted || earlyRead<0 || rendered<0)return
        // A stale render event from before the read is neither an early
        // nor a late render of this resource. Do not promote it to a
        // measured late callback just because the parent later validated.
        if (rendered < earlyRead) { rendered = -1L; return }
        if (!validated || parentReceived < 0) return
        emitted=true
        publish(earlyRead,parentReceived,rendered,rendered<parentReceived)
    }
}


/** Codec first-frame and exact observed EGL timestamps remain distinct.
 * Both require the same group's read, upstream receipt and validated parent. */
internal class ProgressiveGroupFrameEvidence(
    codec: (Long,Long,Long,Boolean)->Unit,
    egl: (Long,Long,Long,Boolean)->Unit,
) {
    private val codecFrame = ProgressiveFirstFrameEvidence(codec)
    private val eglFrame = ProgressiveFirstFrameEvidence(egl)
    fun read(at:Long) { codecFrame.read(at); eglFrame.read(at) }
    fun received(at:Long) { codecFrame.received(at); eglFrame.received(at) }
    fun validated() { codecFrame.validated(); eglFrame.validated() }
    fun codecRendered(at:Long) = codecFrame.rendered(at)
    fun eglObserved(at:Long) = eglFrame.rendered(at)
}
