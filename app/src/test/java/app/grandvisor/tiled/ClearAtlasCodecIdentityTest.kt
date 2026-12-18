package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ClearAtlasCodecIdentityTest {
    @Test fun strictSessionAndExactClearParameterIdentity() {
        assertEquals(12L, ClearAtlasCodecIdentity.session(ClearAtlasCodecIdentity.representationId(12)))
        for (id in listOf(null,"archive-grid","archive-grid-0","archive-grid-01","archive-grid-+1","archive-grid-1:other","archive-grid--1"))
            assertNull(ClearAtlasCodecIdentity.session(id))
        val sets = listOf(32,33,34).map { ClearAtlasCodecIdentity.nalFingerprint(it,byteArrayOf(it.toByte(),1)) }
        val fingerprint = ClearAtlasCodecIdentity.fingerprint(sets)
        assertNotNull(fingerprint)
        assertEquals(fingerprint,ClearAtlasCodecIdentity.fingerprint(sets.reversed()))
        assertNotEquals(fingerprint,ClearAtlasCodecIdentity.fingerprint(sets.take(2)+
            ClearAtlasCodecIdentity.nalFingerprint(34,byteArrayOf(34,2))))
        assertNull(ClearAtlasCodecIdentity.fingerprint(sets.take(2)))
        assertNull(ClearAtlasCodecIdentity.fingerprint(sets.take(2)+sets.first()))
        assertNull(ClearAtlasCodecIdentity.fingerprint(sets.take(2)+"pps:UNKNOWN"))
    }
}
