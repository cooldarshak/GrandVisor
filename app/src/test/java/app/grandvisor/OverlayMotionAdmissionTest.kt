package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class OverlayMotionAdmissionTest {
    @Test fun onlyMotionMayWaitForTheWorker() {
        assertTrue(deferOverlayMotion(false, false, false, false))
        assertFalse(deferOverlayMotion(false, false, false, true))
        assertFalse(deferOverlayMotion(true, false, false, false))
        assertFalse(deferOverlayMotion(false, true, false, false))
        assertFalse(deferOverlayMotion(false, false, true, false))
    }

    @Test fun drainingMailboxAllowsNextMotionAndStructuralReplacementReleasesOldOwner() {
        val released = mutableListOf<String>()
        val mailbox = OverlayLatestFrame<String> { released.add(it) }
        mailbox.publish("pending")
        assertTrue(deferOverlayMotion(false, false, false, !mailbox.hasFrame()))
        assertFalse(deferOverlayMotion(true, false, false, !mailbox.hasFrame()))
        assertTrue(mailbox.publish("new epoch"))
        assertEquals(listOf("pending"), released)
        assertEquals("new epoch", mailbox.take())
        assertFalse(deferOverlayMotion(false, false, false, !mailbox.hasFrame()))
        mailbox.close()
        mailbox.publish("late")
        assertEquals(listOf("pending", "late"), released)
    }

    @Test fun rejectedSubmissionNeverAdvancesDedupAndIdenticalRetryCanEnter() {
        val retained=mutableListOf<String>()
        val released=mutableListOf<String>()
        val gate=OverlayFrameDedup<String>({retained.add(it)},{released.add(it)})
        assertFalse(gate.submitIfAccepted("candidate"){false})
        assertTrue(gate.needsSubmission("candidate"))
        assertTrue(retained.isEmpty())
        assertTrue(gate.submitIfAccepted("candidate"){true})
        assertFalse(gate.needsSubmission("candidate"))
        assertEquals(listOf("candidate"),retained)
        gate.invalidate()
        assertEquals(listOf("candidate"),released)
    }

    @Test fun mailboxSeparatesNewAcceptedOverwriteAndClosed() {
        val released=mutableListOf<String>()
        val mailbox=OverlayLatestFrame<String>{released.add(it)}
        assertEquals(OverlayLatestFrame.Offer.ACCEPTED_NEW,mailbox.offer("one"))
        assertEquals(OverlayLatestFrame.Offer.ACCEPTED_REPLACED,mailbox.offer("two"))
        assertEquals("two",mailbox.take())
        mailbox.close()
        assertEquals(OverlayLatestFrame.Offer.CLOSED,mailbox.offer("three"))
        assertEquals(listOf("one","three"),released)
    }

    @Test fun eglOwnerAcknowledgesOnlyCurrentGeneration() {
        val generation = OverlayWorkerGeneration()
        val first = generation.current()
        assertTrue(generation.acknowledge(first))
        val next = generation.request()
        assertFalse(generation.isCurrent(first))
        assertFalse(generation.acknowledge(first))
        assertEquals(first, generation.acknowledged())
        assertTrue(generation.acknowledge(next))
        assertEquals(next, generation.acknowledged())
    }

    @Test fun structuralInvalidationResubmitsIdenticalFrame() {
        val gate = OverlayFrameDedup<List<Int>>()
        val frame = listOf(1, 2, 3)
        assertTrue(gate.needsSubmission(frame))
        gate.markSubmitted(frame)
        assertFalse(gate.needsSubmission(frame))
        gate.invalidate() // A resize or source transition retired the queued frame.
        assertTrue(gate.needsSubmission(frame))
    }
}
