package app.grandvisor

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoTimeoutException
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(UnstableApi::class)
class Media3PlayerRetirementTest {
    private class Fixture(private val callbackError: PlaybackException? = null) {
        private var observer: Player.Listener? = null
        var releases = 0
            private set
        var removals = 0
            private set
        val player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "addListener" -> observer = args!![0] as Player.Listener
                "release" -> {
                    releases++
                    callbackError?.let { checkNotNull(observer).onPlayerError(it) }
                }
                "removeListener" -> {
                    assertSame(observer, args!![0])
                    observer = null
                    removals++
                }
                else -> error(method.name)
            }
            null
        } as Player
    }

    @Test fun normalReturnWithReleaseTimeoutFailsConfirmation() {
        val error = timeout(ExoTimeoutException.TIMEOUT_OPERATION_RELEASE)
        val fixture = Fixture(error)
        assertSame(error, assertThrows(PlaybackException::class.java) { fixture.player.releaseWithCodecConfirmation() })
        assertEquals(1, fixture.releases)
        assertEquals(1, fixture.removals)
    }

    @Test fun successfulReleaseAndUnrelatedTimeoutRetireNormally() {
        for (error in listOf(null, timeout(ExoTimeoutException.TIMEOUT_OPERATION_DETACH_SURFACE))) {
            val fixture = Fixture(error)
            fixture.player.releaseWithCodecConfirmation()
            assertEquals(1, fixture.releases)
            assertEquals(1, fixture.removals)
        }
    }

    private fun timeout(operation: Int) =
        object : PlaybackException("Media3 timeout", ExoTimeoutException(operation),
            PlaybackException.ERROR_CODE_TIMEOUT, Bundle.EMPTY, 0L) {}
}
