package app.grandvisor

import app.grandvisor.tiled.ArchiveVideoSplice
import app.grandvisor.tiled.HevcCatchUpProof
import org.junit.Assert.*
import org.junit.Test

class PreviousKeyframeTest {
    @Test fun directorOwnedTailFrom193CanBeReplacedOnlyWithContinuousCoverAndEnoughRate() {
        val sent = 28
        for ((lead, cover) in listOf(504696L to 320000L,475296L to 300000L,
                503262L to 320000L,477507L to 300000L)) {
            fun run(rate: Double, reserve: Long) =
                data.schedule(sent,data.prefix(sent),lead,reserve,140000L,rate)
            val fast = run(225.0,cover)
            assertEquals(RecoveryPictures.QueueDecision.REPLACE,fast.queue)
            assertTrue(sent-fast.first in 8..10)
            assertEquals(sent,run(10.0,cover).first)
            assertEquals(sent,run(225.0,240000L).first)
        }
    }

    @Test fun pendingLongPrefixGetsAtMostOneReorderWindowBeforeTheFirstCoverCheck() {
        for (remaining in listOf(280_000L, 520_000L, 640_000L)) {
            assertEquals(3, RecoveryPictures.prefillPackets(remaining, 300_000L))
            assertEquals(2, RecoveryPictures.prefillPackets(remaining, 320_000L))
            assertEquals(1, RecoveryPictures.prefillPackets(remaining, 340_000L))
            assertEquals(0, RecoveryPictures.prefillPackets(remaining, 360_000L))
        }
        assertEquals(0, RecoveryPictures.prefillPackets(240_000L, 300_000L))
        assertEquals(0, RecoveryPictures.prefillPackets(700_001L, 300_000L))
        assertEquals(0, RecoveryPictures.prefillPackets(280_000L, 299_999L))
        // #178 edit 8. Three extra inputs cannot waive the real output test.
        assertFalse(RecoveryPictures.canFinish(200_000L, 24, 154.85294))
        assertTrue(RecoveryPictures.canFinish(240_000L, 24, 154.85294))
    }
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

    @Test fun directorPairPreservesAllExistingDimensionsThroughTenFeeds() {
        val six = (0 until 6).associate { "feed$it" to if (it == 0) 1920 to 1080 else 480 to 270 }
        val eight = six + mapOf("stroll" to (480 to 270), "bottas" to (480 to 270))
        assertTrue(sameProgrammeAddition(six, eight, "feed0", director = true))
        assertFalse(sameProgrammeAddition(six, eight, "feed0"))
        assertFalse(sameProgrammeAddition(six, eight + ("feed0" to (960 to 540)), "feed0", director = true))
        assertFalse(sameProgrammeAddition(six, eight - "feed2" + ("new" to (480 to 270)), "feed0", director = true))
        val extra = "extra" to (480 to 270)
        assertTrue(sameProgrammeAddition(six + extra, eight + extra, "feed0", director = true))
        val two = mapOf(extra, "extra2" to (960 to 540))
        assertTrue(sameProgrammeAddition(six + two, eight + two, "feed0", director = true))
        assertFalse(sameProgrammeAddition(six + two + ("other" to (480 to 270)),
            eight + two + ("other" to (480 to 270)), "feed0", director = true))
        assertFalse(sameProgrammeAddition(six, eight + extra, "feed0", director = true))
        assertTrue(largePairReady(8, 10, 12_000L, true))
        assertFalse(largePairReady(8, 10, 11_999L, true))
        assertFalse(largePairReady(7, 9, 12_000L, false))
        assertFalse(largePairReady(9, 11, 12_000L, true))
        assertTrue(largePairReady(6, 8, 8_000L, false))
        assertTrue(largePairReady(9, 10, 8_000L, false))
    }

