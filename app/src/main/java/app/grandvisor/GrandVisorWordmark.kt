package app.grandvisor

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Static, shared brand artwork from the launcher/TV lockup. The visor is
 * part of the same image, not a substitute Unicode character or system font.
 * Ordinary body copy and accessibility semantics retain the real spelling. */
@Composable
internal fun GrandVisorWordmark(
    modifier: Modifier = Modifier,
    height: Dp = 38.dp,
    maxWidth: Dp = 285.dp,
    alignment: Alignment = Alignment.CenterStart,
    fullLogo: Boolean = false,
) {
    val light = LocalAppearance.current == AppAppearance.LIGHT
    val artwork = when {
        fullLogo && light -> R.drawable.grandvisor_logo_light
        fullLogo -> R.drawable.grandvisor_logo
        light -> R.drawable.grandvisor_wordmark_light
        else -> R.drawable.grandvisor_wordmark
    }
    Image(
        painter = painterResource(artwork),
        contentDescription = if (fullLogo) "GrandVisor Multiview" else "GrandVisor",
        modifier = modifier.widthIn(max = maxWidth).fillMaxWidth().height(height),
        contentScale = ContentScale.Fit,
        alignment = alignment,
    )
}
