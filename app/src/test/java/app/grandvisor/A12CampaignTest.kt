package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class A12CampaignTest {
    @Test fun coldStartupPrecedesWarmWorkAndBothLayoutArmsVisitEveryCount() {
        val plan=A12Campaign.plan(null,false,96,55L)
        assertEquals("STARTUP",plan.first().operation)
        assertEquals(A12Campaign.experiments,plan.map { it.experiment }.distinct())
        assertTrue(plan.all { it.feedCount in 1..10 && A12Case.from(it.json())==it })
        for(arm in listOf("RESIDENT","NETWORK")) {
            val sweep=plan.filter { it.experiment=="E5" && it.arm==arm }
            assertEquals((2..10).toList(),sweep.filter { it.operation=="ADD" }.map { it.feedCount })
            assertEquals((9 downTo 1).toList(),sweep.filter { it.operation=="REMOVE" }.map { it.feedCount })
            assertTrue(sweep.any { it.operation=="BATCH" && it.feedCount==8 })
            assertEquals(1,sweep.last().feedCount)
        }
    }

    @Test fun phasesUseRealCadenceAndNeverInventAnIndex() {
        assertEquals(emptyList<Int>(),A12Campaign.phases(0,true,1L))
        val quick=A12Campaign.phases(96,false,1L)
        assertEquals(8,quick.distinct().size)
        assertTrue(0 in quick && 95 in quick)
        val qualification=A12Campaign.phases(96,true,1L)
        assertEquals((0..95).toSet(),qualification.toSet())
        assertTrue(listOf(0,1,95).all { n -> qualification.count { it==n }==2 })
        assertEquals(qualification,A12Campaign.phases(96,true,1L))
        assertNotEquals(qualification,A12Campaign.phases(96,true,2L))
        assertEquals((0..23).toSet(),A12Campaign.phases(24,true,2L).toSet())
        assertEquals(-1,A12Campaign.plan("E6",true,0,2L).single().phase)
    }

    @Test fun interruptionDoesNotEraseFirstDeadlineOrOvercountCompletedWork() {
        val id=UUID.randomUUID().toString()
        val dir=java.nio.file.Files.createTempDirectory("a12").toFile()
        try {
            val journal=A12Journal(dir)
            val plan=JSONArray(A12Campaign.plan("E3",false,24,0L).map { it.json() })
            val rows=JSONArray().put(JSONObject().put("index",0).put("state","OBSERVED"))
                .put(JSONObject().put("index",1).put("state","FAIL"))
                .put(JSONObject().put("index",2).put("state","RUNNING").put("missed",true))
                .put(JSONObject().put("index",3).put("state","RUNNING"))
            journal.save(JSONObject().put("id",id).put("state","RUNNING").put("plan",plan).put("attempts",rows))
            val loaded=requireNotNull(journal.load())
            assertEquals("INTERRUPTED",loaded.getString("state"))
            assertFalse(loaded.getBoolean("restored"))
            val saved=loaded.getJSONArray("attempts")
            assertEquals("FAIL",saved.getJSONObject(2).getString("state"))
            assertEquals("INTERRUPTED",saved.getJSONObject(3).getString("state"))
            assertEquals(listOf(3,4),A12Campaign.pending(loaded,false))
            assertEquals(listOf(1,2,3,4),A12Campaign.pending(loaded,true))
            saved.put(JSONObject().put("index",1).put("state","OBSERVED"))
            assertEquals(listOf(2,3,4),A12Campaign.pending(loaded,true))
            assertEquals("FAIL",saved.getJSONObject(1).getString("state"))
            journal.archive()
            assertTrue(java.io.File(dir,"$id.json").exists())
        } finally { dir.deleteRecursively() }
    }

    @Test fun rotationKeepsOldFailuresAndDoesNotReplayVerifiedRows() {
        val dir=java.nio.file.Files.createTempDirectory("a12parts").toFile()
        try {
            val journal=A12Journal(dir)
            val id=UUID.randomUUID().toString()
            val body="x".repeat(1024*1600)
            val rows=JSONArray().put(JSONObject().put("index",0).put("state","OBSERVED").put("report",body))
                .put(JSONObject().put("index",1).put("state","FAIL").put("report",body).put("driver","44"))
            val run=JSONObject().put("id",id).put("build",194).put("state","RUNNING")
                .put("plan",JSONArray(A12Campaign.plan("E3",false,0,0L).map { it.json() })).put("attempts",rows)
            journal.save(run)
            val recovered=requireNotNull(journal.load())
            assertEquals(1,recovered.getInt("part"))
            assertEquals("44",recovered.getString("used"))
            assertEquals(listOf(2,3,4),A12Campaign.pending(recovered,false))
            assertEquals(listOf(1,2,3,4),A12Campaign.pending(recovered,true))
            assertEquals(listOf(2,0),journal.history(recovered).map { it.getJSONArray("attempts").length() }.toList())
            journal.archive()
            assertEquals(2,journal.history(recovered).count())
            val fresh=JSONObject().put("id",UUID.randomUUID().toString()).put("build",195)
            assertEquals(1,journal.history(fresh).count())
        } finally { dir.deleteRecursively() }
    }

    @Test fun matchedOrderAlternatesAndRemainingCasesAreExplicit() {
        val original=A12Campaign.plan("E4",true,96,2L,0)
        val next=A12Campaign.plan("E4",true,96,2L,1)
        assertEquals(original.take(2).map { it.operation }.reversed(),next.take(2).map { it.operation })
        assertEquals("ADD",original.first().operation)
        assertEquals("DIRECTOR_REPLAY",next.first().operation)
        assertTrue(original.any { it.operation=="DIRECTOR_NATURAL" })
        assertTrue(original.any { it.operation=="DIRECTOR_PAIRS" && it.feedCount==5 })
    }

    @Test fun autoComparisonAlternatesPathsAndSeparatesJitter() {
        val first=A12Campaign.plan(null,false,96,2L)
        val next=A12Campaign.plan(null,false,96,2L,1)
        assertEquals(listOf("BASELINE","QUEUE"),first.filter { it.experiment=="E1" }.map { it.path }.distinct())
        assertEquals(listOf("QUEUE","BASELINE"),next.filter { it.experiment=="E1" }.map { it.path }.distinct())
        assertEquals(listOf("BASELINE","PROGRESSIVE","ACQUISITION"),first.filter { it.experiment=="E2" }.map { it.path })
        val phaseArms=first.filter { it.experiment=="E6" }.groupBy { it.phase }
        assertEquals(8,phaseArms.size)
        for (arms in phaseArms.values) {
            assertEquals(6,arms.size)
            assertEquals(5,arms.filter { it.arm=="PHASE" }.map { it.path }.distinct().size)
            assertEquals("ACQUISITION",arms.single { it.arm=="JITTER" }.path)
        }
        val single=A12Campaign.plan("E6",false,96,2L,selected="ENTRY")
        assertEquals(8,single.size)
        assertTrue(single.all { it.path=="ENTRY" && it.arm=="PHASE" })
    }

    @Test fun rapidSelectionRetainsSupersessionAndRetriesOnlyMissingFinalAction() {
        val cases=A12Campaign.plan("E5",false,96,2L)
        val rapid=cases.indexOfFirst { it.operation=="RAPID_APPLY" }
        assertTrue(rapid>0)
        assertEquals("RESET",cases[rapid-1].operation)
        assertEquals("RESET",cases[rapid+1].operation)
        val rows=JSONArray().put(JSONObject().put("index",rapid).put("state","OPEN").put("reason","SUPERSEDED"))
            .put(JSONObject().put("index",rapid).put("state","INTERRUPTED"))
        val run=JSONObject().put("plan",JSONArray(cases.map { it.json() })).put("attempts",rows)
        assertTrue(rapid in A12Campaign.pending(run,false))
        rows.put(JSONObject().put("index",rapid).put("state","OBSERVED"))
        assertFalse(rapid in A12Campaign.pending(run,true))
        assertEquals("SUPERSEDED",rows.getJSONObject(0).getString("reason"))
    }
}
