package app.grandvisor

import androidx.test.ext.junit.runners.AndroidJUnit4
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
        assertEquals(1, operations.getJSONObject("selection.restore").getJSONObject("CANDIDATE").getInt("consumed"))
        for (op in listOf("session.reserve", "session.claim"))
            assertEquals(1, operations.getJSONObject(op).getJSONObject("CANDIDATE_QUALITY").getInt("consumed"))
        assertFalse(operations.has("session.control"))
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
