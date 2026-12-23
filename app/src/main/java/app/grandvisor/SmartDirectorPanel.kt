package app.grandvisor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
    if (app.settings.diagnosticLogging || mode == DirectorMode.SHADOW) {
        PlayerSwitchRow("Director diagnostics only", mode == DirectorMode.SHADOW) { shadow ->
            app.setDirectorMode(if (shadow) DirectorMode.SHADOW else DirectorMode.SUGGEST)
        }
    }
    if (mode == DirectorMode.AUTO || mode == DirectorMode.SUGGEST && app.directorAutomaticPolicy() != null) {
        PlayerSwitchRow("Automatic onboard selection", mode == DirectorMode.AUTO) { enabled ->
            app.setDirectorMode(if (enabled) DirectorMode.AUTO else DirectorMode.SUGGEST)
        }
        if (mode == DirectorMode.AUTO && app.directorAutomaticPolicy() == null) {
            Text("Suggestions only for this playback route.", style = Type.footnote)
        }
    }
    if (mode == DirectorMode.AUTO && app.directorAutomaticPolicy()?.pitOnboards == true) {
        PlayerSwitchRow("Open pit-stop onboards", app.settings.directorPitOnboards, onChange = app.settings::updateDirectorPitOnboards)
    }
    if (BuildConfig.DEBUG && (app.directorPitTrialArmed || app.canArmDirectorPitTrial())) {
        PlayerSwitchRow("Test automatic pit-stop onboards", app.directorPitTrialArmed, onChange = app::setDirectorPitTrial)
    }
    when (mode) {
        DirectorMode.OFF -> Unit
        DirectorMode.SHADOW -> Text("Records recommendations when diagnostic logging is enabled.", style = Type.footnote)
        DirectorMode.SUGGEST, DirectorMode.AUTO -> {
            SmartDirectorPitStatus(app)
            val slots = app.directorSlots()
            if (slots.isEmpty()) {
                Text("Add a secondary onboard with its audio off and leave it unpinned.", style = Type.footnote)
            } else {
                Text("Choose an onboard slot for suggestions.", style = Type.footnote)
                slots.forEach { tile ->
                    PlayerSwitchRow(tile.channel.title, tile === app.directorSlot) { checked ->
                        app.selectDirectorSlot(tile.takeIf { checked })
                    }
                }
            }
            if (app.directorSuggestion?.let(app::directorCandidate) != null) {
                SmartDirectorSuggestion(app, Modifier.padding(top = 12.dp))
            } else if (app.directorSlot != null) {
                Text("Waiting for a relevant race event.", style = Type.footnote)
            }
            if (app.directorUndoAvailable()) PlayerSecondaryButton("Undo last Director change", app::undoDirectorEdit)
        }
    }
}

@Composable
internal fun SmartDirectorPitStatus(app: AppState, modifier: Modifier = Modifier) {
    if (app.settings.directorMode !in listOf(DirectorMode.SUGGEST, DirectorMode.AUTO)) return
    val visits = app.directorPitVisits
    if (visits.isEmpty()) return
    val drivers = app.timing?.drivers.orEmpty()
    val names = visits.joinToString(", ") { drivers[it.driver]?.tla ?: it.driver }
    Text("In the pits · $names", style = Type.footnote,
        modifier = modifier.background(UiInk.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite })
}

@Composable
internal fun SmartDirectorSuggestion(app: AppState, modifier: Modifier = Modifier) {
    val mode = app.settings.directorMode
    if (mode != DirectorMode.SUGGEST && mode != DirectorMode.AUTO) return
    val choice = app.directorSuggestion
    if (choice == null) {
        if (mode == DirectorMode.AUTO && app.directorUndoAvailable()) {
            Column(modifier.background(UiInk.surface, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Smart Director · ${app.directorSlot?.channel?.title.orEmpty()}", style = Type.footnote,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                PlayerSecondaryButton("Undo last Director change", app::undoDirectorEdit)
            }
        }
        return
    }
    val candidate = app.directorCandidate(choice) ?: return
    Column(modifier.background(UiInk.surface, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text("${choice.reason.title} · ${candidate.title}", style = Type.subhead,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PlayerSecondaryButton("Watch ${candidate.title}") { app.applyDirectorSuggestion(choice) }
            PlayerSecondaryButton("Dismiss suggestion") { app.dismissDirectorSuggestion(choice) }
        }
    }
}
