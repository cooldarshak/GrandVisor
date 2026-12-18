package app.grandvisor
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.Surface
import androidx.annotation.Keep
import java.util.concurrent.atomic.AtomicBoolean

/** Proof-only native library; one clear overlay EGL owner globally. */
@Keep
internal class HudSwappy private constructor():AutoCloseable {
    private val owner=android.os.Process.myTid()
    private var closed=false
    fun swap():Boolean {check(!closed && android.os.Process.myTid()==owner);return nativeSwap()}
    override fun close() {
        if(closed)return
        check(android.os.Process.myTid()==owner)
        closed=true
        // Never admit a replacement over an unverified native owner.
        check(nativeClose()) { "Unverified HUD Swappy retirement" }
        admitted.set(false)
    }
    @Keep
    companion object {
        private val admitted=AtomicBoolean()
        private val library=lazy { runCatching { System.loadLibrary("pitwall_hud_swappy");true }.getOrDefault(false) }
        @get:Keep internal val packaged:Boolean get()=library.value
        fun activity(context:Context):Activity? {
            var current=context
            repeat(16) {
                if(current is Activity)return current as Activity
                current=(current as? ContextWrapper)?.baseContext?:return null
            }
            return null
        }
        fun open(activity:Activity,surface:Surface):HudSwappy? {
            if(activity.isFinishing || activity.isDestroyed || !surface.isValid ||
                !library.value || !admitted.compareAndSet(false,true))return null
            var success=false
            try {
                success=nativeOpen(activity,surface)
                return if(success)HudSwappy() else null
            } catch(error:LinkageError) {return null}
            catch(error:RuntimeException) {
                // Native open must either unwind entirely or retain admission.
                // An unexpected Java exception is not evidence of clean retirement.
                success=true
                throw error
            }
            finally { if(!success)admitted.set(false) }
        }
        @JvmStatic private external fun nativeOpen(activity:Activity,surface:Surface):Boolean
        @JvmStatic private external fun nativeSwap():Boolean
        @JvmStatic private external fun nativeClose():Boolean
    }
}
