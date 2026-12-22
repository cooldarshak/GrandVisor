package app.grandvisor.tiled

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ClearAtlasFillerAccountingTest {
    private fun box(type: String, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(8+payload.size).putInt(8+payload.size)
            .put(type.toByteArray(Charsets.US_ASCII)).put(payload).array()
    private fun nal(prefix: Int, length: Int, type: Int = 1): ByteArray {
        val p = ByteBuffer.allocate(4).putInt(length).array().copyOfRange(4-prefix,4)
        return p + byteArrayOf((type shl 1).toByte(),1) + ByteArray(length-2)
    }
    private fun check(bytes: ByteArray, prefix: Int, mask: BooleanArray,
                      sizes: LongArray) = ClearAtlasFillerAccounting.measure(bytes.size,prefix,mask,sizes.size,
        { sizes[it] }) { target, start, count -> bytes.copyInto(target,0,start,start+count) }

    @Test fun countsExactRasterFillerEvenWhenItPrecedesSelectedTile() {
        for (prefix in 1..4) {
            val sample = nal(prefix,7)+nal(prefix,11)+nal(prefix,3)
            val bytes = box("moof",byteArrayOf(1,2))+box("mdat",sample+sample)
            val result = check(bytes,prefix,booleanArrayOf(true,false,false),longArrayOf(sample.size.toLong(),sample.size.toLong()))!!
            assertEquals(2,result.samples)
            assertEquals(1,result.fillerCells)
            assertEquals(2L*(prefix+7),result.fillerBytes)
            assertEquals(2L*(2*prefix+14),result.uniqueBytes)
            assertEquals(18L,result.containerBytes)
            assertArrayEquals(longArrayOf(2L * (prefix + 7), 2L * (prefix + 11), 2L * (prefix + 3)),
                result.cellBytes)
            assertEquals(6L, result.nalTypes[1])
            assertEquals(6L, result.temporalLayers[0])
            assertEquals(bytes.size.toLong(),result.uniqueBytes+result.fillerBytes+result.containerBytes)
        }
    }

    @Test fun rejectsUnknownOrInconsistentLayoutWithoutCountingPayload() {
        val sample = nal(4,3)+nal(4,8)
        val bytes = box("moof",byteArrayOf())+box("mdat",sample)
        assertNull(check(bytes,4,booleanArrayOf(false),longArrayOf(sample.size.toLong())))
        assertNull(check(bytes,4,booleanArrayOf(true,true),longArrayOf(sample.size.toLong())))
        assertNull(check(bytes,4,booleanArrayOf(false,true),longArrayOf(sample.size.toLong()-1)))
        assertNull(check(bytes.copyOf(bytes.size-1),4,booleanArrayOf(false,true),longArrayOf(sample.size.toLong())))
        val bad = box("moof",byteArrayOf())+box("mdat",nal(4,3,32)+nal(4,8))
        assertNull(check(bad,4,booleanArrayOf(false,true),longArrayOf(sample.size.toLong())))
        assertNull(ClearAtlasFillerAccounting.measure(bytes.size,4,BooleanArray(440),100,
            { 1L }) { _,_,_ -> error("must not read over-budget fixture") })
    }
}
