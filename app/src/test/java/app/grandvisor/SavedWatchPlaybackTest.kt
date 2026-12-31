package app.grandvisor

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class SavedWatchPlaybackTest {
    @Test fun periodicLayoutUsesItsOwnSampleAndForegroundSaveWinsOnClose() {
        val application = RuntimeEnvironment.getApplication()
        val preferences = "saved-watch-playback-test"
        val context = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) =
                super.getSharedPreferences(if (name == "f1mv") preferences else name, mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val state = AppState(context, scope, "SavedWatchTest", "0") {}
        val feed = FeedPlayer(context, PlayInfo("https://offline.invalid/hud.mpd", null, "DASH"),
            "", "", "SavedWatchTest", false, false, "en", startWithVideo = false, offlineHudProof = true)
        val tile = Tile(1, 12L, Channel("Main", 1), feed)
        try {
            state.installOfflineCastProof(tile)
            tile.x = 32f
            state.saveWatch(periodic = true)
            assertTrue(state.recents.isEmpty())
            tile.x = 64f
            awaitRecent(state)
            assertEquals(32f, state.recents.single().layout!!.slots(640f, 360f).single().x, 0f)

            state.saveWatch(periodic = true)
            tile.x = 96f
            state.pauseForBackground()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(96f, state.recents.single().layout!!.slots(640f, 360f).single().x, 0f)
            val stored = context.getSharedPreferences("f1mv", Context.MODE_PRIVATE).getString("recents", null)
            assertEquals(96f, SavedWatch.listFromJson(stored).single().layout!!.slots(640f, 360f).single().x, 0f)

            state.saveWatch(periodic = true)
            state.removeContinueWatching(12L)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(state.recents.isEmpty())
        } finally {
            state.close()
            scope.cancel()
            application.deleteSharedPreferences(preferences)
        }
    }

    private fun awaitRecent(state: AppState) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (state.recents.isEmpty() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (state.recents.isEmpty()) Thread.sleep(5)
        }
        assertTrue(state.recents.isNotEmpty())
    }
}
