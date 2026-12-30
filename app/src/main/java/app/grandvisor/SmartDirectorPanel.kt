package app.grandvisor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
        Text("Shows both drivers in a fight and follows simultaneous pit stops as camera space allows. Your main feed keeps playing.",
            style = Type.footnote)
        SmartDirectorCoverageStatus(app)
        SmartDirectorPitStatus(app)
        if (app.directorHasCoverageToUndo) PlayerSecondaryButton("Undo Director onboards", app::undoDirectorCoverage)
    }
}

@Composable
internal fun SmartDirectorCoverageStatus(app: AppState, modifier: Modifier = Modifier) {
    if (app.settings.directorMode != DirectorMode.AUTO) return
    val notice = app.directorCoverageNotice ?: return
    DirectorNotice(notice, modifier)
}

@Composable
internal fun DirectorNotice(notice: String, modifier: Modifier = Modifier) {
    Column(modifier.background(UiInk.surface, RoundedCornerShape(12.dp))
        .padding(horizontal = 10.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(notice, style = Type.footnote, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
internal fun SmartDirectorPitStatus(app: AppState, modifier: Modifier = Modifier) {
    if (!app.settings.directorPitOnboards ||
        app.settings.directorMode !in listOf(DirectorMode.SUGGEST, DirectorMode.AUTO)) return
    val visits = app.directorPitVisits
    if (visits.isEmpty()) return
    val drivers = app.timing?.drivers.orEmpty()
    val names = visits.joinToString(", ") { drivers[it.driver]?.tla ?: it.driver }
    Text("In the pits · $names", style = Type.footnote,
        modifier = modifier.background(UiInk.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })
}
