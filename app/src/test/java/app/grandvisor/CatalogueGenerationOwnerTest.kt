package app.grandvisor

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CancellationException

class CatalogueGenerationOwnerTest {
    @Test fun localNewYearPreservesHistoricalSelection() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val midnight = 1_767_225_600_000L
        assertEquals(2025, catalogueYear(midnight - 1, utc))
        assertEquals(2026, catalogueYear(midnight, utc))
        assertEquals(2025, catalogueYear(midnight, java.util.TimeZone.getTimeZone("America/New_York")))
        assertEquals(2026, rolledCalendarSelection(2025, 2026, 2025))
        assertEquals(2021, rolledCalendarSelection(2025, 2026, 2021))
        assertEquals(2025, rolledCalendarSelection(2026, 2025, 2026))
    }

    @Test fun missingCalendarDoesNotInvalidateAvailableHomeContent() {
        val missing = F1TvHttpException(404, "catalogue")
        assertTrue(canKeepHomeAfterCalendarFailure(missing, true))
        assertFalse(canKeepHomeAfterCalendarFailure(missing, false))
        assertFalse(canKeepHomeAfterCalendarFailure(F1TvHttpException(403, "catalogue"), true))
        assertFalse(canKeepHomeAfterCalendarFailure(F1TvHttpException(404, "USER/LOCATION"), true))
    }

    @Test fun sectionCancellationStillCancelsItsCaller() = runBlocking {
        val cancelled = CancellationException("owner changed")
        val result = runCatching { catalogueSection<Unit> { throw cancelled } }
        assertSame(cancelled, result.exceptionOrNull())
    }

    @Test fun synchronousCancellationHandlerMayBeginNewGenerationWithoutLosingFlight() {
        val owner = CatalogueGenerationOwner<String, String>(maxFlights = 2)
        val old = owner.begin("home") as CatalogueGenerationOwner.Admission.Leader<String,String>
        val oldOther = owner.begin("weekend") as CatalogueGenerationOwner.Admission.Leader<String,String>
        var newHome: CatalogueGenerationOwner.Admission<String,String>? = null
        old.ticket.result.invokeOnCompletion { newHome = owner.begin("home") }
        owner.invalidate()
        val next = newHome as CatalogueGenerationOwner.Admission.Leader<String,String>
        assertTrue(old.ticket.result.isCancelled)
        assertTrue(oldOther.ticket.result.isCancelled)
        assertTrue(owner.isCurrent(next.ticket))
        assertEquals(1,owner.pendingCount())
        assertTrue(owner.complete(next,"new"))
    }

    @Test fun delayedOldAccountCompletionCannotReplaceNewOwnerResult() = runBlocking {
        val owner = CatalogueGenerationOwner<String, String>()
        val old = owner.begin("home") as CatalogueGenerationOwner.Admission.Leader<String, String>
        owner.invalidate()
        val current = owner.begin("home") as CatalogueGenerationOwner.Admission.Leader<String, String>

        assertFalse(owner.isCurrent(old.ticket))
        assertTrue(owner.isCurrent(current.ticket))
        assertFalse(owner.complete(old, "old account"))
        assertTrue(owner.complete(current, "new account"))
        assertEquals("new account", current.ticket.result.await())
    }

    @Test fun sameKeyCallsJoinOneFlightAndShareTheExactResult() = runBlocking {
        val owner = CatalogueGenerationOwner<String, String>()
        val leader = owner.begin("home") as CatalogueGenerationOwner.Admission.Leader<String, String>
        val joined = owner.begin("home") as CatalogueGenerationOwner.Admission.Joined<String, String>

        assertSame(leader.ticket, joined.ticket)
        assertEquals(1, owner.pendingCount())
        assertTrue(owner.complete(leader, "home snapshot"))
        assertEquals("home snapshot", joined.ticket.result.await())
        assertEquals(0, owner.pendingCount())
    }

    @Test fun collectionAndArchiveUseIndependentKeysAndRejectOldAccountCompletion() {
        val owner=CatalogueGenerationOwner<String,String>(maxFlights=4)
        val archive=owner.begin("archive") as CatalogueGenerationOwner.Admission.Leader<String,String>
        val collection=owner.begin("collection:1") as CatalogueGenerationOwner.Admission.Leader<String,String>
        assertSame(collection.ticket,(owner.begin("collection:1") as CatalogueGenerationOwner.Admission.Joined<String,String>).ticket)
        owner.invalidate()
        val next=owner.begin("archive") as CatalogueGenerationOwner.Admission.Leader<String,String>
        assertFalse(owner.complete(archive,"old"))
        assertFalse(owner.complete(collection,"old collection"))
        assertTrue(owner.isCurrent(next.ticket))
        assertTrue(owner.complete(next,"new"))
    }

    @Test fun staleCancellationCannotCancelReplacementAndFlightsStayBounded() {
        val owner = CatalogueGenerationOwner<String, String>(maxFlights = 1)
        val old = owner.begin("home") as CatalogueGenerationOwner.Admission.Leader<String, String>
        assertTrue(owner.begin("artwork") is CatalogueGenerationOwner.Admission.Full)
        assertTrue(owner.cancel(old, CancellationException("obsolete")))
        val replacement = owner.begin("home") as CatalogueGenerationOwner.Admission.Leader<String, String>

        assertFalse(owner.cancel(old, CancellationException("stale cancel")))
        assertTrue(owner.isCurrent(replacement.ticket))
        assertFalse(replacement.ticket.result.isCancelled)
        assertTrue(owner.complete(replacement, "latest"))
    }
}
