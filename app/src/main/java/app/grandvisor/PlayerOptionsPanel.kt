package app.grandvisor

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/** A focusable Android dialog keeps D-pad navigation inside the panel until it closes. */
@Composable
internal fun PlayerOptionsPanel(
    onDismiss: () -> Unit,
    watching: Boolean = true,
    preferredWidth: Dp? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        KeepSystemBarsHidden(watching)
        BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(8.dp)) {
            val defaultWidth = if (maxWidth >= 650.dp) (maxWidth * 0.46f).coerceIn(310.dp, 460.dp)
                else maxWidth.coerceAtMost(380.dp)
            val panelWidth = (preferredWidth ?: defaultWidth).coerceAtMost(maxWidth)
            Box(Modifier.fillMaxSize().pointerInput(onDismiss) {
                detectTapGestures { onDismiss() }
            })
            Surface(
                modifier = Modifier.align(Alignment.CenterEnd).widthIn(max = panelWidth)
                    .fillMaxWidth().fillMaxHeight(),
                shape = RoundedCornerShape(22.dp),
                color = UiInk.surface, contentColor = UiInk.primary,
            ) {
                androidx.compose.foundation.layout.Column(Modifier.fillMaxSize(), content = content)
            }
        }
    }
}
