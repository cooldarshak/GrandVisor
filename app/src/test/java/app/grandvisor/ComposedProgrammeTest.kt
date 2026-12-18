package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class ComposedProgrammeTest {
    private class Tile(val source:Any=Any(),var selected:Boolean=false)

    @Test fun cameraEditsNeverDisableTheUnchangedAudioOwner() {
        val owner=Tile()
        val commentary=Tile()
        val extra=Tile()
        var enabled=true
        var toggles=0
        fun apply(tiles:List<Tile>, choice:Tile, audible:Boolean) {
            val writes=mutableListOf<Pair<Any,Boolean>>()
            applyComposedProgramme(tiles,choice,owner.source,audible,
                select={ tile,selected -> tile.selected=selected }, feed={ it.source }) { feed,value ->
                writes += feed to value
                if (feed === owner.source && enabled != value) {
                    enabled=value
                    toggles++
                }
            }
            assertSame(choice,tiles.single { it.selected })
            assertEquals(listOf(owner.source to audible),writes.filter { it.first === owner.source })
            assertTrue(writes.filter { it.first !== owner.source }.none { it.second })
        }
        repeat(3) {
            apply(listOf(owner,commentary),commentary,true)
            apply(listOf(owner,extra,commentary),commentary,true)
            apply(listOf(owner,commentary),owner,true)
        }
        assertEquals(0,toggles)
        apply(listOf(owner,commentary),owner,false)
        apply(listOf(owner,extra,commentary),owner,false)
        assertEquals(1,toggles)
        apply(listOf(owner,commentary),owner,true)
        assertEquals(2,toggles)
    }
}
