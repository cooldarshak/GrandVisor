package app.grandvisor

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope

/** An offline entry point packaged only in the profileable benchmark variant. */
class A5UiBenchmarkActivity : ComponentActivity() {
    private lateinit var owner: AppState

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        owner = AppState(applicationContext, lifecycleScope, "GrandVisor profile fixture", "0") {}
        val collection = "Fixture replays"
        val collectionId = 1
        val rows = (1..12).map { weekend ->
            CatalogRow("Race weekend $weekend", (1..8).map { replay ->
                CatalogItem(weekend * 100L + replay, "Replay $weekend · $replay", "Race", null,
                    5_400, live = false, startMs = 0)
            })
        }
        owner.collections[collectionId] = CollectionPage(collection, "", null, rows)
        owner.open(Screen.Collection(collectionId, collection))
        val cameras = (1..8).map { index ->
            Channel("Driver $index", index, racingNumber = index, tla = "D0$index")
        }
        setContent {
            AppTheme {
                var viewer by remember { mutableStateOf(false) }
                val inputMode = LocalInputModeManager.current
                LaunchedEffect(viewer) {
                    if (viewer && owner.isTv) {
                        inputMode.requestInputMode(InputMode.Keyboard)
                        owner.wantFeedFocus = true
                    }
                }
                BackHandler(viewer && owner.picker == null) { viewer = false }
                if (viewer) {
                    BoxWithConstraints(Modifier.fillMaxSize().background(UiInk.background)) {
                        ViewerChrome(owner, controllerOnly = false, chromeMotionMs = 0, cutouts = emptyList(),
                            width = constraints.maxWidth.toFloat(), height = constraints.maxHeight.toFloat()) {
                            owner.openBenchmarkFixturePicker(FeedPicker(1, "Fixture replay").also { it.channels = cameras })
                        }
                        owner.picker?.let { FeedPickerSheet(owner, it) }
                    }
                } else {
                    Box(Modifier.fillMaxSize().background(UiInk.background)) {
                        Browse(owner)
                        Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                            PlayerSecondaryButton("Open playback controls") { viewer = true }
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        if (::owner.isInitialized) owner.close()
        super.onDestroy()
    }
}
