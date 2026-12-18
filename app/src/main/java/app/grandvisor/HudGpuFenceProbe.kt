package app.grandvisor

import android.opengl.GLES30

/** One outstanding GPU completion fence on the HUD EGL owner, proof only.
 * Zero timeout: never stall the render worker or mislabel GPU completion as
 * SurfaceFlinger/display presentation. Unsupported ES2 reports unavailable. */
internal class HudGpuFenceProbe:AutoCloseable {
    private var fence=0L
    private var submittedAt=0L
    private var enabled=true
    private var completed=0L
    private var skipped=0L
    private var failed=0L
    private var maxCompletionNs=0L
    fun beforeSwap(){
        if(!enabled)return
        poll()
        if(!enabled)return
        if(fence!=0L){skipped++;return}
        fence=GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE,0)
        if(fence==0L){failed++;enabled=false;return}
        submittedAt=System.nanoTime()
    }
    fun poll(){
        if(fence==0L)return
        when(GLES30.glClientWaitSync(fence,0,0L)){
            GLES30.GL_ALREADY_SIGNALED,GLES30.GL_CONDITION_SATISFIED->{
                completed++;maxCompletionNs=maxOf(maxCompletionNs,System.nanoTime()-submittedAt)
                GLES30.glDeleteSync(fence);fence=0L
            }
            GLES30.GL_TIMEOUT_EXPIRED->Unit
            else->{failed++;enabled=false;GLES30.glDeleteSync(fence);fence=0L}
        }
    }
    fun take():OverlayAtlasProof{
        val result=OverlayAtlasProof(gpuFenceSupported=1,gpuFenceCompleted=completed,
            gpuFenceSkipped=skipped,gpuFenceFailed=failed,maxGpuFenceObservationNs=maxCompletionNs)
        completed=0;skipped=0;failed=0;maxCompletionNs=0
        return result
    }
    override fun close(){
        poll()
        if(fence!=0L){GLES30.glDeleteSync(fence);fence=0L}
        enabled=false
    }
}
