package app.grandvisor

import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun A12Controls(app:AppState) {
    var visible by rememberSaveable { mutableStateOf(false) }
    var qualification by rememberSaveable { mutableStateOf(false) }
    var candidate by rememberSaveable { mutableStateOf(0) }
    var single by rememberSaveable { mutableStateOf<String?>(null) }
    var storage by rememberSaveable { mutableStateOf("") }
    var results by rememberSaveable { mutableStateOf(false) }
    if (!app.a12Running && !app.a12Busy && !app.cameraSuiteRunning) {
        PlayerSecondaryButton("Run A13 automatic test at 29:00") {
            results=false
            visible=true
            app.startA12(a13 = true)
        }
        Text("The replay jumps to 29:00 on the active device. Leave it playing while the camera cache is tested. Diagnostics are recorded locally.",style=UiType.footnote)
    }
    PlayerSecondaryButton(if (visible) "Hide camera experiments" else "Camera timing · A12 experiments") {
        visible=!visible
    }
    if (!visible) return
    BackHandler { if (results) results=false else visible=false }
    val context=LocalContext.current
    LaunchedEffect(app.a12Running) {
        storage=withContext(Dispatchers.IO) { "${context.noBackupFilesDir.usableSpace/1048576} MB free" }
    }
    if (app.a12Running) {
        Text(app.cameraSuiteStatus,style=UiType.footnote)
        PlayerSecondaryButton("Stop") { app.stopCameraSuite() }
    } else if (!app.a12Busy && !app.cameraSuiteRunning) {
        PlayerSwitchRow("Qualification",qualification) { qualification=it }
        val options=CameraCoordinator.Candidate.entries
        val pathLabel=if (candidate==0) "Automatic comparisons" else options[candidate].name.lowercase().replaceFirstChar { it.uppercase() }
        PlayerSecondaryButton("Playback path · "+pathLabel) {
            candidate=(candidate+1)%options.size
        }
        val names=listOf("All experiments","E1 · Resident","E2 · Metadata","E3 · Cold and startup",
            "E4 · Manual and Director","E5 · Feed count","E6 · Entry phases")
        PlayerSecondaryButton("Experiment · "+names[single?.drop(1)?.toInt() ?: 0]) {
            val next=((single?.drop(1)?.toInt() ?: 0)+1)%names.size
            single=if(next==0) null else "E$next"
        }
        Text(app.a12Estimate(single,qualification,options[candidate])+"\n"+storage+
            " · Temporary diagnostics record app logs locally. Leave playback running.",style=UiType.footnote)
        PlayerSecondaryButton(single?.let { "Run $it" } ?: "Run all A12 experiments") {
            results=false
            app.startA12(single,qualification,candidate=options[candidate])
        }
        if (qualification && single == "E3" && options[candidate] == CameraCoordinator.Candidate.ACQUISITION) {
            PlayerSecondaryButton("Qualify protected startup on GrandVisor TV") {
                app.armA12PairedProgramme()
            }
        }
        PlayerSecondaryButton("Resume") { results=false; app.startA12(resume=true) }
        PlayerSecondaryButton("Run failed or missing cases") { results=false; app.startA12(retry=true) }
        PlayerSecondaryButton(if (results) "Hide results" else "Results") {
            results=!results
            if (results) app.a12ReadResults(false)
        }
        PlayerSecondaryButton("Export") { app.a12ReadResults(true) }
    }
    if (app.a12Status.isNotBlank()) Text(app.a12Status,style=UiType.footnote,
        modifier=Modifier.semantics { liveRegion=LiveRegionMode.Polite })
    if (results) app.a12Results.lines().forEach { Text(it,style=UiType.footnote) }
}
