package app.grandvisor

import app.grandvisor.scene.SceneGraphicsOwners

import org.junit.Assert.*
import org.junit.Test

class PlanA31RetirementTest {

    @Test fun pendingAndFailedGraphicsOwnersCannotProveCleanRetirement() {
        val owners=SceneGraphicsOwners()
        val id=owners.newId()
        owners.record(id,SceneGraphicsOwners.Owner("test",1,1,1,1,1,16,16,16,16))
        val initial=owners.retirementCheckpoint()
        fun result(before:SceneGraphicsOwners.RetirementCheckpoint)=
            org.json.JSONObject().put("result","ZERO_OBSERVED").also {
                PlanA31Retirement.bindGraphics(it,before,owners)
            }.getString("result")
        owners.beginRetirement(id)
        assertEquals("STILL_LIVE",result(initial))
        owners.remove(id,1)
        assertEquals("UNVERIFIED",result(initial))
        assertEquals("ZERO_OBSERVED",result(owners.retirementCheckpoint()))
    }

    private val engine=LongArray(12).also { it[11]=1 }
    private val fragments=LongArray(38).also { it[0]=5000 }
    private val hud=LongArray(5)

    @Test fun idlePoolIsSeparateAndUnknownInputsNeverClaimZero() {
        val result=PlanA31Retirement.sample(engine,fragments,hud,0 to 0L,0)
        assertEquals("ZERO_OBSERVED",result.getString("result"))
        assertEquals(5000,result.getInt("fragmentIdleBytes"))
        for (row in listOf(
            PlanA31Retirement.sample(null,fragments,hud,0 to 0L,0),
            PlanA31Retirement.sample(engine,null,hud,0 to 0L,0),
            PlanA31Retirement.sample(engine,fragments,null,0 to 0L,0),
            PlanA31Retirement.sample(engine,fragments,hud,null,0),
            PlanA31Retirement.sample(engine,fragments,hud,0 to 0L,-1),
            PlanA31Retirement.sample(LongArray(12),fragments,hud,0 to 0L,0)))
            assertEquals("UNVERIFIED",row.getString("result"))
    }

    @Test fun audioAndDetachedPlayerMustRetireOnTheSameHostGeneration() {
        val empty=PlanA31Retirement.OwnerFence(5,0,0,0,0,false,false,false,false)
        fun result(before:PlanA31Retirement.OwnerFence,after:PlanA31Retirement.OwnerFence) =
            PlanA31Retirement.bindOwners(PlanA31Retirement.sample(engine,fragments,hud,0 to 0L,0),
                before,after).getString("result")
        assertEquals("ZERO_OBSERVED",result(empty,empty))
        assertEquals("OWNERSHIP_CHANGED",result(empty,empty.copy(generation=6)))
        assertEquals("OWNERSHIP_CHANGED",result(empty,empty.copy(audioTracks=1)))
        assertEquals("STILL_LIVE",result(empty.copy(localPlayers=1),empty))
        assertEquals("STILL_LIVE",result(empty.copy(audioDecoders=1),empty.copy(audioDecoders=1)))
        assertEquals("STILL_LIVE",result(empty.copy(cast=true),empty.copy(cast=true)))
    }

    @Test fun zeroRequiresAllLiveRustRegistrationsAndCronetOwnersToRetire() {
        fun result(registries:LongArray?,cronet:Int)=PlanA31Retirement.bindRegistries(
            PlanA31Retirement.sample(engine,fragments,hud,0 to 0L,0),registries,cronet).getString("result")
        val registry=LongArray(9).also{it[0]=1L}
        assertEquals("ZERO_OBSERVED",result(registry,0))
        assertEquals("UNVERIFIED",result(null,0))
        assertEquals("UNVERIFIED",result(LongArray(9),0))
        assertEquals("STILL_LIVE",result(registry,1))
        for(i in 1 until registry.size){
            registry[i]=1
            assertEquals("STILL_LIVE",result(registry,0))
            registry[i]=0
        }
    }

    @Test fun anyRemainingAllocationOrDecoderKeepsRetirementOpen() {
        for (array in listOf(engine,fragments,hud)) {
            val i=if(array===fragments) 1 else 0
            array[i]=1
            assertEquals("STILL_LIVE",PlanA31Retirement.sample(engine,fragments,hud,0 to 0L,0).getString("result"))
            array[i]=0
        }
        for (pair in listOf(1 to 0L,0 to 200L))
            assertEquals("STILL_LIVE",PlanA31Retirement.sample(engine,fragments,hud,pair,0).getString("result"))
        assertEquals("STILL_LIVE",PlanA31Retirement.sample(engine,fragments,hud,0 to 0L,1).getString("result"))
    }
}
