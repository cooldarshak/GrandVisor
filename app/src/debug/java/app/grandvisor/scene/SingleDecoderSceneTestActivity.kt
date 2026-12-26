package app.grandvisor.scene

import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity

/** Empty, offline host for testing the real texture renderer without login or F1 requests. */
class SingleDecoderSceneTestActivity : ComponentActivity() {
    private val destroyed=java.util.concurrent.CountDownLatch(1)
    // Called by instrumentation off-main after finish; the next fixture must
    // not race the previous Activity's window and graphics teardown.
    internal fun awaitDestroyed():Boolean=destroyed.await(10,java.util.concurrent.TimeUnit.SECONDS)
    override fun onDestroy(){
        try{super.onDestroy()}finally{destroyed.countDown()}
    }
    lateinit var root: FrameLayout
        private set
    internal var viewerRemoteKey: ((KeyEvent) -> Boolean)? = null

    @Suppress("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        viewerRemoteKey?.invoke(event) == true || super.dispatchKeyEvent(event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        root = FrameLayout(this)
        setContentView(root)
    }
}
