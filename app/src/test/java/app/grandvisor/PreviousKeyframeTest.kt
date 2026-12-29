package app.grandvisor

import app.grandvisor.tiled.ArchiveVideoSplice
import app.grandvisor.tiled.HevcCatchUpProof
import org.junit.Assert.*
import org.junit.Test

class PreviousKeyframeTest {
    private val base=5_760_000L
    private val offset=1_000_000_000_000L
    private val samples=buildList {
        add(0)
        for(i in 3..93 step 3) {add(i);add(i-2);add(i-1)}
        add(95)
        add(94)
    }.mapIndexed { i,t -> HevcCatchUpProof.Sample(6*i,6,t,t%3==0 || t==95) }
    private val fragment=ByteArray(96*6) { if(it%6==3) 2 else 0 }
    private val sets=listOf(byteArrayOf(64,1),byteArrayOf(66,1),byteArrayOf(68,1))
    private val data=requireNotNull(RecoveryPictures.build(base,fragment,samples,sets))

    @Test fun ordinaryRecoveryRequiresOneHealthyOwnedProgrammeForBothOrigins() {
        for (director in listOf(false, true)) {
            fun edit(owned: Boolean = true, advancing: Boolean = true, decoders: Int = 1,
                     buffer: Long = 8_000L, pressure: Boolean = false, speed: Float = 1f) =
                recoveryEdit(false, director, owned, advancing, decoders, buffer, pressure, speed)
            assertEquals(if (director) RecoveryEdit.DIRECTOR else RecoveryEdit.MANUAL, edit())
            assertNull(edit(owned = false))
            assertNull(edit(advancing = false))
            assertNull(edit(decoders = 0))
            assertNull(edit(decoders = 2))
            assertNull(edit(buffer = 7_999L))
            assertNull(edit(pressure = true))
            assertNull(edit(speed = 2f))
        }
        val before = mapOf("main" to (1920 to 1080), "lawson" to (480 to 270))
        val after = before + ("albon" to (480 to 270))
        assertTrue(sameProgrammeAddition(before, after, "main"))
        assertFalse(sameProgrammeAddition(before, after, "albon"))
        assertFalse(sameProgrammeAddition(before, after + ("main" to (640 to 360)), "main"))
        assertFalse(sameProgrammeAddition(before, after + ("gasly" to (480 to 270)), "main"))
        assertFalse(sameProgrammeAddition(before, after - "lawson", "main"))
    }

    @Test fun shorterProvedChainsMustStillFitDecodedCover() {
        assertFalse(RecoveryPictures.canFinish(160_000, 43, 195.5))
        assertTrue(RecoveryPictures.canFinish(160_000, 15, 195.5))
        assertFalse(RecoveryPictures.canFinish(160_000, 28, 260.66))
        assertTrue(RecoveryPictures.canFinish(180_000, 28, 260.66))
        assertFalse(RecoveryPictures.canFinish(240_000, 82, 260.66))
    }

    @Test fun directorPairPreservesAllExistingDimensionsThroughEightFeeds() {
        val six = (0 until 6).associate { "feed$it" to if (it == 0) 1920 to 1080 else 480 to 270 }
        val eight = six + mapOf("stroll" to (480 to 270), "bottas" to (480 to 270))
        assertTrue(sameProgrammeAddition(six, eight, "feed0", director = true))
        assertFalse(sameProgrammeAddition(six, eight, "feed0"))
        assertFalse(sameProgrammeAddition(six, eight + ("feed0" to (960 to 540)), "feed0", director = true))
        assertFalse(sameProgrammeAddition(six, eight - "feed2" + ("new" to (480 to 270)), "feed0", director = true))
        val extra = "extra" to (480 to 270)
        assertFalse(sameProgrammeAddition(six + extra, eight + extra, "feed0", director = true))
        assertFalse(sameProgrammeAddition(six, eight + extra, "feed0", director = true))
    }

    @Test fun onlyAnUnreleasedContiguousRenderedOutputAddsDecodedHeadroom() {
        val held = RendererHeldPicture()
        val first = base + 40_000L
        assertFalse(held.extendsQueue(base, first))
        held.acquired(12, base + 20_000L)
        assertTrue(held.extendsQueue(base, first))
        assertFalse(held.extendsQueue(base + 20_001L, first))
        assertFalse(held.extendsQueue(base, first + 1L))
        assertFalse(held.extendsQueue(base, first + 20_000L))
        assertFalse(RecoveryPictures.canFinish(180_000L, 26, 195.5))
        assertTrue(RecoveryPictures.canFinish(200_000L, 26, 195.5))
        held.released(11)
        assertTrue(held.extendsQueue(base, first))
        held.released(12)
        assertFalse(held.extendsQueue(base, first))
        held.acquired(10, base + 20_000L)
        held.clear()
        assertFalse(held.extendsQueue(base, first))
    }

