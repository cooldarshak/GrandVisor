package app.grandvisor.tiled

import org.junit.Assert.*
import org.junit.Test

class ClearMediaDigestTest {
    @Test fun exactProofDigestMatchesKnownSha256AndDetectsMutation(){
        val bytes="abc".toByteArray(Charsets.UTF_8)
        val expected="ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0="
        assertEquals(expected,ClearMediaDigest.digest(bytes))
        assertEquals(expected,ClearCompositionCertificates.digest(bytes))
        bytes[1]='x'.code.toByte()
        assertNotEquals(expected,ClearMediaDigest.digest(bytes))
    }
}
