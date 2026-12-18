package app.grandvisor

/** A platform call may mutate its media list before throwing. The boundary
 * is crossed before invoking it, not only after it returns. All recovery
 * errors are attached to the original error; failed recovery is never proof
 * that the previous source is still installed. */
internal class MediaSourceInstallBoundary {
    private var attempted=false
    fun install(action:()->Unit) {
        check(!attempted)
        attempted=true
        action()
    }
    fun rollback(primary:Throwable,restore:()->Unit,stopUncertain:()->Unit):Boolean {
        if(!attempted)return true
        try{
            restore()
            return true
        }catch(error:Throwable){
            if(error!==primary)primary.addSuppressed(error)
        }
        try{stopUncertain()}catch(error:Throwable){
            if(error!==primary)primary.addSuppressed(error)
        }
        return false
    }
}
