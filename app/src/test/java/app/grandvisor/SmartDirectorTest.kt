package app.grandvisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmartDirectorTest {
    private val drivers = setOf("4", "16")

    @Test fun choosesConfirmedOvertakeAndExcludesUnknownFutureAndStaleCameras() {
        val director = SmartDirector()
        val overtake = DirectorMoment("16", 19_500, DirectorReason.OVERTAKE)
        val candidates = listOf(
            DirectorMoment("4", 20_100, DirectorReason.INCIDENT),
            DirectorMoment("4", 11_999, DirectorReason.INCIDENT),
            DirectorMoment("44", 20_000, DirectorReason.INCIDENT),
            overtake,
            DirectorMoment("4", 19_950, DirectorReason.BATTLE),
        )

        assertEquals(overtake, director.suggest(1, 20_000, candidates, drivers))
        assertNull(director.suggest(2, 20_000, emptyList(), drivers))
    }

    @Test fun dropsInstalledAndUnavailableSuggestionsAndClearsAcrossBackwardSeek() {
        val director = SmartDirector()
        val moment = DirectorMoment("16", 20_000, DirectorReason.PIT_STOP)

        assertEquals(moment, director.suggest(1, 20_000, listOf(moment), drivers))
        assertNull(director.suggest(1, 20_100, emptyList(), setOf("4")))
        assertNull(director.suggest(1, 20_200, emptyList(), drivers))
        assertEquals(moment, director.suggest(1, 20_300, listOf(moment), drivers))
        assertNull(director.suggest(1, 19_950, emptyList(), drivers))
    }

    @Test fun dismissalEnforcesCooldownAndRepeatedBattleKeepsTheOriginalTimestamp() {
        val director = SmartDirector()
        val battle = DirectorMoment("4", 20_000, DirectorReason.BATTLE)
        assertEquals(battle, director.suggest(1, 20_000, listOf(battle), drivers))
        assertEquals(battle, director.suggest(1, 20_100, listOf(battle.copy(utc = 20_100)), drivers))

        director.react(20_100)
        val incident = DirectorMoment("16", 31_900, DirectorReason.INCIDENT)
        for (utc in 21_000L..31_000L step 1_000L) {
            assertNull(director.suggest(1, utc, emptyList(), drivers))
        }
        assertNull(director.suggest(1, 32_000, listOf(incident), drivers))
        assertEquals(incident, director.suggest(1, 32_100, emptyList(), drivers))
    }

    @Test fun classifiesPitStopAndFastestLapOnlyAtTheirObservedSnapshot() {
        val fastest = SectorCell("1:34.123", Pace.PURPLE)
        fun snapshot(inPit: Boolean, lap: SectorCell?) = DriverLaps.Snapshot(
            1, emptyList(), emptyList(), lap, null, inPit, null, null,
        )
        val history = DriverLaps(longArrayOf(1_000, 2_000, 3_000), listOf(
            snapshot(false, null), snapshot(true, null), snapshot(false, fastest),
        ), LongArray(0))

        assertEquals(listOf(DirectorMoment("4", 2_000, DirectorReason.PIT_STOP)),
            directorTimingMoments(history, "4", 1_000, 2_000))
        assertEquals(emptyList<DirectorMoment>(), directorTimingMoments(history, "4", 2_000, 2_100))
        assertEquals(listOf(DirectorMoment("4", 3_000, DirectorReason.FASTEST_LAP)),
            directorTimingMoments(history, "4", 2_900, 3_000))
    }
}
