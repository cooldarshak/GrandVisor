package app.grandvisor.macrobenchmark

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMacrobenchmarkApi
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** First launch on clean, signed-out benchmark installs. */
@LargeTest
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalMacrobenchmarkApi::class)
class GrandVisorStartupBenchmark {
    @get:Rule val benchmark = MacrobenchmarkRule()

    @Test fun coldWithoutProfile() = measure(StartupMode.COLD, CompilationMode.None())

    @Test fun warmWithoutProfile() = measure(StartupMode.WARM, CompilationMode.None())

    @Test fun coldWithPackagedProfile() = measure(StartupMode.COLD, packagedOnly())

    @Test fun warmWithPackagedProfile() = measure(StartupMode.WARM, packagedOnly())

    private fun packagedOnly() = CompilationMode.Partial(
        baselineProfileMode = BaselineProfileMode.Require, warmupIterations = 0,
    )

    private fun measure(startupMode: StartupMode, compilationMode: CompilationMode) = benchmark.measureRepeated(
        packageName = GRANDVISOR_APP_ID,
        metrics = listOf(StartupTimingMetric()),
        compilationMode = compilationMode,
        startupMode = startupMode,
        iterations = 10,
        setupBlock = { pressHome() },
    ) {
        launchSignedOutGrandVisor()
    }
}

/** Keep the generated startup profile independent of F1 account and media readiness. */
@LargeTest
@RunWith(AndroidJUnit4::class)
class GrandVisorBaselineProfile {
    @get:Rule val baselineProfile = BaselineProfileRule()

    @Test fun recordSignedOutStartupAndTokenForm() = baselineProfile.collect(
        packageName = GRANDVISOR_APP_ID,
        includeInStartupProfile = true,
        strictStability = true,
    ) {
        pressHome()
        launchSignedOutGrandVisor()
        val tokenLink = By.text("Use a token instead").pkg(GRANDVISOR_APP_ID)
        assertTrue("The signed-out token form was unavailable",
            device.wait(Until.hasObject(tokenLink), 10_000L) == true)
        device.findObject(tokenLink).click()
        assertTrue("The token form did not open",
            device.wait(Until.hasObject(By.text("Use token").pkg(GRANDVISOR_APP_ID)), 10_000L) == true)
    }
}

private const val GRANDVISOR_APP_ID = "app.grandvisor"

private fun MacrobenchmarkScope.launchSignedOutGrandVisor() {
    startActivityAndWait()
    assertTrue("Use a clean benchmark install with GrandVisor signed out",
        device.wait(Until.hasObject(By.text("Sign in").pkg(GRANDVISOR_APP_ID)), 10_000L) == true)
}
