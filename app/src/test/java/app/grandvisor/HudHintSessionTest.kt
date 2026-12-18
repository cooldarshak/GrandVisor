package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class HudHintSessionTest {
    private class Fake : HudHintSession.Session {
        val durations = mutableListOf<Long>()
        var closes = 0
        var fail = false
        override fun report(workNs: Long) {
            if (fail) error("fixture report failure")
            durations.add(workNs)
        }
        override fun close() { closes++ }
    }

    @Test fun disabledAndRetiredBeforeFirstFrameNeverOpen() {
        for (enabled in listOf(false, true)) {
            var opened = 0
            val hint = HudHintSession(enabled, { 1L }, { opened++; Fake() })
            if (enabled) hint.close()
            hint.report(10)
            hint.close()
            assertEquals(0, opened)
            assertFalse(hint.active)
        }
    }

    @Test fun unsupportedOrFailedOpenOnlyAttemptedOnce() {
        for (throwing in listOf(false, true)) {
            var opened = 0
            val hint = HudHintSession(true, { 1L }, {
                opened++
                if (throwing) error("fixture unsupported")
                null
            })
            repeat(100) { hint.report(10) }
            hint.close()
            assertEquals(1, opened)
            assertFalse(hint.active)
        }
    }

    @Test fun reportFailureRetiresExactlyOnceAndNeverReopens() {
        val fake = Fake()
        var opens = 0
        var failures = 0
        val hint = HudHintSession(true, { 1L }, { opens++; fake }, { failures++ })
        hint.report(0)
        assertEquals(0, opens)
        hint.report(10)
        assertTrue(hint.active)
        fake.fail = true
        hint.report(20)
        fake.fail = false
        repeat(100) { hint.report(30) }
        hint.close()
        assertEquals(listOf(10L), fake.durations)
        assertEquals(1, opens)
        assertEquals(1, failures)
        assertEquals(1, fake.closes)
        assertFalse(hint.active)
    }

    @Test fun failedRetirementCannotBeReportedAsClean() {
        val hint=HudHintSession(true,{1L},{object:HudHintSession.Session{
            override fun report(workNs:Long)=Unit
            override fun close(){error("fixture close failure")}
        }})
        hint.report(100)
        assertThrows(IllegalStateException::class.java){hint.close()}
        assertFalse(hint.active)
        assertThrows(IllegalStateException::class.java){hint.close()}
    }

    @Test fun wrongThreadCannotReportOrCloseOwnerSession() {
        val fake = Fake()
        var thread = 1L
        val hint = HudHintSession(true, { thread }, { fake })
        hint.report(100)
        thread = 2L
        assertThrows(IllegalStateException::class.java) { hint.report(200) }
        assertThrows(IllegalStateException::class.java) { hint.close() }
        assertEquals(0, fake.closes)
        thread = 1L
        hint.close()
        assertEquals(1, fake.closes)
        assertFalse(hint.active)
    }
}
