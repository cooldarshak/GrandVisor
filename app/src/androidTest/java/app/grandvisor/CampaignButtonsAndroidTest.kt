package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CampaignButtonsAndroidTest {
    @Test fun fiveStartsAndTwoResumesExplainRefusalsWithoutPlayback() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val target = inst.targetContext
        val ui = inst.uiAutomation
        val activity = inst.startActivitySync(Intent(target, SingleDecoderSceneTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val folder = File(target.cacheDir, "campaign-buttons-${SystemClock.elapsedRealtime()}").apply { mkdirs() }
        val isolated = object : ContextWrapper(activity) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir() = folder
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(when (name) {
                "f1mv" -> folder.name
                "pitwall_diagnostics" -> folder.name + "-diagnostics"
                else -> name
            }, mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var owner: AppState? = null
        val previous = VideoThermalBudget.adaptationEnabled
        val scroll = ScrollState(0)
        // Compose publishes virtual descendants. A node provider may support
        // child traversal and actions without implementing platform text search.
        // Walk the current window on every attempt, including after recomposition.
        var lastTree="no active app window"
        fun find(label:String, click:Boolean):Boolean {
            val root=ui.rootInActiveWindow ?: return false
            if(root.packageName?.toString()!=target.packageName) return false
            val seen=mutableListOf<String>()
            fun visit(node:AccessibilityNodeInfo,parentButton:AccessibilityNodeInfo?,depth:Int):Boolean {
                if(depth>40)return false
                val button=if(node.isClickable && node.isEnabled)node else parentButton
                val texts=listOfNotNull(node.text?.toString(),node.contentDescription?.toString())
                seen.addAll(texts)
                if(node.isVisibleToUser && texts.any { it.contains(label,ignoreCase=true) }){
                    if(!click)return true
                    if(button!=null && button.isVisibleToUser &&
                        button.performAction(AccessibilityNodeInfo.ACTION_CLICK))return true
                }
                for(i in 0 until node.childCount){
                    val child=node.getChild(i) ?: continue
                    if(visit(child,button,depth+1))return true
                }
                return false
            }
            val found=visit(root,null,0)
            lastTree=seen.joinToString(" | ").take(640)
            return found
        }
        fun waitFor(reason: String, condition: () -> Boolean) {
            val limit = SystemClock.elapsedRealtime() + 10000
            while (!condition()) {
                assertTrue("$reason. Visible panel text: $lastTree", SystemClock.elapsedRealtime() < limit)
                SystemClock.sleep(75)
            }
        }
        // The production sheet scrolls. Keep advanced controls reachable on
        // small screens and return to the live region after each request.
        fun top() = inst.runOnMainSync { scroll.dispatchRawDelta(-scroll.value.toFloat()) }
        fun press(label: String) {
            top()
            waitFor("tap $label") {
                if (find(label, true)) return@waitFor true
                inst.runOnMainSync {
                    val step = if (scroll.value >= scroll.maxValue) -scroll.value else activity.root.height / 3
                    scroll.dispatchRawDelta(step.toFloat())
                }
                false
            }
            top()
        }
        fun setResourcesVisible(visible: Boolean) {
            val show = "A4 resource tests"
            val hide = "Hide resource tests"
            val expectedState = if (visible) hide else show
            val action = if (visible) show else hide
            top()
            // The accessibility tree can lag a Compose frame. Submit one
            // toggle click, then observe the new state without clicking again.
            if (!find(expectedState, false)) press(action)
            waitFor("Resource tests are ${if (visible) "expanded" else "collapsed"}") { find(expectedState, false) }
        }
        fun idle() {
            assertFalse(PlanRBenchmarkRequest.running)
            inst.runOnMainSync {
                val state = checkNotNull(owner)
                assertTrue(state.benchmarkPlaybackOwner == null)
                assertTrue(state.tiles.isEmpty())
            }
        }
        fun tap(label: String, expected: String, count: Int, action: PlanA22Launch.Action) {
            press(label)
            waitFor(expected) {
                val events = runCatching { org.json.JSONObject(File(folder,"plan-a22-admission.json").readText())
                    .getJSONArray("events") }.getOrNull()
                events != null && (0 until events.length()).count { events.getJSONObject(it).optString("phase") == "BLOCKED" } == count &&
                    events.getJSONObject(events.length()-1).optString("action") == action.name &&
                    PlanA22Zip.lastLaunchMessage(isolated)?.contains(expected) == true &&
                    find(expected,false)
            }
            idle()
        }
        fun refuseWithoutLogging(label: String) {
            val expected = "Enable diagnostic logging first"
            // Require a new refusal, even if the previous A4 message is visible.
            assertEquals("Start a recorded replay", PlanRProductionBenchmark.status)
            press(label)
            waitFor(expected) {
                PlanRProductionBenchmark.status == expected && PlanRProductionBenchmark.lastA401 == expected &&
                    find(expected, false)
            }
            idle()
        }
        try {
            inst.runOnMainSync {
                val state = AppState(isolated, scope, "PitwallOfflineProof", "0") {}
                owner = state
                state.setThermalPlaybackAdaptation(false)
                val panel = ComposeView(activity)
                activity.root.addView(panel)
                panel.setContent {
                    AppTheme { CompositionLocalProvider(LocalContext provides isolated) {
                        Column(Modifier.verticalScroll(scroll)) { CampaignDiagnosticsControls(state) }
                    } }
                }
            }
            inst.waitForIdleSync()
            tap("Run A3.1 qualification", "Start a recorded replay", 1, PlanA22Launch.Action.QUALIFICATION)
            refuseWithoutLogging("Run A4-01 feed switching test")
            tap("Run remaining A3.1 tests", "Start a recorded replay", 2, PlanA22Launch.Action.QUALIFICATION_REMAINING)
            setResourcesVisible(true)
            refuseWithoutLogging(A4ResourceRun.SCREEN.label)
            setResourcesVisible(false)
            tap("Run complete Plan", "Start a recorded replay", 3, PlanA22Launch.Action.COMPLETE)
            setResourcesVisible(true)
            refuseWithoutLogging("Compare map and tower CPU · 1 feed")
            setResourcesVisible(false)
            tap("Run complete Plan", "Start a recorded replay", 4, PlanA22Launch.Action.COMPLETE)
            setResourcesVisible(true)
            refuseWithoutLogging("Compare map and tower CPU · 4 feeds")
            setResourcesVisible(false)
            repeat(3) { tap("Run complete Plan", "Start a recorded replay", it + 5, PlanA22Launch.Action.COMPLETE) }
            repeat(2) { tap("Run remaining benchmark", "No saved benchmark", it + 8, PlanA22Launch.Action.REMAINING) }
        } finally {
            inst.runOnMainSync { owner?.close(); scope.cancel(); activity.finish(); VideoThermalBudget.setAdaptation(previous) }
            assertTrue("test host teardown",activity.awaitDestroyed())
            target.deleteSharedPreferences(folder.name)
            target.deleteSharedPreferences(folder.name + "-diagnostics")
            folder.deleteRecursively()
        }
    }
}
