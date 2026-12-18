package app.grandvisor.cast

import android.view.ContextThemeWrapper
import androidx.compose.foundation.focusable
import app.grandvisor.GlyphButton
import app.grandvisor.PlayerHint
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import app.grandvisor.AppState
import com.google.android.gms.cast.framework.CastButtonFactory

/** The Cast route picker stays in the player chrome instead of being buried in Layout settings. */
@Composable
internal fun GoogleCastPlayerButton(app: AppState) {
    PlayerHint("Cast video feeds to Google Cast or a compatible Pitwall receiver") { hint ->
        GlyphButton(Icons.Rounded.Cast, "Cast video feeds", hint, onClick = app::openCastPicker)
    }
}

/** Standard Google route chooser remains available inside the transport picker. */
@Composable
internal fun GoogleRoutePickerButton(app: AppState) {
    if (!app.googleCastAvailable) return
    AndroidView(
        factory = { viewContext ->
            val themed = ContextThemeWrapper(viewContext, androidx.appcompat.R.style.Theme_AppCompat)
            object : MediaRouteButton(themed) {
                override fun performClick(): Boolean {
                    app.chooseGoogleCast()
                    return super.performClick()
                }
            }.apply {
                contentDescription = "Choose a Google Cast device"
                tooltipText = "Choose a Google Cast device"
                isFocusable = true
                CastButtonFactory.setUpMediaRouteButton(themed, this)
            }
        },
        modifier = Modifier.size(48.dp).focusable(),
    )
}
