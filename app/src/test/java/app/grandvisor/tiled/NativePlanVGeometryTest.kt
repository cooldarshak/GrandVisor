package app.grandvisor.tiled

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

class NativePlanVGeometryTest {
    private val cells = listOf(
        HevcTizenGridComposer.CellSelection(1,2,1,0),
        HevcTizenGridComposer.CellSelection(0,0,0,0)
    )
    private val geometry = NativeClearArchiveJob.Geometry(128,64,listOf(1,1),listOf(1),cells)
    private val inits = listOf(byteArrayOf(1,2), byteArrayOf(3,4,5))
    private val reports = List(2) { CmafBoxInspector.Report(null, emptyList(), emptyList(),
        emptyList(), emptyList(), false, emptyList()) }

    private fun request() = HevcClearCmafGridComposer.Request(
        inits.mapIndexed { i, bytes ->
            HevcClearCmafGridComposer.Feed(bytes, listOf(byteArrayOf(1)), "fixture-$i", reports[i])
        }, HevcOutputGridDimensions(2, 1), cells)

    @Test fun preparedTailKeepsAllWireVariantsAndDynamicFieldsExact() {
        for (seam in listOf(false,true)) {
            val geo=geometry.copy(loopAcrossTiles=seam)
            val prepared=NativeClearArchiveJob.PreparedLayout.create(geo,2)
            for (count in 1..4) for (progressive in listOf(false,true)) {
                if (progressive && count!=1) continue
                val media=List(2){ i -> List(count){j -> byteArrayOf(i.toByte(),j.toByte(),9)} }
                val seq=0xfffffff0L + count
                val actual=NativeClearArchiveJob.encodeParts(9,seq,30000,1001,geo,inits,media,progressive,prepared)
                val expected=ByteBuffer.allocate(actual.size).order(ByteOrder.BIG_ENDIAN)
                expected.put(byteArrayOf(71,66,67,when {
                    progressive && seam -> 0x35
                    progressive -> 0x34
                    seam -> 0x33
                    count>1 -> 0x32
                    else -> 0x31
                }.toByte()))
                expected.putInt(9).putInt(seq.toInt()).putInt(128).putInt(64).putInt(30000).putInt(1001)
                expected.putShort(2).putShort(2).putShort(1).putShort((if(count==1&&!seam) 0 else count).toShort())
                expected.putInt(1).putInt(1).putInt(1)
                expected.putShort(0).putShort(0).putShort(1).putShort(2)
                for (i in inits.indices) {
                    expected.putInt(inits[i].size).putInt(count*(3+if(count>1)4 else 0))
                    expected.put(inits[i])
                    media[i].forEach { bytes ->
                        if(count>1)expected.putInt(bytes.size)
                        expected.put(bytes)
                    }
                }
                assertFalse(expected.hasRemaining())
                val bytes=ByteBuffer.allocate(actual.size)
                actual.arrays.forEach{bytes.put(it)}
                assertArrayEquals(expected.array(),bytes.array())
                assertEquals(actual.size,NativeClearArchiveJob.windowSize(prepared,inits,media))
            }
        }
    }

    @Test fun geometryCacheRejectsChangedExactInputsAndOwner() {
        val cache=NativeClearGeometryCache()
        val prior=byteArrayOf(1,2,3)
        val req=request()
        fun prepare(epoch:Long=1, value:HevcClearCmafGridComposer.Request=req,
                    p:ByteArray?=prior) = cache.prepare(epoch,value,p){geometry}
        val first=prepare()
        assertSame(first,prepare(value=req.copy(firstOutputSequenceNumber=2)))
        assertEquals(1L,cache.hits)
        assertNotSame(first,prepare(value=req.copy(outputTrackId=2)))
        val changed=prepare()
        inits[0][0]=8
        assertNotSame(changed,prepare())
        val initialized=prepare()
        prior[0]=9
        assertNotSame(initialized,prepare())
        val epoch=prepare()
        assertNotSame(epoch,prepare(epoch=2))
        val freshReport=req.feeds[0].copy(validatedInitialization=reports[0].copy())
        val current=prepare()
        assertNotSame(current,prepare(value=req.copy(feeds=listOf(freshReport,req.feeds[1]))))
        val layout=prepare()
        cache.clear()
        assertNotSame(layout,prepare())
    }

    @Test fun immutableLayoutCannotBeReusedAfterGeometryChanges() {
        val width=mutableListOf(1,1)
        val mutable=geometry.copy(columns=width)
        val layout=NativeClearArchiveJob.PreparedLayout.create(mutable,2)
        width[0]=2
        val media=List(2){listOf(byteArrayOf(1))}
        assertTrue(runCatching {
            NativeClearArchiveJob.encodeParts(1,1,50,1,mutable,inits,media,prepared=layout)
        }.exceptionOrNull() is IllegalArgumentException)
        assertEquals(listOf(1,1),layout.geometry.columns)
    }

    @Test fun fullCanvasHasDistinctPacketAndCacheIdentity() {
        val cache = NativeClearGeometryCache()
        val request = request()
        val normal = cache.prepare(1, request, null) { geometry }
        val full = cache.prepare(1, request.copy(fullCodedCanvas = true), null) {
            geometry.copy(fullCodedCanvas = true)
        }
        assertNotSame(normal, full)
        for (count in 1..NativeClearArchiveJob.MAX_WINDOW) {
            val header = ByteBuffer.wrap(full.header(1, 1, 50, 1, count, progressive = false))
            assertEquals(0x8000 or (if (count == 1) 0 else count), header.getShort(34).toInt() and 0xffff)
        }
    }

    @Test fun exactOffsetFastAndOverflowBranchesMatchIndependentIntegers() {
        val extremes=listOf(Long.MIN_VALUE,-123456L,-1L,0L,1L,123456L,Long.MAX_VALUE)
        for (a in extremes) for (b in extremes) for (c in extremes) for (d in extremes)
            for (masterScale in listOf(1L,90000L,Long.MAX_VALUE))
                for (feedScale in listOf(1L,1000L,Long.MAX_VALUE)) {
                    fun bi(v:Long)=BigInteger.valueOf(v)
                    val expected=bi(b).multiply(bi(masterScale)).subtract(bi(a).multiply(bi(feedScale)))==
                        bi(d).multiply(bi(masterScale)).subtract(bi(c).multiply(bi(feedScale)))
                    assertEquals(expected,HevcPictureSequenceAligner.sameExactOffset(a,b,c,d,masterScale,feedScale))
                }
        assertEquals(-1L,scaleHevcMicrosToTicks(-19L,90000L))
        assertEquals(Long.MAX_VALUE,scaleHevcMicrosToTicks(Long.MAX_VALUE,1000000L))
        assertEquals(Long.MIN_VALUE,scaleHevcMicrosToTicks(Long.MIN_VALUE,1000000L))
    }
}
