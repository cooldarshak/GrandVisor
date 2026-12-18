package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlaybackControlEffectPolicyTest {
    @Test fun kotlinMatchesSharedNativeControlVectors() {
        val stream=checkNotNull(javaClass.getResourceAsStream("/a2-control-decisions.csv"))
        val p=PlaybackControlEffectPolicy
        stream.bufferedReader().useLines { lines ->
            lines.filterNot{it.startsWith("#")}.forEach{line->
                val v=line.split(',')
                fun b(i:Int)=v[i].toBooleanStrict()
                val actual=when(v[0]){
                    "quality"->p.quality(v[1].toInt(),v[2].toInt(),b(3))
                    "audio"->p.audio(b(1),b(2))
                    "cast"->p.castPrepare(b(1),b(2),b(3))
                    "speed"->p.speed(v[1].toFloat(),v[2].toFloat(),b(3),b(4))
                    "decoder"->p.decoder(b(1),b(2),b(3),b(4))
                    else->error("Unknown vector $line")
                }
                assertEquals(line,v[5],actual.name)
            }
        }
    }

    @Test fun sameRequestIsNoOpOnlyForExactHealthyLocalState() {
        val p=PlaybackControlEffectPolicy
        val no=PlaybackControlEffectPolicy.Decision.NO_CHANGE
        val apply=PlaybackControlEffectPolicy.Decision.APPLY
        assertEquals(no,p.quality(2,2,false))
        assertEquals(apply,p.quality(2,2,true))
        assertEquals(apply,p.quality(2,3,false))
        assertEquals(no,p.decoder(true,true,false,false))
        assertEquals(apply,p.decoder(true,false,false,false))
        assertEquals(apply,p.decoder(true,true,true,false))
        assertEquals(apply,p.decoder(true,true,false,true))
        assertEquals(no,p.speed(1f,1f,false,false))
        assertEquals(apply,p.speed(1f,1f,true,false))
        assertEquals(apply,p.speed(1f,1f,false,true))
        assertEquals(PlaybackControlEffectPolicy.Decision.INVALID,p.speed(1f,Float.NaN,false,false))
        assertEquals(PlaybackControlEffectPolicy.Decision.STALE,p.audio(false))
    }
    @Test fun nativeSelectionRetiresOnRouteLossOrCastPreparation() {
        val p=PlaybackControlEffectPolicy
        assertTrue(p.retireNativeSelection(true,false,1))
        assertTrue(p.retireNativeSelection(true,true,5))
        assertFalse(p.retireNativeSelection(true,true,1))
        assertFalse(p.retireNativeSelection(false,false,5))
    }
    @Test fun pendingAudioOnlyJoinsExactPlayerProgrammeAndRoute() {
        val owner=Any();val archive=Any();val tile=Any();val baked=Any();val relay=Any();val native=Any()
        val pending=PendingArchiveAudioIntent(owner,archive,tile,"camera",true,baked,relay,native)
        assertTrue(pending.matches(owner,archive,tile,"camera",true,baked,relay,native))
        assertFalse(pending.matches(owner,archive,tile,"camera",false,baked,relay,native))
        assertFalse(pending.matches(owner,archive,Any(),"camera",true,baked,relay,native))
        assertFalse(pending.matches(owner,archive,tile,"camera",true,baked,Any(),native))
        assertFalse(pending.matches(owner,Any(),tile,"camera",true,baked,relay,native))
    }
    @Test fun nativeReceiptsRejectUnownedAudioInvalidSpeedAndCast(){
        val p=PlaybackControlEffectPolicy
        assertNull(p.nativeReceipt(2,0,0,0,1))
        assertEquals(PlaybackControlEffectPolicy.Decision.STALE,p.nativeReceipt(2,0,0,0,3))
        assertNull(p.nativeReceipt(2,0,0,3,1))
        assertEquals(PlaybackControlEffectPolicy.Decision.NO_CHANGE,p.nativeReceipt(2,0,0,3,2))
        assertNull(p.nativeReceipt(3,1f.toRawBits(),Float.NaN.toRawBits(),0,1))
        assertEquals(PlaybackControlEffectPolicy.Decision.INVALID,p.nativeReceipt(3,1f.toRawBits(),Float.NaN.toRawBits(),0,4))
        assertNull(p.nativeReceipt(5,0,0,1,2))
        assertNull(p.nativeReceipt(4,0,0,16,1))
    }
    @Test fun settingReceiptsLeaveEqualityAndRetryToTheBoundReducer() {
        val p=PlaybackControlEffectPolicy
        // Exercise the decoder separately from the Rust policy vectors.
        for (op in listOf(1,3,6)) {
            val value=if(op==3) 1f.toRawBits() else 1
            for (prior in listOf(value,2)) {
                assertEquals(PlaybackControlEffectPolicy.Decision.APPLY,p.nativeReceipt(op,prior,value,0,1))
                assertEquals(PlaybackControlEffectPolicy.Decision.NO_CHANGE,p.nativeReceipt(op,prior,value,0,2))
                for (wire in listOf(0,3,4,5)) assertNull(p.nativeReceipt(op,prior,value,0,wire))
            }
            assertNull(p.nativeReceipt(op,value,value,16,1))
        }
        assertNull(p.nativeReceipt(1,0,-1,0,1))
        assertNull(p.nativeReceipt(6,-1,0,0,2))
        assertNull(p.nativeReceipt(4,0,0,3,1))
        for (speed in listOf(0f,-1f,Float.POSITIVE_INFINITY,Float.NaN))
            assertNull(p.nativeReceipt(3,1f.toRawBits(),speed.toRawBits(),0,1))
    }
}