    @Test fun proofMustRaceTheExactOpenedParentsAndCannotReturnAfterRetirement() {
        val normal = Any()
        val previous = Any()
        fun key() = RecoveryParents(7, normal, previous)
        for (finishFirst in listOf(false, true)) {
            val gate = RecoveryProofGate<String>()
            assertEquals(RecoveryProofGate.Action.BUILD, gate.enter(key(), loader = false))
            if (finishFirst) assertTrue(gate.finish("proof"))
            assertNull(gate.ready)
            assertEquals(RecoveryProofGate.Action.JOIN, gate.enter(key(), loader = true))
            if (!finishFirst) {
                assertNull(gate.ready)
                assertTrue(gate.finish("proof"))
            }
            assertEquals("proof", gate.ready)
            gate.retire()
            assertNull(gate.ready)
            assertFalse(gate.finish("late"))
            assertEquals(RecoveryProofGate.Action.STALE, gate.enter(key(), loader = true))
        }
        for (stale in listOf(RecoveryParents(8,normal,previous), RecoveryParents(7,Any(),previous),
            RecoveryParents(7,normal,Any()))) {
            val gate = RecoveryProofGate<String>()
            gate.enter(key(), loader = false)
            assertEquals(RecoveryProofGate.Action.STALE, gate.enter(stale, loader = true))
            assertFalse(gate.finish("late"))
            assertNull(gate.ready)
        }
        val direct = RecoveryProofGate<String>()
        assertEquals(RecoveryProofGate.Action.BUILD, direct.enter(key(), loader = true))
        assertTrue(direct.finish("on-open"))
        assertEquals("on-open", direct.ready)
    }

    @Test fun build172CanAskForMoreCoverButNeverCountUnconfirmedInput() {
        val rate = 154.85
        for ((units, frames) in listOf(26 to 13, 23 to 12)) {
            assertEquals(frames, RecoveryPictures.requiredReady(units,rate))
            assertFalse(RecoveryPictures.canFinish(200_000L,units,rate))
            assertFalse(RecoveryPictures.canFinish((frames - 1) * 20_000L,units,rate))
            assertTrue(RecoveryPictures.canFinish(frames * 20_000L,units,rate))
            assertEquals(frames - 10, RecoveryPictures.extraPackets(frames,10, 380_000L))
            assertEquals(0, RecoveryPictures.extraPackets(frames,10, 160_000L))
        }
        assertNull(RecoveryPictures.requiredReady(60,rate))
        assertNull(RecoveryPictures.requiredReady(0,rate))
        assertNull(RecoveryPictures.requiredReady(10,Double.NaN))
        assertEquals(0, RecoveryPictures.extraPackets(null,10,1_000_000L))
        assertEquals(0, RecoveryPictures.extraPackets(15,10,1_000_000L))
        assertEquals(0, RecoveryPictures.extraPackets(8,7,1_000_000L))
    }

    @Test fun group250NeedsTheWholeReorderedTripletAndFreshDecodedProof() {
        val pivot = 82
        val references = data.prefix(pivot).size
        assertEquals(28, references)
        assertEquals(11, RecoveryPictures.requiredReady(references, 195.5))
        assertFalse(data.closedPrefix(84))
        assertTrue(data.closedPrefix(85))
        assertEquals(3, data.burstExtension(pivot, references, 9, 280_000L, 195.5))
        assertEquals(0, data.burstExtension(pivot, references, 9, 219_999L, 195.5))
        assertEquals(0, data.burstExtension(pivot + 1, references, 9, 280_000L, 195.5))
        assertEquals(0, data.burstExtension(pivot, references, 7, 280_000L, 195.5))
        assertEquals(0, data.burstExtension(pivot, references, 9, 280_000L, 140.0))
        val extended = data.prefix(85)
        assertEquals(29, extended.size)
        assertFalse(RecoveryPictures.canFinish(180_000L, extended.size, 195.5))
        assertTrue(RecoveryPictures.canFinish(220_000L, extended.size, 195.5))
    }

    @Test fun everyRequestedExtensionIsBoundedClosedAndIncludesNewReferences() {
        for (sent in 1..96) {
            if (!data.closedPrefix(sent)) continue
            val gain = (96 - sent) * RecoveryPictures.STEP
            for (available in 7..15) for (rate in listOf(90.0, 154.85, 195.5, 260.67)) {
                val extra = data.burstExtension(sent, data.prefix(sent).size, available, gain, rate)
                if (extra == 0) continue
                assertTrue(extra in 1..3)
                assertTrue(available >= RecoveryPictures.MIN_FRAMES)
                assertTrue(data.closedPrefix(sent + extra))
                assertTrue(gain - extra * RecoveryPictures.STEP >= RecoveryPictures.MIN_GAIN_US)
                assertTrue(RecoveryPictures.canFinish((available + extra) * RecoveryPictures.STEP,
                    data.prefix(sent + extra).size, rate))
            }
        }
    }

