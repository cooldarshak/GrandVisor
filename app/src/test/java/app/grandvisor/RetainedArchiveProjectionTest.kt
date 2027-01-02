package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class RetainedArchiveProjectionTest {

    @Test fun wideLayoutCanHideTilesImmediatelyAndKeepsUndoBounded() {
        fun hide(visible: Int, reserve: Long) = RetainedArchiveProjection.adaptiveRetention(
            100, null, reserve, 1f, 0, 10, visible, emptyList(), emptyList())?.retireAtMs
        assertEquals(100L, hide(7, 20_000))
        assertEquals(100L, hide(9, 11_999))
        assertTrue(requireNotNull(hide(8, 20_000)) > 100)
        assertNull(hide(9, -1))
    }

    @Test fun doNotSleepAcrossNearRetirementCut() {
        assertEquals(0L,RetainedArchiveProjection.dispatchGraceMs(20,1,10000,false,1f,false,450))
        assertEquals(130L,RetainedArchiveProjection.dispatchGraceMs(20,1,10000,false,1f,false,1800))
        assertEquals(0L, RetainedArchiveProjection.dispatchGraceMs(20,1,18485,false,1f,false,1364,560))
        assertEquals(130L, RetainedArchiveProjection.dispatchGraceMs(20,1,18485,false,1f,false,1364,100))
    }

    @Test fun everyHostAndAudioRemovalKeepsOnlyARealSurvivor() {
        for (count in 1..8) {
            val ids = (1..count).toList()
            for (host in ids) for (audio in ids) for (mask in 0 until (1 shl count)) {
                val removed = ids.filter { mask and (1 shl (it-1)) != 0 }.toSet()
                val survivors = ids - removed
                val expected = listOf(host,audio).firstOrNull { it in survivors } ?: survivors.firstOrNull()
                assertEquals(expected,RetainedArchiveProjection.survivingHost(host,audio,ids,removed))
            }
        }
        assertNull(RetainedArchiveProjection.survivingHost(1,1,listOf(1,1),setOf(1)))
    }

    @Test fun hostCannotInheritUnrelatedOrProtectedOrdinaryMedia() {
        val old=PlayInfo("https://a.test/main.m3u8",null,"HLS",profileLabel="main")
        val next=old.copy(url="https://a.test/driver.m3u8",profileLabel="driver")
        fun accepts(feed:PlayInfo)=RetainedArchiveProjection.compatibleRestore(old,feed,listOf("main","driver"))
        assertTrue(accepts(next))
        assertFalse(accepts(old))
        assertFalse(accepts(next.copy(licenseUrl="https://a.test/licence")))
        assertFalse(accepts(next.copy(profileGroup="other")))
        assertFalse(accepts(next.copy(profileLabel="other")))
        assertFalse(accepts(next.copy(url="file:///wrong")))
    }

    @Test fun directorCanRetireAtCriticalThermalWithoutParkingMoreWork() {
        fun retire(visible: Int = 2, outgoing: Int = 1, enabled: Boolean = true, speed: Float = 1f) =
            RetainedArchiveProjection.adaptiveRetention(
                100L, null, 30_483L, speed, 4, 3, visible, emptyList(), emptyList(),
                outgoingCount = outgoing, retireWithoutUndo = enabled)
        assertEquals(100L, retire()?.retireAtMs)
        assertNull(retire(enabled = false))
        assertNull(retire(visible = 1))
        assertNull(retire(outgoing = 0))
        assertNull(retire(speed = Float.NaN))
    }

    @Test fun lowReserveRemovalProjectsNowWithoutExtendingUndo() {
        fun remove(thermal:Int, speed:Float=1f) = RetainedArchiveProjection.adaptiveRetention(
            100L,null,3737L,speed,thermal,8,4,emptyList(),emptyList())
        assertEquals(100L,remove(0)?.retireAtMs)
        assertEquals(100L,remove(3)?.retireAtMs)
        assertNull(remove(4))
        for (speed in listOf(.25f,.5f,1.5f,2f)) {
            assertEquals(100L,remove(0,speed)?.retireAtMs)
            assertEquals(100L,RetainedArchiveProjection.adaptiveRetention(
                100L,null,20_000L,speed,0,8,4,emptyList(),emptyList())?.retireAtMs)
        }
        for (invalid in listOf(0f,Float.NaN,3f)) assertNull(remove(0,invalid))
    }

    @Test fun programmeBudgetSurvivesPlaybackInterruptionsWithoutResetting() {
        val wait = RetainedArchiveProjection.AudioWait()
        assertFalse(wait.expired(10))
        assertFalse(wait.expired(2010))
        wait.suspendClock()
        assertFalse(wait.expired(62010))
        assertFalse(wait.expired(62400))
        wait.suspendClock()
        assertFalse(wait.expired(100000))
        assertFalse(wait.expired(100109))
        assertTrue(wait.expired(100110))
    }

    @Test fun relayoutKeepsExactCameraAndQualityAndNeverExposesStaleControls() {
        val ids = listOf(1 to "main",2 to "nor",3 to "ver")
        val atlas = InstalledClearTileBinding(ids.map { it.second },ids)
        for (height in listOf(1080,540,1080)) for (layout in listOf(ids.take(2),ids.take(2).reversed())) {
            val feeds = layout.map { (id,label) -> RetainedArchiveProjection.Feed(id,label,height,height) }
            assertTrue(RetainedArchiveProjection.admitted(atlas,3,feeds,height,height))
            assertFalse(RetainedArchiveProjection.admitted(atlas,3,
                feeds.map { it.copy(actualHeight=if (height==540) 1080 else 540) },height,height))
            for (pipVisible in listOf(false,true)) for (submitted in listOf(false,true)) {
                assertEquals(pipVisible && submitted,
                    viewerTileControlVisible(false,pipVisible,true,submitted,false,false,false))
                assertFalse(viewerTileControlVisible(true,pipVisible,true,submitted,false,false,false))
            }
        }
    }

    @Test fun onlySingleSurvivorsShortenTheBurstAndNeverExtendIt() {
        assertEquals(1000L,RetainedArchiveProjection.retirementDeadline(1000,9000,1))
        assertEquals(980L,RetainedArchiveProjection.retirementDeadline(1000,980,1))
        assertEquals(9000L,RetainedArchiveProjection.retirementDeadline(1000,9000,2))
        assertNull(RetainedArchiveProjection.retirementDeadline(1000,null,1))
    }

    private val binding = InstalledClearTileBinding(
        listOf("main", "one", "two", "three"),
        listOf(1 to "main", 2 to "one", 3 to "two", 4 to "three")
    )
    private val main = RetainedArchiveProjection.Feed(1, "main", 0, 1080)
    private val one = RetainedArchiveProjection.Feed(2, "one", 0, 1080)

    @Test fun build8Readd11RestoresTheStillInstalledCameraAfterTheOneSecondWindow() {
        val labels = listOf("channel-1033", "channel-1016")
        val installed = InstalledClearTileBinding(labels, listOf(1 to labels[0], 2 to labels[1]))
        val programme = RetainedArchiveProjection.Feed(1, labels[0], 1080, 1080)
        val camera = RetainedArchiveProjection.Feed(2, labels[1], 540, 540)
        val remove = 820_464_915L
        val prior = checkNotNull(RetainedArchiveProjection.adaptiveRetention(
            remove, null, 5_710, 1f, 0, 2, 1, emptyList(), emptyList()))
        val expiry = checkNotNull(prior.retireAtMs)
        assertEquals(remove + 1_000, expiry)
        val readd = 820_465_982L
        assertNull(RetainedArchiveProjection.undoDeadline(readd, expiry, 16_159, 1f, 0, 2))
        fun restore(now: Long, feed: RetainedArchiveProjection.Feed, binding: InstalledClearTileBinding = installed)
            : RetainedArchiveProjection.Retention? {
            val selected = listOf(programme, feed)
            if (!RetainedArchiveProjection.admitted(binding, 2, selected, 1080, 1080, restoring=true)) return null
            return RetainedArchiveProjection.adaptiveRetention(
                now, expiry, 16_159, 1f, 0, 2, selected.size, listOf(2), listOf(feed.tileId))
        }
        for (instant in listOf(expiry-1, expiry, readd, readd+3, readd+8_000)) {
            assertNull(checkNotNull(restore(instant, camera)).retireAtMs)
        }
        assertNull(restore(readd, camera.copy(requestedHeight=1080)))
        assertNull(restore(readd, camera.copy(tileId=3)))
        assertNull(restore(readd, camera.copy(label="channel-1009")))
        val retired = InstalledClearTileBinding(labels.take(1), listOf(1 to labels[0]))
        assertNull(restore(readd, camera, retired))
        // A new removal after a full restore owns a new bounded timer.
        val next = RetainedArchiveProjection.adaptiveRetention(
            readd+100, null, 16_159, 1f, 0, 2, 1, emptyList(), emptyList())
        assertEquals(readd + 100 + RetainedArchiveProjection.UNDO_MS, next?.retireAtMs)
    }

    @Test fun lateRestoreCannotLeaveAnExpiredHiddenWindowOrInventAnIdentity() {
        fun decide(now: Long, visible: Int, hidden: List<Int>, restored: List<Int>, deadline: Long? = 1000L) =
            RetainedArchiveProjection.adaptiveRetention(now, deadline, 16_159, 1f, 0, 4, visible, hidden, restored)
        assertEquals(1000L, decide(999, 3, listOf(2,3), listOf(3))?.retireAtMs)
        assertNull(decide(1000, 3, listOf(2,3), listOf(3)))
        assertNull(decide(1067, 3, listOf(3), listOf(3))) // exchange hides a different tile
        assertEquals(1067L,decide(1067, 2, listOf(3), emptyList())?.retireAtMs)
        assertNull(decide(1067, 3, listOf(3), emptyList()))
        assertNull(decide(1067, 4, listOf(2,3), listOf(2)))
        assertNull(decide(1067, 4, listOf(2,3), listOf(2,2)))
        assertNull(decide(1067, 4, listOf(2,3), listOf(2,4)))
        assertNull(decide(1067, 4, listOf(2,3), listOf(2,3), deadline=null))
        assertNull(decide(1067, 4, emptyList(), emptyList()))
        assertNull(checkNotNull(decide(1067, 4, listOf(2,3), listOf(3,2))).retireAtMs)
    }

    @Test fun verifiedMovingSubsetCanRestoreWithoutExtendingOrTradingExpiredSlots() {
        for (size in 3..8) {
            val hidden = (1 until size).toList()
            for (mask in 1 until (1 shl hidden.size)-1) {
                val reveal=hidden.filter { mask and (1 shl (it-1)) != 0 }
                fun deadline(visible:Int,verified:Boolean) = RetainedArchiveProjection.adaptiveRetention(
                    101,100,12_000,1f,0,size,visible,hidden,reveal,verified)
                assertEquals(100L,deadline(reveal.size+1,true)?.retireAtMs)
                assertNull(deadline(reveal.size,true))
                assertNull(deadline(reveal.size+1,false))
            }
        }
    }

    @Test fun onlyFullRestoresCanOutliveTheTimerForEveryInstalledCameraCount() {
        for (count in 2..8) {
            val auxiliary = (1 until count).toList()
            val prior = checkNotNull(RetainedArchiveProjection.adaptiveRetention(
                0, null, 16_000, 1f, 0, count, 1, emptyList(), emptyList()))
            val deadline = checkNotNull(prior.retireAtMs)
            for (mask in 1 until (1 shl auxiliary.size)) {
                val restore = auxiliary.filter { mask and (1 shl (it - 1)) != 0 }
                fun edit(time: Long) = RetainedArchiveProjection.adaptiveRetention(
                    time, deadline, 16_000, 1f, 0, count, 1 + restore.size, auxiliary, restore)
                val early = checkNotNull(edit(deadline - 1))
                if (restore.size == auxiliary.size) {
                    assertNull(early.retireAtMs)
                    assertNull(checkNotNull(edit(deadline + 1)).retireAtMs)
                } else {
                    assertEquals(deadline, early.retireAtMs)
                    assertNull(edit(deadline + 1))
                }
            }
        }
    }

    @Test fun s22BurstCanUndoButRepeatedTapsCannotExtendTheDeadline() {
        fun deadline(now:Long, prior:Long?=null, buffered:Long=12_000, speed:Float=1f,
                     thermal:Int=1, sources:Int=4) =
            RetainedArchiveProjection.undoDeadline(now,prior,buffered,speed,thermal,sources)
        val expiry = deadline(0)
        assertEquals(8_000L,expiry)
        for (tap in listOf(710L,1426L,7107L)) assertEquals(expiry,deadline(tap,expiry,12000L-tap))
        assertNull(deadline(8000,expiry))
        assertEquals(7_000L,deadline(0,buffered=11999))
        assertNull(deadline(0,buffered=4999))
        assertEquals(1_000L,deadline(0,buffered=5000))
        assertNull(deadline(100,1000,buffered=4899))
        assertEquals(1000L,deadline(100,1000,buffered=20000))
        assertNull(deadline(0,buffered=Long.MIN_VALUE))
        assertNull(deadline(0,speed=2f))
        assertNull(deadline(0,thermal=3))
        for (count in 9..10) {
            assertEquals(3_000L,deadline(0,sources=count))
            assertNull(deadline(0,buffered=11_999,sources=count))
        }
        assertNull(deadline(0,sources=11))
        val large = deadline(0,sources=8)
        assertEquals(3_000L,large)
        assertEquals(large,deadline(2100,large,sources=8))
        assertNull(deadline(3000,large,sources=8))
        assertEquals(2_000L,deadline(0,buffered=6999,sources=8))
    }

    @Test fun s22ReplacementRestoresHidden1016In1009SlotWithoutRelabelling() {
        val labels = listOf("1033","1009","1016","1011","1005")
        val installed = InstalledClearTileBinding(labels,labels.mapIndexed { i,label -> i+1 to label })
        val visible = listOf(1,2)
        val hidden = listOf(4,3,5)
        fun slot(ids:List<Int>,old:Int=2,next:Int=3) =
            RetainedArchiveProjection.exchangeSlot(visible,ids,old,next,5)
        assertEquals(1,slot(hidden))
        assertNull(slot(hidden,old=4))
        assertNull(slot(hidden,next=2))
        assertNull(slot(listOf(3,3,5)))
        assertNull(slot(listOf(3,2,5)))
        assertNull(slot(listOf(3,5)))
        val programme = RetainedArchiveProjection.Feed(1,"1033",1080,1080)
        val incoming = RetainedArchiveProjection.Feed(3,"1016",540,540)
        fun accept(feed:RetainedArchiveProjection.Feed) = RetainedArchiveProjection.admitted(
            installed,5,listOf(programme,feed),540,540,restoring=true,maximumHidden=4)
        assertTrue(accept(incoming))
        assertFalse(accept(incoming.copy(tileId=2)))
        assertFalse(accept(incoming.copy(requestedHeight=1080)))
    }

    @Test fun admitsExactMappedSubsetWithoutRenditionChange() {
        assertTrue(RetainedArchiveProjection.admitted(binding, 4, listOf(main, one), 1080, 1080))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, listOf(main, one), 540, 1080))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, listOf(main, one.copy(actualHeight = null)), 1080, 1080))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, listOf(main, one.copy(requestedHeight = 720)), 1080, 1080))
    }

    @Test fun readditionCanUseAllInstalledWindowsButStillRequiresExactIdentityAndQuality() {
        val all = listOf(main, one, one.copy(tileId = 3, label = "two"), one.copy(tileId = 4, label = "three"))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, all, 1080, 1080))
        assertTrue(RetainedArchiveProjection.admitted(binding, 4, all, 1080, 1080, restoring = true))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, all, 1080, 720, restoring = true))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, all.dropLast(1) + all.first(), 1080, 1080, restoring = true))
    }

    @Test fun rejectsRelabelingSingleFeedAndExcessHiddenSources() {
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, listOf(main, one.copy(label = "two")), 1080, 1080))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, listOf(main, main), 1080, 1080))
        assertFalse(RetainedArchiveProjection.admitted(binding, 4, listOf(main), 1080, 1080))
        assertFalse(RetainedArchiveProjection.admitted(binding, 5, listOf(main, one), 1080, 1080))
    }

    @Test fun fixedAtlasCanHideAndRestoreOneCameraWithoutAnAtlasChange() {
        val fixed = InstalledClearTileBinding(listOf("main", "one"), listOf(1 to "main", 2 to "one"))
        assertTrue(RetainedArchiveProjection.admitted(fixed, 2, listOf(main), 1080, 1080, allowSingle = true))
        assertFalse(RetainedArchiveProjection.admitted(fixed, 2, listOf(main), 1080, 540, allowSingle = true))
        assertTrue(RetainedArchiveProjection.admitted(fixed, 2, listOf(main, one), 1080, 1080,
            restoring = true, allowSingle = true))
    }

    @Test fun fixedEightCameraAtlasCanHideBackToProgrammeAndRestoreAllDecodedCameras() {
        val names = (1..8).map { "camera-$it" }
        val binding = InstalledClearTileBinding(names,names.mapIndexed { index,name -> (index+1) to name })
        val all = names.mapIndexed { index,name -> RetainedArchiveProjection.Feed(index+1,name,0,540) }
        assertFalse(RetainedArchiveProjection.admitted(binding,8,all.take(1),540,540,allowSingle=true))
        assertTrue(RetainedArchiveProjection.admitted(binding,8,all.take(1),540,540,allowSingle=true,maximumHidden=7))
        assertTrue(RetainedArchiveProjection.admitted(binding,8,all,540,540,restoring=true,allowSingle=true,maximumHidden=7))
        assertFalse(RetainedArchiveProjection.admitted(binding,8,all.take(1),540,1080,allowSingle=true,maximumHidden=7))
    }
}
