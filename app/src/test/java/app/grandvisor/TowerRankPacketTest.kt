package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class TowerRankPacketTest {
    @Test fun rejectionReusesExactlyOnePacketAndAcceptanceProhibitsAnyOtherRankOwner() {
        val frame=TowerRankPacket(3)
        frame.begin()
        val first=frame.prepare(3){3-it}
        assertArrayEquals(intArrayOf(3,2,1),first)
        assertSame(first,frame.prepare(3){error("duplicate rank pack")})
        assertThrows(IllegalStateException::class.java){frame.prepare(2){0}}
        frame.accept()
        assertThrows(IllegalStateException::class.java){frame.beforeReference()}
        assertThrows(IllegalStateException::class.java){frame.prepare(3){0}}
        assertThrows(IllegalStateException::class.java){frame.accept()}
        frame.begin()
        assertEquals(99,frame.prepare(1){99}[0])
        frame.beforeReference()
        assertThrows(IllegalStateException::class.java){frame.beforeReference()}
        assertThrows(IllegalStateException::class.java){frame.prepare(1){99}}
    }

    @Test fun failedPackingCannotPublishPartialRanks() {
        val frame=TowerRankPacket(2)
        frame.begin()
        assertThrows(IllegalStateException::class.java){frame.prepare(2){if (it==1) error("failed") else 2}}
        assertThrows(IllegalStateException::class.java){frame.accept()}
        assertArrayEquals(intArrayOf(5,6),frame.prepare(2){5+it})
        frame.accept()
    }
}
