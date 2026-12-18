package app.grandvisor.tiled

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class NativePlanVPrefixDigestAndroidTest {
    @Test fun nativeUnitOffersBinaryDigestNotBase64Certificate() {
        val bytes=ByteArray(119){i -> i.toByte()}
        val unit=requireNotNull(NativeFragmentLease.build(bytes.size){it.put(bytes)})
        val expected=MessageDigest.getInstance("SHA-256").digest(bytes)
        // Move the shared private cursor, then hash the entire immutable extent.
        unit.readTo(ByteArray(10),0,40,10)
        assertArrayEquals(expected,unit.sha256Bytes())
        val read=ProgressiveCmafLocalRead(1,1,0,-1,{true},{error("unexpected poison")})
        var transferred=false
        try {
            transferred=read.offer(0,unit)
            assertTrue("native prefix must not parse Base64 as hex",transferred)
            assertEquals(ProgressiveCmafLocalRead.PreparedTransfer.QUEUED_NATIVE_UNIT,read.preparedTransfer())
            val parent=ByteArray(151)
            bytes.copyInto(parent,148,116,119)
            val descriptor=java.nio.ByteBuffer.allocate(132).putInt(1).putInt(148)
                .putInt(116).putInt(3).put(bytes,0,116).array()
            val view=ProgressiveCmafView(parent.size,descriptor,
                {dst,off,start,n->parent.copyInto(dst,off,start,start+n)},{})
            assertTrue("complete parent must affirm exactly the binary prefix proof",read.finish(view))
            val delivered=ByteArray(bytes.size)
            assertEquals(bytes.size,read.read(delivered,0,delivered.size))
            assertArrayEquals(bytes,delivered)
        } finally {
            try { read.close() } finally { if(!transferred)unit.close() }
        }
    }
}
