package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DirectSurfaceRecoveryTest {
    @Test fun duplicateCreatedDoesNotInvalidateAnAlreadyAttachedProducer() {
        val epoch = DirectSurfaceEpoch()
        assertTrue(epoch.created(100))
        assertFalse(epoch.created(120))
        assertTrue(epoch.accepts(true, 110))
        epoch.rebind(130)
        assertFalse(epoch.accepts(true, 120))
        assertFalse(epoch.created(140))
        assertTrue(epoch.accepts(true, 135))
        epoch.destroyed()
        assertTrue(epoch.created(150))
        assertFalse(epoch.accepts(true, 135))
    }
    @Test fun destroyedOrReboundSurfaceRejectsOldRendererAcknowledgements() {
        val epoch = DirectSurfaceEpoch()
        assertFalse(epoch.accepts(true, 10))
        epoch.created(100)
        assertFalse(epoch.accepts(true, 99))
        assertFalse(epoch.accepts(false, 101))
        assertTrue(epoch.accepts(true, 101))
        epoch.destroyed()
        assertFalse(epoch.available)
        assertFalse(epoch.accepts(true, 150))
        epoch.rebind(151)
        assertFalse(epoch.available)
        epoch.created(200)
        assertFalse(epoch.accepts(true, 150))
        assertTrue(epoch.accepts(true, 201))
        epoch.rebind(300)
        assertFalse(epoch.accepts(true, 201))
        assertTrue(epoch.accepts(true, 301))
    }
    @Test fun oneRetryThenFailureOnlyForContinuouslyReadyVideo() {
        val r = DirectSurfaceRecovery()
        assertEquals(DirectSurfaceRecovery.Action.NONE, r.observe(0, false))
        for (i in 0..2) assertEquals(DirectSurfaceRecovery.Action.NONE, r.observe(20_000+i*1000L, true))
        assertEquals(DirectSurfaceRecovery.Action.REBIND, r.observe(23_000, true))
        assertEquals(DirectSurfaceRecovery.Action.NONE, r.observe(24_000, false))
        for (i in 0..2) assertEquals(DirectSurfaceRecovery.Action.NONE, r.observe(60_000+i*1000L, true))
        assertEquals(DirectSurfaceRecovery.Action.FAILED, r.observe(63_000, true))
        r.acknowledge()
        assertEquals(DirectSurfaceRecovery.Action.NONE, r.observe(100_000, true))
        r.newTarget()
        for (i in 0..2) assertEquals(DirectSurfaceRecovery.Action.NONE, r.observe(101_000+i*1000L, true))
        assertEquals(DirectSurfaceRecovery.Action.REBIND, r.observe(104_000, true))
    }
    @Test fun sparseFirstFrameSamplesCannotSpendRecoveryBudgetEarly(){
        val r=DirectSurfaceRecovery()
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observe(0,true))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observe(2800,true))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observe(5600,true))
        assertEquals(DirectSurfaceRecovery.Action.REBIND,r.observe(8400,true))
    }
    @Test fun healthyOutputNeverRebinds() {
        val r=DirectSurfaceRecovery()
        r.acknowledge()
        for(i in 0..100) assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(i*1000L,true,i*50,i*1000L))
        assertEquals("CODEC_OUTPUT_PROGRESSING",r.stage)
    }
    @Test fun sustainedOutputGapRebindsOnceAndDoesNotLoop() {
        val r=DirectSurfaceRecovery()
        assertFalse(r.hasAcknowledgedFrame)
        r.acknowledge()
        assertTrue(r.hasAcknowledgedFrame)
        for(i in 0..2) assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(i*1000L,true,10,i*1000L))
        assertEquals(DirectSurfaceRecovery.Action.REBIND,r.observeProgress(3000,true,10,3000))
        assertFalse(r.hasAcknowledgedFrame)
        assertEquals("SUSTAINED_CODEC_OUTPUT_STALL",r.stage)
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observe(4000,true))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observe(5000,true))
        assertEquals(DirectSurfaceRecovery.Action.FAILED,r.observe(6000,true))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observe(24000,true))
    }
    @Test fun observationBudgetAdaptsToCadenceAndIgnoresEventBursts() {
        val fast=DirectSurfaceRecovery()
        fast.acknowledge()
        for(i in 0..10) assertEquals(DirectSurfaceRecovery.Action.NONE,fast.observeProgress(i*500L,true,i*25,i*500L))
        val slow=DirectSurfaceRecovery()
        slow.acknowledge()
        for(i in 0..10) assertEquals(DirectSurfaceRecovery.Action.NONE,slow.observeProgress(i*1800L,true,i*90,i*1800L))
        assertTrue(fast.observationBudgetMs()<slow.observationBudgetMs())
        val prior=fast.observationBudgetMs()
        fast.observeProgress(5010,true,251,5010)
        assertEquals(prior,fast.observationBudgetMs())
    }
    @Test fun pauseSeekCounterResetAndObserverGapDoNotSpendRetry() {
        val r=DirectSurfaceRecovery()
        r.acknowledge()
        for(i in 0..2) assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(i*1000L,true,100,i*1000L))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(3000,false,100,2000))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(20000,true,100,6000))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(21000,true,100,100))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(22000,true,0,1100))
        r.resetProgress()
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(30000,true,0,10000))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(34000,true,0,14000))
        assertEquals(DirectSurfaceRecovery.Action.NONE,r.observeProgress(35000,true,50,15000))
        assertEquals("CODEC_OUTPUT_PROGRESSING",r.stage)
    }
}
