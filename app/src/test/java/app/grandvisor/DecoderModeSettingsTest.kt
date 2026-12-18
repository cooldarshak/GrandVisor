package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class DecoderModeSettingsTest {
    @Test fun singleDecoderDefaultPreservesExplicitMultipleChoice() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("f1mv", android.content.Context.MODE_PRIVATE)
        val old = prefs.getString("decoderMode", null)
        try {
            prefs.edit().remove("decoderMode").commit()
            assertEquals(DecoderMode.SINGLE, Settings(context).decoderMode)
            Settings(context).updateDecoderMode(DecoderMode.SINGLE)
            assertEquals(DecoderMode.SINGLE, Settings(context).decoderMode)
            Settings(context).updateDecoderMode(DecoderMode.MULTIPLE)
            assertEquals(DecoderMode.MULTIPLE, Settings(context).decoderMode)
            prefs.edit().putString("decoderMode", "unknown").commit()
            assertEquals(DecoderMode.SINGLE, Settings(context).decoderMode)
        } finally {
            if (old == null) prefs.edit().remove("decoderMode").commit()
            else prefs.edit().putString("decoderMode", old).commit()
        }
    }

    @Test fun onboardMetricsDefaultToExistingBadgeAndSurviveSettingsRecreation() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("f1mv", android.content.Context.MODE_PRIVATE)
        val old = prefs.getStringSet("onboardMetrics", null)?.toSet()
        try {
            prefs.edit().remove("onboardMetrics").commit()
            val settings = Settings(context)
            assertEquals(OnboardMetric.entries.toSet(), settings.onboardMetrics)
            settings.updateOnboardMetric(OnboardMetric.SPEED, false)
            assertEquals(OnboardMetric.entries.toSet() - OnboardMetric.SPEED, Settings(context).onboardMetrics)
            OnboardMetric.entries.forEach { settings.updateOnboardMetric(it, false) }
            assertEquals(emptySet<OnboardMetric>(), Settings(context).onboardMetrics)
            settings.updateOnboardMetric(OnboardMetric.LAP_TIME, true)
            assertEquals(setOf(OnboardMetric.LAP_TIME), Settings(context).onboardMetrics)
        } finally {
            if (old == null) prefs.edit().remove("onboardMetrics").commit()
            else prefs.edit().putStringSet("onboardMetrics", old).commit()
        }
    }

    @Test fun hiddenBadgeMetricsAreNotAnnouncedAsUnavailable() {
        assertEquals("Driver 1, VER.", onboardBadgeDescription("1", "VER", null, null, null, null, null))
        assertEquals("Driver 1, VER. Speed unavailable.", onboardBadgeDescription("1", "VER", null, null, null, "--", null))
    }
}
