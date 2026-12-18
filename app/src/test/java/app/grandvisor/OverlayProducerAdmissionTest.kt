package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OverlayProducerAdmissionTest {
    @Test fun slowWorkerConflatesRequestsBeforeBuildingLatestFrame() {
        val policy = OverlayProducerAdmission<String>()
        assertTrue(policy.request().wakeProducer)
        val old = requireNotNull(policy.reserve())
        assertTrue(policy.complete(old, "old").accepted)
        repeat(20) {
            assertFalse(policy.request().wakeProducer)
            assertNull(policy.reserve())
        }
        val drained = policy.take()
        assertNull(drained.frame)
        assertEquals("old", drained.discarded)
        assertTrue(drained.wakeProducer)
        val latest = requireNotNull(policy.reserve())
        assertTrue(policy.complete(latest, "latest").accepted)
        assertEquals("latest", requireNotNull(policy.take().frame).value)
        assertTrue(policy.isCurrent(latest))
    }

    @Test fun seekAndResizeFenceInflightAndDequeuedFrames() {
        val policy = OverlayProducerAdmission<String>()
        policy.request()
        val building = requireNotNull(policy.reserve())
        policy.invalidate()
        assertFalse(policy.isCurrent(building))
        assertFalse(policy.request().wakeProducer)
        val retired = policy.complete(building, "retired")
        assertFalse(retired.accepted)
        assertEquals("retired", retired.discarded)
        assertTrue(retired.wakeProducer)
        val fresh = requireNotNull(policy.reserve())
        policy.complete(fresh, "fresh")
        val taken = requireNotNull(policy.take().frame)
        assertTrue(policy.isCurrent(taken.ticket))
        policy.invalidate()
        assertFalse(policy.isCurrent(taken.ticket))
    }

    @Test fun closeAndAbandonRetireEachOwnerOnce() {
        val policy = OverlayProducerAdmission<String>()
        policy.request()
        val first = requireNotNull(policy.reserve())
        policy.request()
        assertTrue(policy.abandon(first))
        val next = requireNotNull(policy.reserve())
        assertTrue(policy.complete(next, "pending").accepted)
        assertEquals("pending", policy.close())
        assertNull(policy.close())
        assertFalse(policy.request().wakeProducer)
        assertNull(policy.reserve())
        assertFalse(policy.isCurrent(next))
    }

    @Test fun detachDuringBuildReturnsTheLateFrameToItsOwner() {
        val policy = OverlayProducerAdmission<String>()
        policy.request()
        val ticket = requireNotNull(policy.reserve())
        assertNull(policy.close())
        val result = policy.complete(ticket, "late")
        assertFalse(result.accepted)
        assertEquals("late", result.discarded)
        assertFalse(result.wakeProducer)
    }
}
