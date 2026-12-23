package app.grandvisor.macrobenchmark

import android.content.Intent
import android.content.pm.PackageManager
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.ExperimentalMacrobenchmarkApi
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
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

/** Only first launch contributes to startup dex layout. The other routes warm the ART profile. */
@LargeTest
@RunWith(AndroidJUnit4::class)
class GrandVisorBaselineProfile {
    @get:Rule val baselineProfile = BaselineProfileRule()

    @Test fun recordSignedOutStartup() = baselineProfile.collect(
        packageName = GRANDVISOR_APP_ID,
        includeInStartupProfile = true,
        strictStability = true,
    ) {
        pressHome()
        launchSignedOutGrandVisor()
    }

    @Test fun recordBrowseAndPlayerControls() = baselineProfile.collect(
        packageName = GRANDVISOR_APP_ID,
        includeInStartupProfile = false,
        strictStability = true,
    ) {
        launchNavigationFixture()
        browseAndOpenPicker()
    }
}

@LargeTest
@RunWith(AndroidJUnit4::class)
class GrandVisorNavigationBenchmark {
    @get:Rule val benchmark = MacrobenchmarkRule()

    @Test fun navigationWithoutProfile() = measure(CompilationMode.None())

    @Test fun navigationWithPackagedProfile() = measure(
        CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.Require, warmupIterations = 0),
    )

    private fun measure(mode: CompilationMode) = benchmark.measureRepeated(
        packageName = GRANDVISOR_APP_ID,
        metrics = listOf(FrameTimingMetric()),
        compilationMode = mode,
        iterations = 10,
        setupBlock = { launchNavigationFixture() },
    ) {
        browseAndOpenPicker()
    }
}

private const val GRANDVISOR_APP_ID = "app.grandvisor"

private fun MacrobenchmarkScope.launchSignedOutGrandVisor() {
    startActivityAndWait()
    assertTrue("Use a clean benchmark install with GrandVisor signed out",
        device.wait(Until.hasObject(By.text("Sign in").pkg(GRANDVISOR_APP_ID)), 10_000L) == true)
}

private fun MacrobenchmarkScope.launchNavigationFixture() {
    val launch = Intent(Intent.ACTION_MAIN).setClassName(GRANDVISOR_APP_ID, "$GRANDVISOR_APP_ID.A5UiBenchmarkActivity")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    startActivityAndWait(launch)
    requireVisible(By.text("Fixture replays"))
}

private fun MacrobenchmarkScope.browseAndOpenPicker() {
    val tv = InstrumentationRegistry.getInstrumentation().context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    if (tv) {
        repeat(3) { device.pressDPadDown() }
    } else {
        val x = device.displayWidth / 2
        device.swipe(x, device.displayHeight * 3 / 4, x, device.displayHeight / 3, 18)
    }
    device.waitForIdle()
    if (tv) {
        assertTrue("The TV Menu key could not be delivered", device.pressMenu())
        requireVisible(By.desc("Pause"))
        device.waitForIdle()
        assertTrue("The TV Down key could not be delivered", device.pressDPadDown())
        assertTrue("The TV Select key could not be delivered", device.pressDPadCenter())
    } else {
        requireVisible(By.text("Open playback controls")).click()
        requireVisible(By.desc("Cameras")).click()
    }
    requireVisible(By.text("Choose feeds"))
    if (tv) device.pressBack() else requireVisible(By.desc("Close camera picker")).click()
    assertTrue("The camera picker remained visible after dismissal",
        device.wait(Until.gone(By.text("Choose feeds").pkg(GRANDVISOR_APP_ID)), 10_000L) == true)
}

private fun MacrobenchmarkScope.requireVisible(selector: BySelector) = checkNotNull(
    device.wait(Until.findObject(selector.pkg(GRANDVISOR_APP_ID)), 10_000L),
) {
    val focused = device.findObjects(By.pkg(GRANDVISOR_APP_ID).focused(true)).mapNotNull { node ->
        node.contentDescription ?: node.text
    }.take(4)
    "Benchmark fixture did not display $selector. App focus at timeout = $focused"
}
