package app.grandvisor

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.*

class CatalogueSearchTest {
    @Test fun firstReadySeasonStartsAnotherBeforeSlowSiblings() = runBlocking {
        val starts = kotlinx.coroutines.channels.Channel<Int>(4)
        val gates = List(4) { CompletableDeferred<Unit>() }
        val work = launch { loadSearchYears(listOf(0,1,2,3)) { year ->
            starts.send(year)
            gates[year].await()
        } }
        withTimeout(3000) {
            repeat(3) { assertTrue(starts.receive() == it) }
            assertTrue(starts.tryReceive().isFailure)
            gates[2].complete(Unit)
            assertTrue(starts.receive() == 3)
            gates[0].complete(Unit)
            gates[1].complete(Unit)
            gates[3].complete(Unit)
            work.join()
        }
    }
    @Test fun cancelledSearchDoesNotStartAnotherSeason() = runBlocking {
        val started = mutableListOf<Int>()
        val ready = CompletableDeferred<Unit>()
        val work = launch { loadSearchYears((0..6).toList()) { year ->
            started.add(year)
            if (started.size == 3) ready.complete(Unit)
            awaitCancellation()
        } }
        withTimeout(3000) { ready.await(); work.cancelAndJoin() }
        assertTrue(started.size == 3)
    }
    @Test fun namesCircuitsCitiesAndCountriesCombineWithSeasonInAnyOrder() {
        val british = weekend("British Grand Prix", "Silverstone")
        val dutch = weekend("Dutch Grand Prix", "Circuit Zandvoort")
        val canadian = weekend("Canadian Grand Prix", "Circuit Gilles Villeneuve")
        assertTrue(CatalogueSearch("British 2023").matches(2023, british))
        assertTrue(CatalogueSearch("Silverstone 2025").matches(2025, british))
        assertTrue(CatalogueSearch("2025 UK Silverstone").matches(2025, british))
        assertFalse(CatalogueSearch("Silverstone 2025").matches(2023, british))
        assertTrue(CatalogueSearch("Dutch 2026").matches(2026, dutch))
        assertTrue(CatalogueSearch("2026 Netherlands zandv").matches(2026, dutch))
        assertTrue(CatalogueSearch("MONTRÉAL, 2025 Canada").matches(2025, canadian))
        assertTrue(CatalogueSearch("2025").matches(2025, canadian))
        assertFalse(CatalogueSearch("Gilles 2025 UK").matches(2025, canadian))
    }

    @Test fun unknownVenueUsesApiMetadata() {
        val event = weekend("Example Grand Prix", "Example Ring").copy(
            country = "Côte d’Ivoire", circuit = "Circuit des Étoiles", locality = "Yamoussoukro")
        assertTrue(CatalogueSearch("etoiles 2026 yamous ivoire").matches(2026, event))
        assertFalse(CatalogueSearch("stars 2026 yamous london").matches(2026, event))
        assertFalse(CatalogueSearch("   ").matches(2026, event))
    }

    @Test fun historicalVenuesMatchTheCorrectEventYears() {
        val video = CatalogItem(42L, "1984 British Grand Prix", "Replay", null, 0, false, 0L, year = 1984)
        assertTrue(CatalogueSearch("Brands Hatch 1984").matches(video))
        assertFalse(CatalogueSearch("Silverstone 1984").matches(video))
        assertTrue(CatalogueSearch("British 1984").matches(video))
        assertTrue(CatalogueSearch("Silverstone 1985").matches(video.copy(year = 1985)))
    }

    private fun weekend(name: String, circuit: String) = WeekendInfo("42", 1, name, circuit, 0L, 0L, null)
}
