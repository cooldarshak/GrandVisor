package app.grandvisor

import android.content.Context
import android.webkit.CookieManager
import org.json.JSONException
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Keeps the F1 TV subscription ("ascendon") token between launches, in a store of its own that
 * Android's backups and phone-to-phone transfers leave out (see res/xml), so the sign-in never
 * leaves this phone. Up to 0.53 it lived with the settings; it's moved on first read.
 */
object TokenStore {
    private fun prefs(context: Context) = context.getSharedPreferences("auth", Context.MODE_PRIVATE)
    private fun legacy(context: Context) = context.getSharedPreferences("f1mv", Context.MODE_PRIVATE)

    @Synchronized fun load(context: Context): String? {
        val privateStore = prefs(context)
        val old = legacy(context)
        val existing = privateStore.getString(KEY, null)
        val token = existing ?: old.getString(KEY, null) ?: return null
        if (old.contains(KEY)) {
            // A process death after the commit leaves two copies. Prefer the
            // private one and finish the deletion on the next read.
            // A failed commit may already have updated the in-memory map.
            // Toggle a private marker to force a real retry in that process.
            val marker = !privateStore.getBoolean(MIGRATION, false)
            if (privateStore.edit().putString(KEY, token).putBoolean(MIGRATION, marker).commit() &&
                privateStore.getString(KEY, null) == token) old.edit().remove(KEY).apply()
        }
        return token
    }

    @Synchronized fun save(context: Context, token: String) = prefs(context).edit().putString(KEY, token).apply()

    @Synchronized fun clear(context: Context) {
        prefs(context).edit().remove(KEY).apply()
        legacy(context).edit().remove(KEY).apply()
    }

    private const val MIGRATION = "migration_write"
    private const val KEY = "ascendon"
}

/**
 * After sign-in, account.formula1.com sets a `login-session` cookie whose JSON value holds
 * `data.subscriptionToken`. Same approach as eXViewer's auth.ts.
 */
object LoginCookie {
    const val LOGIN_URL = "https://account.formula1.com/#/en/login"

    fun readToken(): String? {
        val cookies = CookieManager.getInstance().getCookie("https://account.formula1.com") ?: return null
        return parseToken(cookies)
    }

    internal fun parseToken(cookies: String): String? {
        val raw = cookies.split(";")
            .map { it.trim() }
            .firstOrNull { it.startsWith("login-session=") }
            ?.substringAfter("=")
            ?: return null

        // The value is JSON, either raw or URL-encoded.
        val decoded = try {
            URLDecoder.decode(raw, "UTF-8")
        } catch (_: IllegalArgumentException) {
            null // A malformed percent escape must not crash the sign-in callback.
        }
        for (candidate in listOfNotNull(raw, decoded).distinct()) {
            try {
                val token = JSONObject(candidate).optJSONObject("data")?.opt("subscriptionToken") as? String
                if (!token.isNullOrBlank() && token != "null" && token.none { it.isISOControl() }) return token
            } catch (_: JSONException) {
                // Try the next encoding.
            }
        }
        return null
    }

    fun clear() {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    }
}
