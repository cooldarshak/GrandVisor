package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ScheduledSessionTest {
    @Test fun staleAndRescheduledAlarmsCannotOpenAnotherSession() {
        val session = Reminders.Session(42L, "Weekend", "Race", 1000L)
        fun resolve(id: Long, start: Long, now: Long) =
            Reminders.resolve(listOf(session), id, start, now, 100L) { it.startMs }
        assertSame(session, resolve(42, 1000, 900))
        assertNull(resolve(42, 1000, 899))
        assertNull(resolve(42, 1000, 1000))
        assertNull(resolve(42, 999, 930))
        assertNull(resolve(41, 1000, 930))
    }
}
