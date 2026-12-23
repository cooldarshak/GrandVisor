package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.BoundedArchiveFragmentCache
import app.grandvisor.tiled.FiniteArchiveMetadataReuse
import org.junit.Assert.*
import org.junit.Test

class PlanA401Candidate25Test {
    private fun key(number:Int) = FiniteArchiveMetadataReuse.FragmentKey("v$number",0,1,"init",
        number * 5_760_000L,5_760_000L,0)

    @Test fun build25KeepsPlayingGroupWhileDownloadsRunEightAhead() {
        var now=0L
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=owner.scope("ua","account","access")
        val ticket=scope.fragmentTicket()!!
        fun store(n:Int) = scope.rememberReplayFragment(key(n),byteArrayOf(1),60_000,4,ticket,"wifi",false)
        scope.playbackPosition(key(222).startUs)
        listOf(222,223,224,225,226,227,228,229,230).forEach { assertTrue(store(it)) }
        assertNotNull(scope.fragment(key(222),4,"wifi"))
        assertNotNull(scope.fragment(key(223),4,"wifi"))
        assertNull(scope.fragment(key(225),4,"wifi"))
        assertTrue(scope.retainedBytes() <= 4L)
        now=43_000L
        assertNull(scope.fragment(key(222),4,"mobile"))
        assertNotNull(scope.fragment(key(222),4,"wifi"))
        now=60_001L
        assertNull(scope.fragment(key(222),4,"wifi"))
    }

    @Test fun pickerReclaimsOnlyDistantUnreservedSameNetworkMedia() {
        var now=0L
        val owner=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=owner.scope("ua","account","access")
        val ticket=scope.fragmentTicket()!!
        scope.playbackPosition(key(222).startUs)
        for (n in listOf(222,223,230))
            assertTrue(scope.rememberReplayFragment(key(n),byteArrayOf(1),10_000,3,ticket,"wifi",false))
        val (warm,receipt) = scope.withWarmReceipt()
        val picker=key(222).copy(uri="new-camera")
        assertFalse(warm.canPreparePicker(picker,3,"mobile"))
        now=2_001
        assertFalse(warm.canPreparePicker(picker,3,"wifi"))
        scope.playbackPosition(key(222).startUs)
        assertTrue(warm.canPreparePicker(picker,3,"wifi"))
        assertTrue(warm.rememberPickerFragment(picker,byteArrayOf(2),3_000,3,ticket,"wifi"))
        assertNotNull(scope.fragment(key(222),3,"wifi"))
        assertNotNull(scope.fragment(key(223),3,"wifi"))
        assertNull(scope.fragment(key(230),3,"wifi"))
        assertEquals(3L,scope.retainedBytes())
        assertEquals(1,receipt.residentFragments("wifi"))
        assertEquals(0,receipt.residentFragments("mobile"))
        now += 3001
        assertEquals(1,receipt.preparedFragments())
        assertEquals(0,receipt.residentFragments("wifi"))
    }

    @Test fun forecastsUseActualMissingLanesAndReserve() {
        with(ArchiveCameraChange) {
            assertEquals(0L,forecastMs(4,4,1,3500))
            assertEquals(1500L,forecastMs(4,0,4,0))
            assertEquals(1700L,forecastMs(4,3,1,1600))
            assertEquals(3300L,forecastMs(8,4,2,1600))
            assertEquals(4,editingWorkers(6,7588,0,8))
            assertEquals(2,editingWorkers(2,7588,0,8))
            assertEquals(1,editingWorkers(6,3200,0,8))
            assertEquals(1,editingWorkers(6,7588,3,8))
            assertFalse(unread(1_920_000,1_860_000))
            assertTrue(unread(1_920_000,1_859_999))
        }
        assertEquals(1600L, PickerWarmSelectionPolicy.forecastMs(0,1f,true,2600))
        assertEquals(0L, PickerWarmSelectionPolicy.forecastMs(0,1f,false,2600))
    }

    @Test fun rewindReservationFollowsViewerInsteadOfLastDownloadedParent() {
        val cache=BoundedArchiveFragmentCache(maxEntries=3,maxBytes=16)
        for (group in listOf(231,232,237,238)) {
            cache.put(group,byteArrayOf(1))
            cache.readLease(group)!!.use { cache.completeLocalDelivery(group,it,0,true,231) }
        }
        assertTrue(cache.contains(231))
        assertTrue(cache.contains(232))
        assertFalse(cache.contains(237))
        cache.retirePlayed(232,0)
        assertFalse(cache.contains(231))
        cache.clear()
        assertEquals(0,cache.size)
    }

    @Test fun failedReadBytesAndRejectedHandoffsAreAttributed() {
        val trace=A4SwitchTiming(0) { 2_000_000 }
        trace.Read(A4SwitchTiming.Role.VIDEO,222,0).apply { received(2048); finish(null) }
        trace.forecast(222,3,4,4,1800,900,true)
        trace.miss(1_920_000,1_910_000,"RENDERER_ADVANCED")
        val data=trace.snapshot()
        assertEquals(2048L,data.getJSONArray("reads").getJSONObject(0).getLong("discardedBodyBytes"))
        assertEquals(3,data.getJSONArray("forecasts").getJSONObject(0).getInt("readyLanes"))
        assertEquals("RENDERER_ADVANCED",data.getJSONArray("missedCuts").getJSONObject(0).getString("reason"))
        assertEquals(0,data.getInt("dropped"))
    }
}
