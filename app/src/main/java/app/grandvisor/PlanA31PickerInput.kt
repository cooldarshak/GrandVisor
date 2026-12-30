package app.grandvisor

import android.os.SystemClock
import android.view.KeyEvent
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import org.json.JSONObject

/** Observe dispatch before the button handles it. Let Compose retain gesture ownership. */
internal class PlanA31PickerInput(private val onUnaccepted: (Touch) -> Unit = {}) {
    data class Touch(val downUptimeMs: Long, val upUptimeMs: Long?, val upDispatchUptimeMs: Long?,
                     val upDispatchNs: Long?, val downDispatchNs: Long)
    private data class KeyDown(val code: Int, val uptimeMs: Long, val dispatchNs: Long)
    data class RemoteKey(val code: Int, val downUptimeMs: Long, val upUptimeMs: Long,
                         val downDispatchNs: Long, val upDispatchNs: Long)
    private var touch:Touch? = null
    private var keyDown: KeyDown? = null
    private var remoteKey: RemoteKey? = null

    fun observe(modifier: Modifier): Modifier = modifier.onFocusChanged {
        if (!it.isFocused) {
            keyDown = null
            remoteKey = null
        }
    }.onPreviewKeyEvent {
        val event = it.nativeKeyEvent
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER ||
            event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0 && !event.isCanceled) {
                    keyDown = KeyDown(event.keyCode, event.downTime, System.nanoTime())
                    remoteKey = null
                }
                KeyEvent.ACTION_UP -> {
                    val down = keyDown
                    keyDown = null
                    if (down != null && !event.isCanceled && event.keyCode == down.code &&
                        event.downTime == down.uptimeMs && event.eventTime >= down.uptimeMs) {
                        val completed = RemoteKey(down.code, down.uptimeMs, event.eventTime, down.dispatchNs, System.nanoTime())
                        remoteKey = completed
                        // The click runs inside this key dispatch. Expire any
                        // unmatched release before another handler can claim it.
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            if (remoteKey === completed) remoteKey = null
                        }
                    }
                }
            }
        }
        false
    }.pointerInput(this) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            touch = null
            val downDispatchNs = System.nanoTime()
            var observedUp = false
            try {
                val up = waitForUpOrCancellation(PointerEventPass.Initial)
                if (up != null && up.id == down.id && up.uptimeMillis >= down.uptimeMillis) {
                    val completed = Touch(down.uptimeMillis,up.uptimeMillis,SystemClock.uptimeMillis(),
                        System.nanoTime(),downDispatchNs)
                    observedUp = true
                    touch = completed
                    try {
                        // The button processes Main between these passes. An
                        // unclaimed up cannot attach to a later key activation.
                        awaitPointerEvent(PointerEventPass.Final)
                    } finally {
                        if (touch === completed) {
                            touch = null
                            onUnaccepted(completed)
                        }
                    }
                }
            } finally {
                if (!observedUp) onUnaccepted(Touch(down.uptimeMillis,null,null,null,downDispatchNs))
            }
        }
    }

    fun take(nowNs:Long):Touch? {
        val observed = touch
        touch = null
        return observed?.takeIf { nowNs >= (it.upDispatchNs ?: Long.MAX_VALUE) }
    }

    fun takeRemoteKey(nowNs: Long): RemoteKey? {
        val observed = remoteKey
        remoteKey = null
        return observed?.takeIf { nowNs >= it.upDispatchNs }
    }
}

internal class PlanA31InputReceipt(private val touch:PlanA31PickerInput.Touch?,internal val handlerNs:Long,
                                   private val source:String, private val remoteKey: PlanA31PickerInput.RemoteKey? = null) {
    @Volatile private var committedNs:Long? = null
    fun frameCommitted(nowNs:Long) {
        if (nowNs >= handlerNs && committedNs == null) committedNs = nowNs
    }
    fun handlerToFrameMs(frameNs: Long): Double? =
        frameNs.takeIf { it >= handlerNs }?.let { (it - handlerNs) / 1_000_000.0 }

    fun json(disposition:String):JSONObject {
        val commit = committedNs
        val upDispatch = touch?.upDispatchNs
        return JSONObject().put("source",source).put("result",disposition)
            .put("touchDownUptimeMs",touch?.downUptimeMs ?: JSONObject.NULL)
            .put("touchUpUptimeMs",touch?.upUptimeMs ?: JSONObject.NULL)
            .put("touchDownDispatchNs",touch?.downDispatchNs ?: JSONObject.NULL)
            .put("touchDispatchScope",if (touch == null) JSONObject.NULL else "ANDROID_POINTER_OR_INJECTED")
            .put("touchUpDispatchNs",touch?.upDispatchNs ?: JSONObject.NULL)
            .put("touchUpDispatchUptimeMs",touch?.upDispatchUptimeMs ?: JSONObject.NULL)
            .put("gestureMs",touch?.upUptimeMs?.let { it-touch.downUptimeMs } ?: JSONObject.NULL)
            .put("remoteKeyCode",remoteKey?.code ?: JSONObject.NULL)
            .put("remoteKeyDownUptimeMs",remoteKey?.downUptimeMs ?: JSONObject.NULL)
            .put("remoteKeyUpUptimeMs",remoteKey?.upUptimeMs ?: JSONObject.NULL)
            .put("remoteKeyDownDispatchNs",remoteKey?.downDispatchNs ?: JSONObject.NULL)
            .put("remoteKeyUpDispatchNs",remoteKey?.upDispatchNs ?: JSONObject.NULL)
            .put("remoteKeyUpDispatchToHandlerMs",remoteKey?.let { (handlerNs-it.upDispatchNs)/1_000_000.0 } ?: JSONObject.NULL)
            .put("handlerNs",handlerNs).put("feedbackFrameCommitNs",commit ?: JSONObject.NULL)
            .put("feedbackScope",when {
                commit == null -> JSONObject.NULL
                source.startsWith("MAP_") || source=="TILE_MENU" -> "VIEWER_HWUI_FRAME_AFTER_CAMERA_INPUT"
                source.endsWith("TILE_HANDLER") -> "VIEWER_HWUI_FRAME_SUBMITTED_AFTER_TILE_REMOVAL"
                else -> "VIEWER_HWUI_FRAME_SUBMITTED_AFTER_PICKER_CLOSED"
            })
            .put("touchUpDispatchToHandlerMs",upDispatch?.let { (handlerNs-it)/1_000_000.0 } ?: JSONObject.NULL)
            .put("touchDownDispatchToHandlerMs",touch?.let { (handlerNs-it.downDispatchNs)/1_000_000.0 } ?: JSONObject.NULL)
            .put("visibleAcknowledgementNs",JSONObject.NULL)
            .put("visibleAcknowledgement", "UNVERIFIED")
            .put("handlerToFrameCommitMs",commit?.let { (it-handlerNs)/1_000_000.0 } ?: JSONObject.NULL)
            .put("touchUpDispatchToFrameCommitMs",if (commit != null && upDispatch != null)
                (commit-upDispatch)/1_000_000.0 else JSONObject.NULL)
    }
}
