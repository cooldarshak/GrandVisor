package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class RetainedLiveTimingTest {
    @Test fun livePrefixIsMachineReadableUnderLocalizedDigits() {
        val prior = java.util.Locale.getDefault(java.util.Locale.Category.FORMAT)
        try {
            java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, java.util.Locale.forLanguageTag("ar-EG"))
            org.junit.Assert.assertEquals("01:02:03.004{}\n", streamLine(3_723_004, "{}"))
        } finally {
            java.util.Locale.setDefault(java.util.Locale.Category.FORMAT, prior)
        }
    }

    private val start = 1_000_000L
    private fun line(ms: Long, fields: String) = streamLine(ms, """{"Lines":{$fields}}""")
    private fun exact(expected: Map<String, DriverLaps>, actual: Map<String, DriverLaps>) {
        assertEquals(expected.keys, actual.keys)
        for ((number, a) in expected) {
            val b = actual.getValue(number)
            assertArrayEquals(a.times, b.times)
            assertArrayEquals(a.crossings, b.crossings)
            assertArrayEquals(a.lapTimes, b.lapTimes)
            assertArrayEquals(a.lapCounts, b.lapCounts)
            assertEquals(a.states.size, b.states.size)
            for (time in a.times) {
                assertEquals(a.at(time), b.at(time))
                assertEquals(a.at(time + 1), b.at(time + 1))
            }
        }
    }

    @Test fun appendOnlyUsesExactMergedOrderAndRetainsUnchangedDrivers() {
        for (native in listOf(false, true)) {
            val owner = DriverTimingParser.RetainedLiveHistory(start, native)
            val p1 = line(1_000, """"16":{"Position":"3","NumberOfLaps":0,"InPit":true},"44":{"Position":"2"}""")
            val s1 = line(1_000, """"16":{"GapToLeader":"+1.0"}""")
            val first = checkNotNull(owner.append(p1, s1))
            val p2 = line(2_000, """"16":{"InPit":false,"PitOut":true,"NumberOfLaps":1}""")
            val s2 = line(2_000, """"16":{"GapToLeader":"+0.5"}""")
            val second = checkNotNull(owner.append(p2, s2))
            exact(DriverTimingParser.parse(p1 + p2, start, s1 + s2, native), second)
            assertSame(first.getValue("44"), second.getValue("44"))
            val fullStates = LiveTimingArchive("", "").parseStates(p1 + p2, start)
            assertEquals(fullStates.crossings, owner.states().crossings)
            for ((key, state) in fullStates.states) {
                assertArrayEquals(state.t, owner.states().states.getValue(key).t)
                assertArrayEquals(state.s, owner.states().states.getValue(key).s)
            }
            assertEquals(4L, owner.consumedRecords)
            assertEquals(1, first.getValue("16").times.size)
            val noWork = checkNotNull(owner.append("", ""))
            assertSame(second.getValue("16"), noWork.getValue("16"))
            assertEquals(4L, owner.consumedRecords)
        }
    }

    @Test fun lateEqualTimePrimaryAndBackfillRejectBeforeMutation() {
        val owner = DriverTimingParser.RetainedLiveHistory(start, false)
        val primary = line(4_000, """"16":{"Position":"3"}""")
        val supplementary = line(5_000, """"16":{"GapToLeader":"+5"}""")
        val before = checkNotNull(owner.append(primary, supplementary))
        val late = line(5_000, """"16":{"GapToLeader":"+1"}""")
        assertNull(owner.append(late, ""))
        assertEquals(2L, owner.consumedRecords)
        assertSame(before.getValue("16"), checkNotNull(owner.append("", "")).getValue("16"))
        val backfill = line(1_000, """"16":{"Position":"5"}""")
        val rebuilt = DriverTimingParser.RetainedLiveHistory(start, false)
        val result = checkNotNull(rebuilt.append(primary + late + backfill, supplementary))
        exact(DriverTimingParser.parse(primary + late + backfill, start, supplementary), result)
    }

    @Test fun arrivalOrderStateCorrectionsAndOldPublicationRemainExact() {
        val owner = LiveTimingArchive.RetainedLiveStates(start, false)
        owner.append(line(1_000, """"16":{"InPit":true,"NumberOfLaps":0},"44":{"InPit":true}"""))
        val first = owner.publish()
        owner.append(line(2_000, """"16":{"InPit":false,"PitOut":true}"""))
        owner.append(line(3_000, """"16":{"NumberOfLaps":2}"""))
        owner.append(line(4_000, """"16":{"NumberOfLaps":1}"""))
        owner.append(line(5_000, """"16":{"NumberOfLaps":2}"""))
        val after = owner.publish()
        assertSame(first.states.getValue("44"), after.states.getValue("44"))
        assertEquals(LapState.PIT, first.states.getValue("16").at(start + 5_000))
        assertEquals(LapState.COOL_DOWN, after.states.getValue("16").at(start + 5_000))
        assertEquals(listOf("16" to start + 3_000, "16" to start + 5_000), after.crossings)
        assertTrue(first.crossings.isEmpty())
    }
}
