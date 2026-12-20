package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class DiagnosticAppendQueueTest {
    @Test fun completedSelectionDefersEncodingWithinCapacityAndCaptureLifetime() {
        val q = DiagnosticAppendQueue(maxChars=65538)
        q.start(2)
        var encoded = 0
        assertTrue(q.offer("a"))
        assertTrue(q.offerFinished { encoded++; "snapshot" })
        assertFalse(q.offerFinished { error("must not be retained") })
        assertTrue(q.offer("b"))
        assertEquals(0, encoded)
        assertTrue(q.drain(1).lines.isEmpty())
        assertEquals(listOf("a","snapshot","b"),q.drain(2,true).lines)
        assertEquals(1,encoded)
        assertFalse(q.offerFinished { "closed" })
    }

    @org.junit.Test fun controlTogglesCoalesceAndHandOffWithoutLosingFinalState() {
        val queue = DiagnosticControlMailbox<String>()
        org.junit.Assert.assertTrue(queue.offer("first", true))
        org.junit.Assert.assertFalse(queue.offer("second", false))
        org.junit.Assert.assertEquals(DiagnosticControlMailbox.Request("second", false), queue.next())
        org.junit.Assert.assertFalse(queue.offer("third", true))
        org.junit.Assert.assertEquals(DiagnosticControlMailbox.Request("third", true), queue.next())
        org.junit.Assert.assertNull(queue.next())
        org.junit.Assert.assertTrue(queue.offer("fourth", false))
        org.junit.Assert.assertEquals(DiagnosticControlMailbox.Request("fourth", false), queue.next())
        org.junit.Assert.assertNull(queue.next())
    }

    @Test fun boundsCountAndPayloadAndReportsRejectionWithoutDroppingAcceptedRecords() {
        val queue = DiagnosticAppendQueue(2, 8)
        assertFalse(queue.offer("off"))
        queue.start(1)
        assertTrue(queue.offer("abc"))
        assertTrue(queue.offer("def"))
        assertFalse(queue.offer("g"))
        assertEquals(DiagnosticAppendQueue.Drain(listOf("abc", "def"), 1), queue.drain(1))
        assertFalse(queue.offer("123456789"))
        assertEquals(DiagnosticAppendQueue.Drain(emptyList(), 1), queue.drain(1))
        assertTrue(queue.offer("last"))
        assertEquals(listOf("last"), queue.drain(1, close = true).lines)
        assertFalse(queue.offer("closed"))
    }
    @Test fun retiredCaptureCannotDrainNewCapture() {
        val queue = DiagnosticAppendQueue()
        queue.start(1); queue.offer("old")
        queue.start(2); queue.offer("new")
        assertTrue(queue.drain(1, close = true).lines.isEmpty())
        assertEquals(listOf("new"), queue.drain(2).lines)
    }
}
