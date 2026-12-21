package app.grandvisor.tiled

import app.grandvisor.tiled.FiniteArchiveMetadataReuse.WarmAdmission
import org.junit.Assert.*
import org.junit.Test

class ArchiveDistantPressureTest {
    private val us=5_760_000L
    private val mib=1024L*1024
    private fun key(n:Int)=FiniteArchiveMetadataReuse.FragmentKey(
        "f1/$n",0,-1,"init1080",n*us,us,0)

    @Test fun repeated253And254AreDistantEvenWhenAdjacentToTheDownloadHead() {
        var now=0L
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=cache.scope("agent","auth","ent")
        val ticket=scope.fragmentTicket()!!
        val position=1_428_446_000L
        scope.playbackPosition(position)
        // #29. A 32 MiB tier with 31,660,100 resident bytes. Scale to
        // KiB for this test. Actual opens used 4,595,771 and 4,022,852 B.
        val cap=32_768L
        assertTrue(scope.rememberReplayFragment(key(247),ByteArray(31660100/1024),
            60_000,cap,ticket,"wifi",false,programme=true))
        assertNotNull(scope.fragment(key(247),cap,"wifi"))
        fun admit(group:Int,bytes:Int=4022852,speed:Float=1f)=
            scope.warmAdmission(bytes/1024L,key(group).startUs,us,speed,spare=false)
        repeat(5) {
            scope.playbackPosition(position)
            assertEquals(WarmAdmission.DISTANT_PRESSURE,admit(253,4595771))
            assertEquals(WarmAdmission.DISTANT_PRESSURE,admit(254))
            assertEquals(WarmAdmission.ALLOW,admit(248))
            assertEquals(WarmAdmission.ALLOW,admit(249))
            now+=400
        }
        assertTrue(scope.sourceStats().contains("clockDeferrals=10"))
        assertEquals(WarmAdmission.ALLOW,admit(253,speed=3f))
        assertEquals(WarmAdmission.ALLOW,admit(253,speed=Float.NaN))
        now+=2_001
        assertEquals(WarmAdmission.ALLOW,admit(253)) // stale playhead
        scope.playbackPosition(key(253).startUs)
        assertEquals(WarmAdmission.ALLOW,admit(254)) // committed seek
        assertNull(scope.fragment(key(247).copy(initDigest="init720"),cap,"wifi"))
        assertNull(scope.fragment(key(247),cap,"mobile"))
        cache.clear()
        assertEquals(WarmAdmission.RETIRED,admit(253))
    }

    @Test fun growingDistantReplacementEvictsFartherCopyBeforeNearCamera() {
        val cache = FiniteArchiveMetadataReuse(replaySnapshots = true) { 0L }
        val scope = cache.scope("agent", "auth", "ent")
        val ticket = scope.fragmentTicket()!!
        scope.playbackPosition(key(247).startUs)
        fun put(group: Int, size: Int, programme: Boolean) =
            scope.rememberReplayFragment(key(group), ByteArray(size), 60_000, 3, ticket,
                "wifi", optional = !programme, programme = programme)
        assertTrue(put(248, 1, false))
        assertTrue(put(253, 1, true))
        assertTrue(put(254, 1, false))
        assertTrue(put(253, 2, true))
        assertEquals(3L, scope.retainedBytes())
        assertNotNull(scope.fragment(key(248), 3, "wifi"))
        assertEquals(2, scope.fragment(key(253), 3, "wifi")!!.size)
        assertNull(scope.fragment(key(254), 3, "wifi"))
        cache.clear()
    }

    @Test fun freshChangesProtectWideTierOnlyWithRealPressureAndHeadroom() {
        var now=0L
        val cache=FiniteArchiveMetadataReuse(replaySnapshots=true){now}
        val scope=cache.scope("agent","auth","ent")
        val ticket=scope.fragmentTicket()!!
        fun budget(heap:Long=420,wide:Boolean=false,enabled:Boolean=true)=
            scope.sourceBudget(3072*mib,heap*mib,enabled,wide)/mib
        assertEquals(64L,budget(wide=true))
        now=8_001
        scope.noteCameraEdit()
        assertEquals(32L,budget())
        scope.playbackPosition(key(247).startUs)
        assertTrue(scope.rememberReplayFragment(key(247),ByteArray(3),60_000,3,ticket,"wifi",false,programme=true))
        assertFalse(scope.rememberReplayFragment(key(253),ByteArray(2),60_000,3,ticket,"wifi",false,programme=true))
        assertTrue(scope.sourceStats().contains("distantBypassBytes=2"))
        assertEquals(64L,budget())
        assertEquals(32L,budget(enabled=false))
        assertEquals(8L,budget(heap=128))
        now+=7_999
        assertEquals(64L,budget())
        now+=2
        assertEquals(32L,budget())
        assertNotNull(scope.fragment(key(247),3,"wifi"))
        scope.trimFragments()
        assertFalse(scope.sourceStats().contains("distantBypassBytes=2"))
        assertEquals(32L,budget())
        cache.clear()
    }
}
