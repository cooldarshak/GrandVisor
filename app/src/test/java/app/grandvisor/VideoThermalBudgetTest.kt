package app.grandvisor

import android.os.PowerManager
import org.junit.Assert.*
import org.junit.Test

class VideoThermalBudgetTest {
    @Test fun optionalArchiveWorkRespectsPreferenceAndCriticalPressure() {
        assertEquals(0,VideoThermalBudget.archiveStatus(3,false))
        assertEquals(3,VideoThermalBudget.archiveStatus(3,true))
        assertEquals(4,VideoThermalBudget.archiveStatus(4,false))
        assertEquals(-1,VideoThermalBudget.archiveStatus(-1,false))
    }
    @Test fun everyStatusTracksLivePolicyAndRepeatedWritesPreserveGeneration() {
        val saved = VideoThermalBudget.adaptationEnabled
        try {
            for (enabled in listOf(true, false, true, false)) {
                val prior = VideoThermalBudget.policy
                VideoThermalBudget.setAdaptation(enabled)
                val policy = VideoThermalBudget.policy
                if (prior.enabled != enabled) check(policy.generationNs > prior.generationNs)
                VideoThermalBudget.setAdaptation(enabled)
                check(policy == VideoThermalBudget.policy)
                for (raw in -1..6) {
                    val effective = VideoThermalBudget.effectiveStatus(raw)
                    check(effective == if (enabled) raw else 0)
                    if (!enabled) {
                        check(!VideoThermalBudget.mainVideoOnly(effective))
                        check(VideoThermalBudget.multipleDecoderScale(effective) == 1f)
                    }
                }
            }
        } finally { VideoThermalBudget.setAdaptation(saved) }
    }

    @Test fun manualOverrideIgnoresOnlyAppThermalPolicy() {
        val critical = PowerManager.THERMAL_STATUS_CRITICAL
        val effective = VideoThermalBudget.effectiveStatus(critical, false)
        assertEquals(PowerManager.THERMAL_STATUS_NONE, effective)
        assertEquals(1f, VideoThermalBudget.multipleDecoderScale(effective), 0f)
        assertFalse(VideoThermalBudget.mainVideoOnly(effective))
        assertEquals(critical, VideoThermalBudget.effectiveStatus(critical, true))
    }
    @Test fun preservesExistingMultidecoderThermalBounds() {
        assertEquals(1f, VideoThermalBudget.multipleDecoderScale(PowerManager.THERMAL_STATUS_LIGHT), 0f)
        assertEquals(0.75f, VideoThermalBudget.multipleDecoderScale(PowerManager.THERMAL_STATUS_MODERATE), 0f)
        assertEquals(0.5f, VideoThermalBudget.multipleDecoderScale(PowerManager.THERMAL_STATUS_SEVERE), 0f)
        assertFalse(VideoThermalBudget.mainVideoOnly(PowerManager.THERMAL_STATUS_SEVERE))
        assertTrue(VideoThermalBudget.mainVideoOnly(PowerManager.THERMAL_STATUS_CRITICAL))
    }
    @Test fun describesQualityImpactAndRecoveryInsteadOfSilentlyReducingIt() {
        assertNull(VideoThermalBudget.transitionNotice(PowerManager.THERMAL_STATUS_LIGHT,
            PowerManager.THERMAL_STATUS_NONE))
        assertTrue(VideoThermalBudget.transitionNotice(PowerManager.THERMAL_STATUS_MODERATE,
            PowerManager.THERMAL_STATUS_LIGHT)!!.contains("Multiple-decoder"))
        assertTrue(VideoThermalBudget.transitionNotice(PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_MODERATE)!!.contains("Single-decoder atlas quality is unchanged"))
        assertTrue(VideoThermalBudget.transitionNotice(PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_SEVERE)!!.contains("only the main video"))
        assertTrue(VideoThermalBudget.transitionNotice(PowerManager.THERMAL_STATUS_LIGHT,
            PowerManager.THERMAL_STATUS_MODERATE)!!.contains("cooled"))
        assertNull(VideoThermalBudget.transitionNotice(PowerManager.THERMAL_STATUS_SEVERE,
            PowerManager.THERMAL_STATUS_SEVERE))
        assertNotNull(VideoThermalBudget.startupNotice(PowerManager.THERMAL_STATUS_SEVERE))
        assertNull(VideoThermalBudget.startupNotice(PowerManager.THERMAL_STATUS_NONE))
    }
}
