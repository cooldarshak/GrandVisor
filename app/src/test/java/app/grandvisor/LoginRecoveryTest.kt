package app.grandvisor

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LoginRecoveryTest {
    private fun response(url: URL, status: Int, json: String) = object : HttpURLConnection(url) {
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getResponseCode() = status
        override fun getInputStream() = json.byteInputStream()
        override fun getErrorStream() = json.byteInputStream()
        override fun getContentLengthLong() = -1L
    }

    @Test fun gatewayTimeoutRetriesOnlyEntitlementAndVerifiesLocation() = runBlocking<Unit> {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val waits = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val api = F1TvApi("test","0") { url ->
            val name = url.path.substringAfterLast('/')
            calls += name
            when (name) {
                "config" -> response(url,200,"{}")
                "ENTITLEMENT" -> if (calls.count { it == "ENTITLEMENT" } == 1)
                    response(url,504,"""{"errorDescription":"ACN_1007"}""")
                else response(url,200,"""{"resultObj":{"entitlementToken":"verified"}}""")
                "LOCATION" -> response(url,200,
                    """{"resultObj":{"userLocation":[{"entitlement":"PRO","groupId":7}]}}""")
                else -> error("unexpected request")
            }
        }
        api.login("test-account", LoginRecovery(pause = { waits += it }))
        assertEquals(1, calls.count { it == "config" })
        assertEquals(listOf("ENTITLEMENT","ENTITLEMENT","LOCATION"), calls.filterNot { it == "config" })
        assertEquals(listOf(600L),waits)
        assertEquals("test-account",api.ascendon)
        assertEquals("verified",api.entitlement)
        assertEquals("PRO",api.tier)
    }

    @Test fun configAndEntitlementOverlapButLocationUsesVerifiedEntitlement() = runBlocking {
        val entered = java.util.concurrent.CountDownLatch(2)
        val api = F1TvApi("test", "0") { url ->
            if (!url.path.endsWith("LOCATION")) {
                entered.countDown()
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            when (url.path.substringAfterLast('/')) {
                "config" -> response(url,200,"{}")
                "ENTITLEMENT" -> response(url,200,"""{"resultObj":{"entitlementToken":"verified"}}""")
                else -> response(url,200,"""{"resultObj":{"userLocation":[{"entitlement":"PRO","groupId":7}]}}""")
            }
        }
        api.login("test")
        assertEquals("PRO", api.tier)
    }

    @Test fun privateCopyWinsInterruptedMigrationAndLegacyGetsRemoved() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val old = context.getSharedPreferences("f1mv",0)
        try {
            old.edit().putString("ascendon","legacy").commit()
            assertEquals("legacy",TokenStore.load(context))
            assertFalse(old.contains("ascendon"))
            old.edit().putString("ascendon","obsolete").commit()
            TokenStore.save(context,"new")
            assertEquals("new",TokenStore.load(context))
            assertFalse(old.contains("ascendon"))
        } finally { TokenStore.clear(context) }
    }

    @Test fun failedConcurrentReadsShareTwoRetriesAcrossStages() = runBlocking {
        val waits = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        val recovery = LoginRecovery(pause = { waits += it; yield() })
        listOf(LoginRecovery.Stage.CONFIG, LoginRecovery.Stage.ENTITLEMENT).map { stage ->
            async(Dispatchers.IO) {
                val outcome = runCatching { recovery.read<Unit>(stage) {
                    attempts.incrementAndGet()
                    throw java.net.SocketTimeoutException()
                } }
                assertTrue(outcome.exceptionOrNull() is java.net.SocketTimeoutException)
            }
        }.awaitAll()
        assertEquals(4, attempts.get())
        assertEquals(listOf(600L,1800L), waits.sorted())
    }

    @Test fun persistentLocationFailureNeverPublishesPartialAccount() = runBlocking<Unit> {
        val waits = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val api = F1TvApi("test","0") { url ->
            when (url.path.substringAfterLast('/')) {
                "config" -> response(url,200,"{}")
                "ENTITLEMENT" -> response(url,200,"""{"resultObj":{"entitlementToken":"verified"}}""")
                else -> response(url,504,"""{"errorDescription":"ACN_1007"}""")
            }
        }
        val error = runCatching { api.login("test",LoginRecovery(pause = { waits += it })) }.exceptionOrNull()
        assertEquals(504,(error as F1TvHttpException).status)
        assertEquals(listOf(600L,1800L),waits)
        assertNull(api.ascendon)
        assertNull(api.entitlement)
    }

    @Test fun noRetryOfDeniedRateLimitedOrMalformedResults() = runBlocking<Unit> {
        for (status in listOf(401,403,429,200)) {
            var requests = 0
            val api = F1TvApi("test","0") { url ->
                if (url.path.endsWith("/config")) response(url,200,"{}")
                else {
                    requests++
                    response(url,status,"""{"resultObj":{"entitlementToken":null}}""")
                }
            }
            val result = runCatching { api.login("test",LoginRecovery(pause = { fail() })) }
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals(1,requests)
            assertNull(api.ascendon)
        }
        assertFalse(LoginRecovery.message(IOException("secret")).contains("secret"))
    }

    @Test fun cancelDuringBackoffStopsAllFurtherReads() = runBlocking<Unit> {
        val entered = CompletableDeferred<Unit>()
        var calls = 0
        val job = launch {
            LoginRecovery(pause = { entered.complete(Unit); awaitCancellation() }).read<Unit>(
                LoginRecovery.Stage.ENTITLEMENT) {
                calls++
                throw java.net.SocketTimeoutException()
            }
        }
        withTimeout(2000) { entered.await() }
        job.cancelAndJoin()
        assertEquals(1,calls)
    }

    @Test fun invalidCookieCannotCompleteBrowserLogin() {
        for (value in listOf("null","123","true","{}","\"null\"","\"   \"")) {
            assertNull(LoginCookie.parseToken("""login-session={"data":{"subscriptionToken":$value}}"""))
        }
    }
}
