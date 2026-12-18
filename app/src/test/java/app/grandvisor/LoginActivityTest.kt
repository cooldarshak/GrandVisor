package app.grandvisor

import android.app.Activity
import android.os.Looper
import android.webkit.CookieManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class LoginActivityTest {
    private fun cookie(value: String) {
        val json = """{"data":{"subscriptionToken":"$value"}}"""
        CookieManager.getInstance().setCookie("https://account.formula1.com/",
            "login-session=" + java.net.URLEncoder.encode(json,"UTF-8") + "; Path=/; Secure")
    }

    @Test fun oldCookieCannotFinishFreshLoginOrReplaceSavedAccount() {
        cookie("stale")
        assertEquals("stale",LoginCookie.readToken())
        val controller = Robolectric.buildActivity(LoginActivity::class.java).setup()
        val activity = controller.get()
        try {
            TokenStore.save(activity,"saved")
            shadowOf(Looper.getMainLooper()).idleFor(2,TimeUnit.SECONDS)
            assertFalse(activity.isFinishing)
            cookie("new")
            shadowOf(Looper.getMainLooper()).idleFor(2,TimeUnit.SECONDS)
            assertTrue(activity.isFinishing)
            assertEquals(Activity.RESULT_OK,shadowOf(activity).resultCode)
            assertEquals("saved",TokenStore.load(activity))
        } finally {
            controller.pause().stop().destroy()
            LoginCookie.clear()
            TokenStore.clear(activity)
        }
    }
}