    @Test fun ordinaryRecoveryCapsTheUnqueuedPrefixOnlyWhileHealthy() {
        val window = ArchiveCameraReadAhead()
        fun sample(now: Long, read: Long, recovery: Boolean = true): Boolean {
            window.begin(now, now, 2_000L, true, read, 2_700_000L, recovery = recovery)
            return window.deferInput()
        }
        assertFalse(sample(1_000_000L, 1_600_000L))
        window.output(1_000_000L)
        assertFalse(sample(1_010_000L, 1_600_000L, recovery = false))
        assertTrue(sample(1_020_000L, 1_600_000L))
        assertFalse(sample(1_030_000L, 1_320_000L))
        assertFalse(sample(1_080_000L, 1_600_000L))
        window.reset()
        assertFalse(sample(1_090_000L, 1_600_000L))
    }

    @Test fun everyPossibleCutRequiresAllPrecedingPresentationTicks() {
        val journal=PictureHistory()
        repeat(300) {journal.add(offset+base-20_000)}
        var count=0
        for(n in 1 until 96) {
            journal.add(offset+base+20_000L*samples[n-1].ptsTick)
            val prefix=journal.prefix(data,offset)
            if(samples.take(n).map { it.ptsTick }.sorted()==(0 until n).toList()) {
                assertEquals(n,prefix)
                count++
                val keep=data.prefix(n)
                assertEquals(0,keep.first())
                assertEquals((0 until n).filter { samples[it].keep }, keep)
            } else assertNull(prefix)
        }
        assertEquals(32,count)
        journal.clear()
        assertNull(journal.prefix(data,offset))
    }

    @Test fun mismatchedOffsetGapsAndDuplicatesDecline() {
        val journal=PictureHistory()
        for(i in listOf(0,3,1,1))journal.add(base+20_000L*i)
        assertNull(journal.prefix(data,0))
        assertNull(journal.prefix(data,offset))
        assertFalse(data.closedPrefix(2))
        assertFalse(data.closedPrefix(3))
        assertTrue(data.closedPrefix(4))
        assertNull(RecoveryPictures.build(base,fragment,samples.drop(1),sets))
        assertNull(RecoveryPictures.build(base,fragment.copyOf(560),samples,sets))
        assertNull(RecoveryPictures.build(base,fragment,samples.toMutableList().also { it[7]=it[5] },sets))
    }

    @Test fun annexBHeadersOnlyOnFirstUnitAndNoMediaMutation() {
        val first=byteArrayOf(0,0,0,1,64,1,0,0,0,1,66,1,0,0,0,1,68,1,0,0,0,1,0,0)
        assertArrayEquals(first,data.units[0])
        assertArrayEquals(byteArrayOf(0,0,0,1,0,0),data.units[1])
        assertEquals(2,fragment[3].toInt())
        val small=ByteArray(96*5) { if(it%5==2) 2 else 0 }
        val compact=samples.mapIndexed { i,v->v.copy(nalLengthSize=3,offset=5*i,length=5) }
        val compactData=requireNotNull(RecoveryPictures.build(base,small,compact,sets))
        assertArrayEquals(first,compactData.units[0])
    }

    @Test fun burstRequiresSpareCapacityAboveTheProgrammeRate() {
        assertFalse(RecoveryPictures.canFinish(159_999,2,500.0))
        assertFalse(RecoveryPictures.canFinish(200_000,12,50.0))
        assertFalse(RecoveryPictures.canFinish(200_000,12,Double.NaN))
        assertTrue(RecoveryPictures.canFinish(200_000,12,120.0))
        assertFalse(RecoveryPictures.canFinish(200_000,30,120.0))
    }

    @Test fun noEarlyReceiptUntilClaimedAndOpenedThenSeekUsesTheRealQueueBoundary() {
        val source=Any()
        val route=ArchiveVideoSplice<Any> { 30L }
        val cut=base+RecoveryPictures.GROUP_US
        val reveal=base+640_000
        assertTrue(route.arm(ArchiveVideoSplice.Spec(source,1,cut,cut+1_920_000L,setOf(0),adaptive=true,internalCut=true)))
        assertFalse(route.allowCatchUp(source,cut,reveal))
        assertSame(source,route.claimBoundary(1,cut,base))
        assertFalse(route.allowCatchUp(source,cut,reveal))
        route.opened(source,1,31L)
        assertFalse(route.allowCatchUp(Any(),cut,reveal))
        assertFalse(route.allowCatchUp(source,cut,cut))
        assertTrue(route.allowCatchUp(source,cut,reveal))
        assertFalse(route.allowCatchUp(source,cut,reveal-1))
        assertFalse(route.submitted(reveal-1,40L))
        assertTrue(route.submitted(reveal,40L))
        assertNotNull(route.publish(source))
        assertSame(source,route.sourceForSeekReset(reveal+1000))
        assertNull(route.sourceForSeekReset(cut+1))
    }

    @Test fun hiddenMarkersAndOutputWithoutQueueReceiptNeverCountAsCameraMotion() {
        val receipts=RecoveryReceipts(base,base+200_000)
        receipts.decoded(base)
        assertFalse(receipts.renderable(base))
        receipts.submitted(base)
        assertFalse(receipts.renderable(base))
        receipts.decoded(base)
        assertTrue(receipts.renderable(base))
        for(pts in listOf(base-20_000,base+1,base+200_000)) {
            receipts.submitted(pts)
            receipts.decoded(pts)
            assertFalse(receipts.renderable(pts))
        }
    }
}
