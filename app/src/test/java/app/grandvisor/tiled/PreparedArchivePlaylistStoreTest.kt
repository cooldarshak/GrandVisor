package app.grandvisor.tiled

import android.net.Uri
import androidx.media3.datasource.DataSpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PreparedArchivePlaylistStoreTest {
    private val primary = Uri.parse("https://fixture.invalid/programme.m3u8")
    private val spec = DataSpec(primary)

    @Test fun elapsedValidationTimeAndExactScopeControlReuse() {
        var now = 100L
        var scope: Any? = "network-A/auth-A/trial-A"
        val store = PreparedArchivePlaylistStore({ now }, { scope })
        val acquisition = store.acquisitionScope()
        val bytes = byteArrayOf(1, 2, 3)
        now = 120
        assertEquals(PreparedArchivePlaylistStore.Admission.STAGED, store.remember(primary, bytes, 135, acquisition))
        bytes.fill(0)
        assertArrayEquals(byteArrayOf(1,2,3), store.lookup(spec).bytes)
        now = 135
        assertEquals(PreparedArchivePlaylistStore.Result.EXPIRED, store.lookup(spec).result)
        assertEquals(PreparedArchivePlaylistStore.Admission.NO_FRESHNESS, store.remember(primary, bytes, 134, acquisition))
        store.remember(primary, bytes, 200, acquisition)
        scope = "network-B/auth-A/trial-A"
        assertEquals(PreparedArchivePlaylistStore.Result.SCOPE_CHANGED, store.lookup(spec).result)
        assertEquals(PreparedArchivePlaylistStore.Admission.SCOPE_CHANGED, store.remember(primary, bytes, 200, acquisition))
        val current = store.acquisitionScope()
        store.remember(primary, bytes, 200, current)
        scope = null
        assertEquals(PreparedArchivePlaylistStore.Result.SCOPE_UNAVAILABLE, store.lookup(spec).result)
        assertEquals(PreparedArchivePlaylistStore.Admission.SCOPE_UNAVAILABLE, store.remember(primary, bytes, 200, null))
        store.close()
        assertEquals(PreparedArchivePlaylistStore.Result.CLOSED, store.lookup(spec).result)
    }

    @Test fun optionalDiscoveryCannotDisplacePrimaryAndDifferentRequestsUseOrigin() {
        val store = PreparedArchivePlaylistStore({ 1L }, { "same" })
        store.prefer(primary)
        store.remember(primary, byteArrayOf(3), 100, "same")
        repeat(32) { n ->
            store.remember(Uri.parse("https://fixture.invalid/alternate-$n.m3u8"), byteArrayOf(7), 100, "same")
        }
        assertEquals(PreparedArchivePlaylistStore.Result.HIT, store.lookup(spec).result)
        assertEquals(PreparedArchivePlaylistStore.Result.NOT_STAGED, store.lookup(DataSpec(Uri.parse("https://fixture.invalid/programme.m3u8?v=2"))).result)
        assertEquals(PreparedArchivePlaylistStore.Result.UNSUPPORTED_REQUEST,
            store.lookup(spec.buildUpon().setPosition(1).build()).result)
        assertEquals(PreparedArchivePlaylistStore.Result.UNSUPPORTED_REQUEST,
            store.lookup(spec.buildUpon().setHttpRequestHeaders(mapOf("X-Fixture" to "alternate")).build()).result)
        store.close()
    }
}
