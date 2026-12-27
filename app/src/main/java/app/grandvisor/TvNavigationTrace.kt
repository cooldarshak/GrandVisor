package app.grandvisor

import android.os.SystemClock
import android.os.Trace
import android.util.Log
import android.view.KeyEvent
import android.view.Window
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged

/** App-side timing. A focus callback can precede presentation on the TV. */
internal class TvNavigationTrace(private val pacing: TvHudPacing? = null) {
    private var sequence = 0L
    private var lastDispatchNs = 0L
    var lastFocusOwner: String? = null
        private set
    var layoutSelectedTab: String? = null
    var layoutListState: LazyListState? = null

    fun dispatch(event: KeyEvent, route: String, deliver: () -> Boolean): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || !navigationKey(event.keyCode)) return deliver()
        val queuedMs = (SystemClock.uptimeMillis() - event.eventTime).coerceAtLeast(0L)
        pacing?.input(System.nanoTime(), queuedMs)
        if (!DiagnosticLogs.recording) return deliver()
        val repeat = event.repeatCount
        if (repeat % REPEAT_SAMPLE_INTERVAL != 0) {
            // Unsampled repeats must not be attributed to the initial press.
            lastDispatchNs = 0L
            return deliver()
        }
        val id = ++sequence
        val startNs = System.nanoTime()
        lastDispatchNs = startNs
        Trace.beginSection("GrandVisor.tvKey.$route")
        return try {
            deliver().also { handled ->
                Log.i(TAG, "TV_KEY id=$id route=$route code=${event.keyCode} queuedMs=$queuedMs " +
                    "dispatchUs=${(System.nanoTime() - startNs) / 1_000} handled=$handled repeat=$repeat")
            }
        } finally {
            Trace.endSection()
        }
    }

    fun focus(owner: String) {
        lastFocusOwner = owner
        if (!DiagnosticLogs.recording) return
        val sinceKeyNs = System.nanoTime() - lastDispatchNs
        val nearbyKey = sequence.takeIf { lastDispatchNs != 0L && sinceKeyNs in 0..FOCUS_CORRELATION_NS }
        Log.i(TAG, "TV_FOCUS owner=$owner nearbyKey=${nearbyKey ?: "none"} " +
            "sinceKeyUs=${nearbyKey?.let { sinceKeyNs / 1_000 } ?: -1}")
    }

    fun observeWindow(window: Window, route: String): () -> Unit {
        val original = window.callback ?: return {}
        val observer = object : Window.Callback by original {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean =
                dispatch(event, route) { original.dispatchKeyEvent(event) }
        }
        window.callback = observer
        return { if (window.callback === observer) window.callback = original }
    }

    private fun navigationKey(code: Int): Boolean = when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_MENU,
        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> true
        else -> false
    }

    private companion object {
        const val TAG = "GrandVisorTvInput"
        const val FOCUS_CORRELATION_NS = 500_000_000L
        const val REPEAT_SAMPLE_INTERVAL = 4
    }
}

internal fun AppState.tvPanelTrace(): TvNavigationTrace? =
    tvNavigationTrace.takeIf { isTv }

internal fun Modifier.tvFocusReceipt(app: AppState, owner: String): Modifier =
    tvFocusReceipt(app.tvPanelTrace(), owner)

internal fun Modifier.tvFocusReceipt(trace: TvNavigationTrace?, owner: String): Modifier =
    if (trace == null) this else onFocusChanged { if (it.isFocused) trace.focus(owner) }