    @Test fun laterPollsCannotEraseEarlierAdmissionFailures() {
        var reason = recoveryBlock("PREPARED", "BURST_HEADROOM")
        for (later in listOf("RESERVE_SHORT", "NORMAL_CUT_NEAR", "NO_CONTIGUOUS_PREFIX")) {
            reason = recoveryBlock(reason, later)
            assertEquals("BURST_HEADROOM", reason)
        }
        assertEquals("FENCE_OR_PRESSURE", recoveryBlock(reason, "FENCE_OR_PRESSURE"))
        assertEquals("RESERVE_POSITION", recoveryBlock("NO_CONTIGUOUS_PREFIX", "RESERVE_POSITION"))
    }

    @Test fun onlyRepeatedRecentSameSizeBurstEvidenceCanLowerTheDeclaredRate() {
        val history = RecoveryBurstRate()
        fun rate(now:Long = 2_000_000_000L, width:Int = 1920, cap:Double = 155.0) =
            history.bounded(width, 2176, now, cap)
        assertNull(history.observe(1920,2176,10,0L,1L))
        assertEquals(120.0,history.observe(1920,2176,12,100_000_000L,1_000_000_000L))
        assertEquals(155.0,rate(),0.0)
        history.observe(1920,2176,2,100_000_000L,1_500_000_000L)
        assertEquals(155.0,rate(),0.0)
        history.observe(1920,2176,24,100_000_000L,2_000_000_000L)
        assertEquals(120.0,rate(),0.0)
        assertEquals(100.0,rate(cap = 100.0),0.0)
        assertEquals(155.0,rate(width = 960),0.0)
        assertEquals(155.0,rate(now = 32_000_000_001L),0.0)
        history.clear()
        assertEquals(155.0,rate(),0.0)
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

    @Test fun onlyReplacedPicturesHaveATaggedSurfaceTimestamp() {
        val r=RecoveryReceipts(base,base+60_000)
        r.submitted(base)
        assertEquals(base,r.codecTimeUs(base))
        r.decoded(base,true)
        assertEquals(base+2L,r.codecTimeUs(base))
        assertTrue(r.renderable(base))
        assertFalse(r.renderable(base+2))
        r.submitted(base+20_000)
        r.decoded(base+20_000)
        assertEquals(base+20_000,r.codecTimeUs(base+20_000))
        r.decoded(base+40_000,true)
        assertFalse(r.renderable(base+40_000))
    }

    @Test fun earlierQueueCandidateIncludesAllReorderedVisiblePicturesAndPaysForThem() {
        val sent = 28
        val prefix = data.prefix(sent)
        val plan = data.schedule(sent, prefix, 280_000, 240_000, 40_000, 225.0)
        assertEquals(RecoveryPictures.QueueDecision.REPLACE, plan.queue)
        assertEquals(22, plan.first)
        assertEquals((0 until sent).filter { samples[it].keep || samples[it].ptsTick >= plan.first },plan.packets)
        assertEquals((22 until 28).toList(),plan.packets.map { data.order[it] }.filter { it>=22 }.sorted())
        assertTrue(plan.packets.size>prefix.size)
        // No earlier switch if work cannot fit or the queue ends too early.
        assertEquals(25, data.schedule(sent,prefix,280_000,240_000,40_000,100.0).first)
        val slower = data.schedule(sent,prefix,280_000,240_000,40_000,80.0)
        assertEquals(sent,slower.first)
        assertEquals(prefix,slower.packets)
        assertEquals(RecoveryPictures.QueueDecision.BURST_HEADROOM, slower.queue)
        for (gap in listOf(-1L,0L,20_001L,120_000L))
            assertEquals(sent,data.schedule(sent,prefix,280_000,240_000,gap,225.0).first)
        // The last decoder-owned slot is still behind the renderer deadline.
        val shortLead = data.schedule(sent,prefix,160_000,160_000,20_000,260.0)
        assertEquals(sent, shortLead.first)
        assertEquals(RecoveryPictures.QueueDecision.SHORT_LEAD, shortLead.queue)
        assertEquals(RecoveryPictures.QueueDecision.NO_OWNED_TAIL,
            data.schedule(sent,prefix,280_000,240_000,120_000,225.0).queue)
        assertEquals(RecoveryPictures.QueueDecision.OFF_CLOCK,
            data.schedule(sent,prefix,280_000,240_000,20_001,225.0).queue)
        assertEquals(RecoveryPictures.QueueDecision.RESERVE,
            data.schedule(sent,prefix,400_000,220_000,20_000,225.0).queue)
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
