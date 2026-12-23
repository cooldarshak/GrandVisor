package app.grandvisor

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlanA2SelectionShadowObserverAndroidTest {
    private fun publicationReceiptCannotOverwriteAReentrantReplacement() {
        val coordinator = SelectionTransitionCoordinator<Any, Any>()
        val latest = Any()
        var replace = true
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val report = try {
            assertTrue(coordinator.enableNativeCandidate { line ->
                if (replace && line.startsWith("A3_SESSION ") && " op=4 " in line) {
                    replace = false
                    coordinator.publishInstalled(latest)
                }
            })
            coordinator.publishInstalled(Any())
            assertSame(latest, coordinator.installed)
            val permission = coordinator.reservePlaybackEffect(SelectionTransitionCoordinator.DelayedEffect.QUALITY)
            assertTrue(coordinator.claimEffect(permission))
            assertFalse(coordinator.claimEffect(permission))
            val token = coordinator.begin(latest, Any())
            assertTrue(coordinator.claimRestore(token, latest))
            assertFalse(coordinator.claimRestore(token, latest))
            coordinator.cancel(token)
            assertNull(coordinator.pending)
            assertSame(latest, coordinator.installed)
            capture.finish()
        } finally {
            capture.finish()
            coordinator.disableNativeShadow()
        }
        assertEquals(0, report.getInt("findings"))
        val publications = report.getJSONObject("operations").getJSONObject("selection.publish")
            .getJSONObject("CANDIDATE")
        assertEquals(2, publications.getInt("records"))
        assertEquals(1, publications.getInt("consumed"))
        assertEquals(0, publications.getInt("reference"))
        assertEquals(0, report.getInt("unmatchedPermissions"))
        val operations = report.getJSONObject("operations")
        // Begin/accept/cancel report the ordinary/other eligibility scope.
        // Native authority is recorded in the invoked and consumed fields.
        val cancellation = operations.getJSONObject("selection.cancel").getJSONObject("OTHER")
        assertEquals(1, cancellation.getInt("invoked"))
        assertEquals(1, cancellation.getInt("consumed"))
        assertEquals(0, cancellation.getInt("reference"))
        assertEquals(1, operations.getJSONObject("selection.restore").getJSONObject("CANDIDATE").getInt("consumed"))
        for (op in listOf("session.reserve", "session.claim"))
            assertEquals(1, operations.getJSONObject(op).getJSONObject("CANDIDATE_QUALITY").getInt("consumed"))
        assertFalse(operations.has("session.control"))
    }

    private fun ordinaryArchiveConsumesDelayedPermissionsAndCancellation() {
        val coordinator = SelectionTransitionCoordinator<Any, Any>()
        val picture = Any()
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val report = try {
            assertTrue(coordinator.enableOrdinaryCandidate {})
            coordinator.publishInstalled(picture)
            for (kind in SelectionTransitionCoordinator.DelayedEffect.entries) {
                val stale = coordinator.reservePlaybackEffect(kind)
                val current = coordinator.reservePlaybackEffect(kind)
                assertFalse(coordinator.claimEffect(stale))
                assertTrue(coordinator.claimEffect(current))
                assertFalse(coordinator.claimEffect(current))
            }
            val requested = coordinator.begin(picture, Any())
            assertTrue(coordinator.claimRestore(requested, picture))
            assertFalse(coordinator.claimRestore(requested, picture))
            coordinator.cancel(requested)
            assertFalse(coordinator.accept(requested))
            assertSame(picture, coordinator.installed)
            assertNull(coordinator.pending)
            capture.finish()
        } finally {
            capture.finish()
            coordinator.disableNativeShadow()
        }
        assertEquals(0, report.getInt("findings"))
        val operations = report.getJSONObject("operations")
        for (operation in listOf("selection.cancel", "selection.restore"))
            assertEquals(1, operations.getJSONObject(operation).getJSONObject("ORDINARY").getInt("consumed"))
        for (kind in SelectionTransitionCoordinator.DelayedEffect.entries) {
            val route = "ORDINARY_${kind.name}"
            assertEquals(2, operations.getJSONObject("session.reserve").getJSONObject(route).getInt("consumed"))
            assertEquals(1, operations.getJSONObject("session.claim").getJSONObject(route).getInt("consumed"))
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    @Test fun originRecoveryConsumesRustAdmissionOnFirstBodyRead() {
        val gate = OriginRecoveryGate(cooldownMs = 0L)
        var sequence = 0L
        val media = DataSpec(Uri.parse("https://fixture.invalid/segment.m4s"))
        val bytes = byteArrayOf(17, 18)
        fun source(upstream: DataSource, speculative: Boolean = false,
                   priority: OriginRecoveryPriority = OriginRecoveryPriority.PROGRAMME) = OriginRecoveryDataSource(
            upstream, gate, { OriginRecoveryGate.Observation(++sequence, 1L) },
            speculative = speculative, nativeAdmission = true, priority = priority)
        val failure = source(object : DataSource by ByteArrayDataSource(bytes) {
            override fun open(dataSpec: DataSpec): Long = throw SocketTimeoutException("Fixture open timeout")
        })
        val capture = checkNotNull(PlanA31OwnerTrace.beginOperations())
        val report = try {
            assertThrows(SocketTimeoutException::class.java) { failure.open(media) }
            val optional = source(ByteArrayDataSource(bytes), speculative = true)
            try {
                val blocked = assertThrows(OriginAdmissionException::class.java) { optional.open(media) }
                assertEquals(OriginAdmissionReason.SPECULATIVE_RECOVERY, blocked.reason)
                assertNull(optional.uri)
            } finally {
                optional.close()
            }
            repeat(2) {
                val programme = source(ByteArrayDataSource(bytes))
                try {
                    assertEquals(2L, programme.open(media))
                    val received = ByteArray(2)
                    assertEquals(2, programme.read(received, 0, received.size))
                    assertArrayEquals(bytes, received)
                } finally {
                    programme.close()
                }
            }
            assertThrows(SocketTimeoutException::class.java) { failure.open(media) }
            val candidate = source(ByteArrayDataSource(bytes), priority = OriginRecoveryPriority.PREPARATION)
            try {
                assertEquals(2L, candidate.open(media))
                val received = ByteArray(2)
                assertEquals(2, candidate.read(received, 0, received.size))
                assertArrayEquals(bytes, received)
            } finally {
                candidate.close()
            }
            capture.finish()
        } finally {
            failure.close()
            capture.finish()
        }
        assertEquals(0, report.getInt("findings"))
        assertEquals(0, report.getInt("unmatchedOriginProbes"))
        for (role in OriginRecoveryPriority.entries) {
            val admission = report.getJSONObject("operations").getJSONObject("origin.admit").getJSONObject(role.name)
            assertEquals(1, admission.getInt("invoked"))
            assertEquals(1, admission.getInt("consumed"))
            assertEquals(0, admission.getInt("reference"))
            assertEquals(1, report.getJSONObject("nativeOriginBodyProgressByRoute").getInt(role.name))
        }
    }

    @Test fun stoppingAndReopeningSameReplayRejectsPriorReceiptsAndSeekTargets() {
        val lines=java.util.Collections.synchronizedList(mutableListOf<String>())
        val coordinator=SelectionTransitionCoordinator<Any,Any>()
        val picture=Any()
        coordinator.publishInstalled(picture)
        val seek=ControlSeekBatch()
        val kind=SelectionTransitionCoordinator.DelayedEffect.COMMENTARY
        fun attach() {
            assertTrue(coordinator.enableNativeCandidate{lines.add(it)})
            seek.setAuthority(coordinator::reduceSeek,coordinator::disableNativeShadow)
        }
        fun stop() {
            seek.clear()
            seek.setObserver(null)
            coordinator.retireSession()
        }
        try {
            attach()
            val old=checkNotNull(coordinator.reserveEffect(kind))
            assertTrue(seek.offer(1000))
            stop()
            attach()
            val fresh=checkNotNull(coordinator.reserveEffect(kind))
            assertFalse(coordinator.claimEffect(old))
            assertTrue(coordinator.claimEffect(fresh))
            assertNull(seek.take())
            assertEquals(0L,seek.referenceDecisions)
            val token=coordinator.begin(picture,Any())
            stop()
            assertFalse(coordinator.claimRestore(token,picture))
            assertNull(coordinator.pending)
            assertSame(picture,coordinator.installed)
        } finally { coordinator.retireSession() }
        val deadline=android.os.SystemClock.elapsedRealtime()+2000
        fun closes()=synchronized(lines){lines.count{"close=CONFIRMED" in it}}
        while(closes()<2 && android.os.SystemClock.elapsedRealtime()<deadline) android.os.SystemClock.sleep(10)
        assertEquals(2,closes())
        synchronized(lines){assertFalse(lines.any{"UNQUALIFIED" in it||"UNAVAILABLE" in it})}
    }

    @Test fun authoritativeCoordinatorObservesRealNativeEventsAndKeepsOldPresentation() {
        val lines=mutableListOf<String>()
        val coordinator=SelectionTransitionCoordinator<Any,Any>()
        val old=Any()
        val first=coordinator.begin(old,Any())
        assertFalse(coordinator.enableNativeShadow{lines.add(it)})
        assertTrue(coordinator.accept(first))
        assertTrue(coordinator.enableNativeShadow{lines.add(it)})
        try {
            val a=coordinator.begin(old,Any())
            val b=coordinator.begin(old,Any())
            coordinator.cancel(a)
            assertFalse(coordinator.accept(a))
            assertTrue(coordinator.accept(b))
            assertSame(old,coordinator.installed)
            coordinator.publishInstalled(Any())
            assertTrue(lines.count{"verdict=MATCH" in it}>=7)
            assertFalse(lines.any{"UNQUALIFIED" in it})
        }finally{coordinator.disableNativeShadow()}
        assertTrue(lines.any{"close=CONFIRMED" in it})
        publicationReceiptCannotOverwriteAReentrantReplacement()
        ordinaryArchiveConsumesDelayedPermissionsAndCancellation()
    }
    @Test fun nativeCandidateAppliesSelectionAndLatestSeekBeforeKotlinEffects() {
        val lines=java.util.Collections.synchronizedList(mutableListOf<String>())
        val coordinator=SelectionTransitionCoordinator<Any,Any>()
        val installed=Any()
        coordinator.publishInstalled(installed)
        assertTrue(coordinator.enableNativeCandidate{lines.add(it)})
        try {
            val first=coordinator.begin(installed,Any())
            val second=coordinator.begin(installed,Any())
            coordinator.cancel(first)
            assertFalse(coordinator.accept(first))
            assertTrue(coordinator.accept(second))
            val afterAccept=coordinator.authority()
            coordinator.cancel(second)
            assertEquals(afterAccept,coordinator.authority())
            assertSame(installed,coordinator.installed)
            assertNull(coordinator.pending)
            val replacement=Any()
            coordinator.publishInstalled(replacement)
            assertSame(replacement,coordinator.installed)
            val seek=ControlSeekBatch()
            seek.setAuthority(coordinator::reduceSeek,coordinator::disableNativeShadow)
            assertTrue(seek.offer(-25))
            assertFalse(seek.offer(8000))
            assertEquals(8000L,seek.take())
            assertTrue(seek.offer(100))
            seek.clear()
            assertNull(seek.take())
            assertTrue(lines.count{"A3_SESSION" in it&&"verdict=AUTHORITATIVE" in it}>=6)
            assertEquals(6,lines.count{"A3_SEEK" in it&&"authority=CANDIDATE" in it&&"verdict=RESULT" in it})
            assertEquals(0L,seek.referenceDecisions)
            assertFalse(lines.any{"UNQUALIFIED" in it||"UNAVAILABLE" in it})
        } finally { coordinator.disableNativeShadow() }
        val start=android.os.SystemClock.elapsedRealtime()
        fun retired()=synchronized(lines){lines.any{"close=CONFIRMED" in it}}
        while(!retired() && android.os.SystemClock.elapsedRealtime()-start<2000){android.os.SystemClock.sleep(10)}
        assertTrue(retired())
    }
}
