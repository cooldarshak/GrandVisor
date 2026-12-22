package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33,34], qualifiers="w800dp-h600dp-land")
class CampaignControlsTest {
    @get:Rule val rule=createComposeRule()

    @Test fun realControlsPersistOneRefusalPerTapAndShowItInThePanel() {
        val app=RuntimeEnvironment.getApplication()
        val dir=File(app.cacheDir,"campaign-isolated").apply { mkdirs() }
        val isolated=object:ContextWrapper(app) {
            override fun getApplicationContext():Context=this
            // Robolectric has no thermal binder. Exercise Android's missing
            // optional service branch. The device fixture keeps the actual service.
            override fun getSystemService(name:String):Any? =
                if(name==Context.POWER_SERVICE)null else super.getSystemService(name)
            override fun getFilesDir()=dir
            override fun getSharedPreferences(name:String,mode:Int)=
                super.getSharedPreferences(if(name=="f1mv")dir.name else name,mode)
        }
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        val original=VideoThermalBudget.adaptationEnabled
        val owner=AppState(isolated,scope,"PitwallOfflineProof","0") {}
        try {
            owner.setThermalPlaybackAdaptation(false)
            rule.setContent {
                AppTheme { CompositionLocalProvider(LocalContext provides isolated) {
                    Column { CampaignDiagnosticsControls(owner) }
                } }
            }
            rule.onNodeWithText("A4 resource tests").assertIsDisplayed().performClick()
            rule.onNodeWithText("Quick check · add two onboards at a time").assertIsDisplayed().performClick()
            rule.onNodeWithText("Enable diagnostic logging first").assertIsDisplayed()
            assertFalse(PlanRBenchmarkRequest.running)
            rule.onNodeWithText("Hide resource tests").assertIsDisplayed().performClick()
            rule.onNodeWithText("Run A4-01 feed switching test").assertIsDisplayed().performClick()
            rule.onNodeWithText("Enable diagnostic logging first").assertIsDisplayed()
            assertFalse(PlanRBenchmarkRequest.running)
            val ids=mutableSetOf<String>()
            val cases=List(5) { Triple("Run complete Plan A2.6 benchmark (20 min)","Start a recorded replay","COMPLETE") }+
                List(2) { Triple("Run remaining benchmark tests","No saved benchmark","REMAINING") }+
                listOf(Triple("Run A3.1 qualification (up to 10 min)","Start a recorded replay","QUALIFICATION"),
                    Triple("Run remaining A3.1 tests","Start a recorded replay","QUALIFICATION_REMAINING"))
            cases.forEachIndexed { index, (label, reason, action) ->
                rule.onNodeWithText(label).assertIsDisplayed().performClick()
                var request=""
                rule.waitUntil(10000) {
                    val events=runCatching { JSONObject(File(dir,"plan-a22-admission.json").readText())
                        .getJSONArray("events") }.getOrNull() ?: return@waitUntil false
                    val blocked=(0 until events.length()).map { events.getJSONObject(it) }
                        .filter { it.getString("phase")=="BLOCKED" }
                    if(blocked.size!=index+1)return@waitUntil false
                    val last=blocked.last()
                    assertEquals(action,last.getString("action"))
                    request=last.getString("request")
                    last.getString("reason").contains(reason)
                }
                assertTrue(ids.add(request))
                rule.onNodeWithText(reason,substring=true).assertIsDisplayed()
                assertFalse(PlanRBenchmarkRequest.running)
            }
        } finally {
            owner.close()
            scope.cancel()
            VideoThermalBudget.setAdaptation(original)
            app.deleteSharedPreferences(dir.name)
            dir.deleteRecursively()
        }
    }
}
