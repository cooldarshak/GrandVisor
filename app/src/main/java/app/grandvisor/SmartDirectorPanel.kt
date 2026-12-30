package app.grandvisor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
internal fun SmartDirectorOptions(app: AppState) {
    val mode = app.settings.directorMode
    DirectorView.entries.forEach { view ->
        PlayerSwitchRow(view.title, view in app.settings.directorViews, Modifier.tvFocusReceipt(app, view.title)) {
            app.setDirectorView(view, it)
        }
        if (view == DirectorView.PREDICTOR && view in app.settings.directorViews) {
            Text("Show the chaser for one minute. Add the new chaser after a pass. Uses the overtake prediction interval.", style = Type.footnote)
            if (!app.settings.overtakeAlertsEnabled || !app.settings.overtakeOptions.predictor) PredictionInterval(app)
        }
    }
    val preference = app.settings.directorVisiblePreference.takeIf { it > 0 }?.toString() ?: "Auto"
    Text("Visible onboards · $preference", style = Type.footnote)
    PlayerSheetTabs(listOf("Auto") + (1..9).map(Int::toString), preference,
        { app.settings.updateDirectorVisibleLimit(it.toIntOrNull() ?: 0) }, tvNavigation = app.isTv,
        focusPanel = "Visible onboards")
    Text("Auto fits up to nine onboards as playback allows. Manual onboards keep their slots. The main feed and hidden previews are excluded.",
        style = Type.footnote)
    if (app.settings.diagnosticLogging || mode == DirectorMode.SHADOW) {
        PlayerSwitchRow("Director diagnostics only", mode == DirectorMode.SHADOW) { shadow ->
            app.setDirectorMode(if (shadow) DirectorMode.SHADOW else DirectorMode.AUTO)
        }
    }
    if (mode == DirectorMode.SHADOW) {
        Text("Records decisions for diagnostics.", style = Type.footnote)
    } else {
        Text("Follows the chaser and simultaneous pit stops as camera space allows. Your main feed keeps playing.",
            style = Type.footnote)
        // Keep the options readable without duplicating live announcements
        // from the viewer while this sheet is entering or leaving.
        SmartDirectorCoverageStatus(app, announce = false)
        SmartDirectorPitStatus(app, announce = false)
        if (app.directorHasCoverageToUndo) PlayerSecondaryButton("Undo Director onboards", app::undoDirectorCoverage)
    }
}

@Composable
internal fun SmartDirectorCoverageStatus(app: AppState, modifier: Modifier = Modifier, announce: Boolean = true) {
    if (app.settings.directorMode != DirectorMode.AUTO) return
    val notice = app.directorCoverageNotice ?: return
    key(app.timingOverlayOwner, app.hudClockEpoch) { DirectorNotice(notice, modifier, announce) }
}

internal fun distinctDirectorNotice(text: String): String =
    if ('\n' !in text) text.trim() else text.lineSequence().map { it.trim() }
        .filter { it.isNotEmpty() }.distinct().joinToString("\n")

internal fun directorPitNames(visits: List<DirectorPitVisit>, drivers: Map<String, DriverInfo>): String =
    visits.sortedWith(compareBy({ it.enteredUtc }, { it.driver })).distinctBy { it.driver }
        .joinToString(", ") { drivers[it.driver]?.tla?.takeIf { name -> name.isNotBlank() } ?: it.driver }

private val DirectorNoticeShape = RoundedCornerShape(12.dp)

@Composable
private fun Announcement(text: String, modifier: Modifier = Modifier, announce: Boolean) {
    Text(text, style = Type.footnote, modifier = if (announce)
        modifier.semantics { liveRegion = LiveRegionMode.Polite } else modifier)
}

@Composable
internal fun DirectorNotice(notice: String, modifier: Modifier = Modifier, announce: Boolean = true) {
    val text = remember(notice) { distinctDirectorNotice(notice) }
    if (text.isEmpty()) return
    Column(modifier.background(UiInk.surface, DirectorNoticeShape)
        .padding(horizontal = 10.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Announcement(text, announce = announce)
    }
}

@Composable
internal fun SmartDirectorPitStatus(app: AppState, modifier: Modifier = Modifier, announce: Boolean = true) {
    val mode = app.settings.directorMode
    if (!app.settings.directorPitOnboards || (mode != DirectorMode.SUGGEST && mode != DirectorMode.AUTO)) return
    val visits = app.directorPitVisits
    if (visits.isEmpty()) return
    val drivers = app.timing?.drivers.orEmpty()
    val wave = remember(visits) {
        visits.sortedWith(compareBy({ it.enteredUtc }, { it.driver })).distinctBy { it.driver }
    }
    key(app.timingOverlayOwner, app.hudClockEpoch, wave) {
        val notice = remember(wave, drivers) { "In the pits · ${directorPitNames(wave, drivers)}" }
        Announcement(notice, modifier.background(UiInk.surface, DirectorNoticeShape)
            .padding(horizontal = 10.dp, vertical = 4.dp), announce)
    }
}
