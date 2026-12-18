package app.grandvisor

import android.os.SystemClock
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner

/** One-shot catalogue acknowledgement. Retired at completion or timeout.
 * A frame callback indicates UI progress only, never physical presentation. */
internal object PlanA31Terminal {
    private var target by mutableStateOf<CatalogueReturn?>(null)

    fun begin(run:Long, owner:Any):CatalogueReturn {
        target?.retire()
        return CatalogueReturn(run,owner).also { target=it }
    }

    fun end(ticket:CatalogueReturn) {
        if (target === ticket) target=null
        ticket.retire()
    }

    @Composable fun Observe(app:AppState) {
        val ticket=target ?: return
        val view=LocalView.current
        val visible=app.tiles.isEmpty() && !app.inPip
        LaunchedEffect(ticket,app,view,visible) {
            if (!visible) return@LaunchedEffect
            // The first frame after leaving the viewer can precede ON_RESUME.
            // end() retires the ticket when awaitMs() reaches its deadline.
            while (target === ticket) {
                withFrameNanos { }
                val resumed=view.findViewTreeLifecycleOwner()?.lifecycle?.currentState == Lifecycle.State.RESUMED
                if (target !== ticket || ticket.acknowledge(app,resumed,
                    view.isAttachedToWindow && view.isShown && app.tiles.isEmpty() && !app.inPip,
                    SystemClock.elapsedRealtime())) break
            }
        }
    }
}
