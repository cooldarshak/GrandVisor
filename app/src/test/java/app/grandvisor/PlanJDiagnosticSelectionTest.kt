package app.grandvisor

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class PlanJDiagnosticSelectionTest {
    @Test fun transientRendererNeverPersistsOrOverwritesUserSelection() {
        val context=RuntimeEnvironment.getApplication()
        val settings=Settings(context)
        val prefs=context.getSharedPreferences("f1mv",android.content.Context.MODE_PRIVATE)
        val before=prefs.all.toMap()
        val original=settings.planJSelection
        val last=settings.planJLastWorking
        val owner=Any()
        val candidate=PlanJSelection("J-MOB-07",PlanJProfileRegistry.atlasQualification[1].second).canonicalized()
        assertTrue(settings.applyDiagnosticPlanJSelection(owner,candidate))
        assertFalse(settings.applyDiagnosticPlanJSelection(Any(),candidate))
        settings.recordPlanJRuntime(candidate,settings.planJRequestEpoch,"ACTIVATED",true)
        assertEquals(last,settings.planJLastWorking)
        assertEquals(before,prefs.all)
        settings.endDiagnosticPlanJSelection(owner)
        assertEquals(original,settings.planJSelection)
        settings.recordPlanJRuntime(original,settings.planJRequestEpoch,"ACTIVATED",true)
        assertEquals(before,prefs.all)
        assertTrue(settings.applyDiagnosticPlanJSelection(owner,candidate))
        val user=PlanJSelection("J-MOB-05")
        assertTrue(settings.applyPlanJSelection(user))
        val committed=settings.planJSelection
        settings.endDiagnosticPlanJSelection(owner)
        assertEquals(committed,settings.planJSelection)
        assertFalse(settings.ownsDiagnosticPlanJSelection(owner))
    }
}
