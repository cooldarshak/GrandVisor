package app.grandvisor.tiled

import android.net.Uri
import app.grandvisor.DefaultNetworkEpochReducer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RollingSourceHistoryTest {
    @Test fun retainedGroupRequiresExactTimelineInitGrantAndNetwork() {
        var now = 100L
        val reducer = DefaultNetworkEpochReducer()
        val network = reducer.observed(42)
        val transport = Any()
        val sameAuthority = RollingFeedAuthority("agent", "account", "entitlement", transport)
        var reserved = 0L
        fun history(authority: RollingFeedAuthority) = RollingSourceHistory(authority, { bytes ->
            reserved += bytes
            AutoCloseable { reserved -= bytes }
        }, { now }, reducer::snapshot)
        val key = RollingSourceHistory.Key("manifest", "540p", Uri.parse("https://test/media"), 10, 3,
            Uri.parse("https://test/init"), 0, 20, 6_000_000, 1_920_000, 2)
        val bytes = byteArrayOf(1, 2, 3)
        history(sameAuthority).use { incumbent ->
            history(RollingFeedAuthority("agent", "other", "entitlement", transport)).use { foreign ->
                history(sameAuthority).use { successor ->
                    incumbent.publishVerified(listOf(key to RollingSourceHistory.Body(bytes, "init", 1_000L)), network)
                    val next = key.copy(startUs = key.startUs + key.durationUs)
                    incumbent.publishVerified(listOf(next to RollingSourceHistory.Body(byteArrayOf(4), "init", 1_500L)), network)
                    bytes.fill(0)
                    foreign.inherit(incumbent)
                    assertNull(foreign.read(key))
                    successor.inherit(incumbent)
                    assertEquals(4L, reserved)
                    incumbent.close()
                    val reused = requireNotNull(successor.read(key, "init"))
                    assertArrayEquals(byteArrayOf(1, 2, 3), reused.bytes)
                    reused.bytes.fill(0)
                    assertArrayEquals(byteArrayOf(1, 2, 3), successor.read(key)?.bytes)
                    assertNull(successor.read(key, "wrong-init"))
                    assertArrayEquals(byteArrayOf(4), successor.read(next, "init")?.bytes)
                    assertNull(successor.read(next.copy(startUs = next.startUs + next.durationUs)))
                    assertNull(successor.read(key.copy(mediaOffset = 11)))
                    now = 1_000L
                    assertNull(successor.read(key))
                    now = 200L
                    reducer.observed(44)
                    assertNull(successor.read(key))
                }
            }
        }
        assertEquals(0L, reserved)
    }
}
