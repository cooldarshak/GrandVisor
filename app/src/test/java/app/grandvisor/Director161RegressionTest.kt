package app.grandvisor

import app.grandvisor.tiled.ArchiveCameraChange
import org.junit.Assert.*
import org.junit.Test

class Director161RegressionTest {
    @Test fun capReductionKeepsPriorityAndNeverSplitsConnectedEvents() {
        val groups = listOf(listOf("pit"),listOf("A","B"),listOf("C","D"),listOf("B","C"))
        assertEquals(setOf("A","B","C","D"),directorOverflow(4,5,groups))
        assertTrue(directorOverflow(5,5,groups).isEmpty())
        assertTrue(directorOverflow(1,4,emptyList()).isEmpty())
        for (view in listOf(DirectorView.CLOSE_BATTLES,DirectorView.BATTLE_PAIR,DirectorView.OVERTAKES)) {
            assertFalse(DirectorShot(view,listOf("1"),10).hasParticipants)
            assertFalse(DirectorShot(view,listOf("1","1"),10).hasParticipants)
            assertTrue(DirectorShot(view,listOf("1","2"),10).hasParticipants)
        }
        assertTrue(DirectorShot(DirectorView.INCIDENT,listOf("1"),10).hasParticipants)
    }

    // Build 161, selection 5 in installed channel order. The fixture keeps
    // only the subsequent input timing, event kind and outgoing bit mask.
    private val labels = listOf("1033","1015","1006","1011","1016","1007","1018","1009","1013","1017")
    private val heights = labels.zip(listOf(1080,540,270,540,540,270,540,540,270,270)).toMap()
    private val binding = InstalledClearTileBinding(labels,labels.mapIndexed { index, label -> index to label })
    private val targets = directorRenditions(labels.associateWith { 1080 },labels.drop(1).toSet(), emptySet(),
        labels.first(), labels.first())

    @Test fun replay633FailedRemovalsAgainstTheOriginalInstalledSet() {
        val retry = DirectorRetirementRetry()
        val scene = DirectorRetirementRetry.Scene(5,10,0,labels.indices.map { Triple(it,1080,false) })
        val rows = checkNotNull(javaClass.getResourceAsStream("/director-161-closures.csv"))
            .bufferedReader().use { it.readLines().drop(1) }
        assertEquals(633,rows.size)
        val installed = CameraDemand.directorHeights(emptyMap(),targets,heights,emptySet()) { 1080 }
        assertEquals(heights - labels.first(), installed)
        var pit = 0
        var attempts = 0
        for ((index,row) in rows.withIndex()) {
            val (id,time,group,mask) = row.split(',')
            assertEquals(index + 6,id.toInt())
            if (group == "PIT") pit++ else assertEquals("VIEW",group)
            val removed = labels.indices.filterTo(hashSetOf()) { mask.toInt() and (1 shl it) != 0 }
            assertFalse(0 in removed)
            fun admits(overrides: Map<String,Int>) = RetainedArchiveProjection.admitted(binding,10,
                labels.indices.filterNot(removed::contains).map {
                    val label = labels[it]
                    RetainedArchiveProjection.Feed(it,label,overrides[label] ?: 1080,heights[label])
                }, 540,540,allowSingle = true, maximumHidden = 9)
            assertFalse("control $id",admits(emptyMap()))
            assertTrue("installed $id",admits(installed))
            // If a genuine incompatibility remains, only one admission per
            // unique outgoing set is permitted for this scene.
            if (retry.allow(1,removed,time.toLong(),scene)) {
                attempts++
                retry.incompatible(1,removed,scene)
            }
        }
        assertEquals(298,pit)
        assertEquals(29,attempts)
        assertTrue(retry.allow(1,setOf(7),340000,scene.copy(revision=6)))
    }

    @Test fun manualOverridesChangedHeightsAndAudioAreNeverAcceptedAsDirectorRenditions() {
        val previous = CameraDemand.directorHeights(emptyMap(),targets,heights,emptySet()) { 1080 }
        val next = CameraDemand.directorHeights(previous,emptyMap(),heights + ("1015" to 1080),setOf("1006")) {
            if (it == "1011") 270 else 1080
        }
        assertEquals(previous - setOf("1015","1006","1011"),next)
        assertTrue("1033" !in next)
        assertFalse(RetainedArchiveProjection.admitted(binding,10,listOf(
            RetainedArchiveProjection.Feed(1,"1006",270,270)),540,540,allowSingle=true,maximumHidden=9))
    }

    @Test fun exchangesCanReplaceTwoSlotsInATenSourceAtlas() {
        val current = (1..8).toList()
        assertEquals(listOf(1,6),RetainedArchiveProjection.exchangeSlot(current,listOf(9,10),listOf(2,7),listOf(9,10),10))
        assertNull(RetainedArchiveProjection.exchangeSlot(current,listOf(8,10),listOf(2,7),listOf(8,10),10))
    }

    @Test fun aMixedReadinessBattleCannotLoseItsDefender() {
        val battle = DirectorShot(DirectorView.BATTLE_PAIR,listOf("4","44"),100)
        val pass = DirectorShot(DirectorView.OVERTAKES,listOf("44","16"),101)
        for (batch in listOf(true,false)) {
            fun group(slots: Int, visible: Set<String> = emptySet()) = directorWholeShots(
                directorCameraCandidates(listOf(battle,pass),visible,slots) { it }, slots,batch,
                prepared={false},ready={it=="4"})
            assertTrue(group(1).isEmpty())
            assertEquals(listOf("44"),group(1,setOf("4")).single().second)
            val first = group(2).single()
            assertEquals(battle,first.first)
            assertEquals(listOf("4"),first.second)
            assertEquals(listOf("4"),group(3).flatMap { it.second })
            val next = group(1, first.second.toSet()).single()
            assertEquals(battle,next.first)
            assertEquals(listOf("44"),next.second)
            assertEquals(listOf("16"),group(1,setOf("4","44")).single().second)
            val instant = directorWholeShots(directorCameraCandidates(listOf(battle,pass),emptySet(),3) { it },
                3,batch,prepared={true},ready={true})
            assertEquals(if (batch) listOf("4","44","16") else listOf("4","44"),instant.flatMap { it.second })
            assertTrue(directorCameraCandidates(listOf(battle),emptySet(),2) { it.takeIf { it != "44" } }.isEmpty())
        }
    }

    @Test fun secureRemovalKeepsBothOwnersAndRejectsStaleIdentities() {
        val ids = listOf(4,7,8,9)
        assertEquals(listOf(4,7),ArchiveCameraChange.directorSurvivors(ids,setOf(8,9),4,7))
        for (id in listOf(4,7,10)) assertNull(ArchiveCameraChange.directorSurvivors(ids,setOf(id),4,7))
        assertNull(ArchiveCameraChange.directorSurvivors(ids,setOf(8),4,4))
    }

    @Test fun hiddenPreviewsDoNotConsumeDisplaySpaceOrIncreasePhysicalCapacity() {
        val full = DirectorCapacity(4,4,5,10,2)
        assertEquals(0,full.free)
        assertEquals(3,full.previewRoom)
        assertEquals(1,full.copy(visible=3,installed=4,hidden=6).free)
        assertEquals(0,full.copy(visibleLimit=9,installed=10,visible=9,hidden=0).free)
        assertEquals(7,DirectorCapacity(9,0,1,8,0).free)
    }
}
