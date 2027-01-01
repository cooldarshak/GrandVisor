package app.grandvisor.tiled

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class CmafStreamingFramingTest{
    private fun box(size:Int,type:String)=ByteBuffer.allocate(8).putInt(size).put(type.toByteArray()).array()
    @Test fun fragmentedHeadersAndExtendedSize(){
        val ext=ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(20).array()
        val bytes=box(12,"moof")+ByteArray(4)+ext+ByteArray(4)
        for(chunk in 1..17){
            val parser=CmafStreamingFraming(bytes.size)
            var at=0
            while(at<bytes.size){
                val n=minOf(chunk,bytes.size-at)
                parser.accept(bytes,at,n);at+=n
            }
            parser.finish()
        }
    }
    @Test fun declaredExtentIsProvisionalAndTrailingDataInvalidatesIt(){
        val parser=CmafStreamingFraming(100)
        val headers=box(12,"moof")+ByteArray(4)+box(24,"mdat")
        parser.accept(headers,0,headers.size)
        assertEquals(36,parser.declaredTerminalMdatExtent)
        assertNull(parser.firstFramedMediaEnd)
        parser.accept(ByteArray(15),0,15)
        assertNull(parser.firstFramedMediaEnd)
        parser.accept(ByteArray(1),0,1)
        assertEquals(36,parser.firstFramedMediaEnd)
        parser.finish()
        assertEquals(36,parser.declaredTerminalMdatExtent)
        val tail=box(8,"free")
        parser.accept(tail,0,1)
        assertNull(parser.declaredTerminalMdatExtent)
        assertEquals(36,parser.firstFramedMediaEnd)
        parser.accept(tail,1,7)
        parser.finish()
    }
    @Test fun provisionalExtentRequiresOneMoofAndDeclaredMdat(){
        for(headers in listOf(
            box(24,"mdat"),
            box(8,"moov")+box(8,"moof")+box(24,"mdat"),
            box(8,"moof")+box(8,"moof")+box(24,"mdat"),
            box(8,"moof")+box(0,"mdat")
        )){
            val parser=CmafStreamingFraming(100)
            parser.accept(headers,0,headers.size)
            assertNull(parser.declaredTerminalMdatExtent)
        }
    }
    @Test fun badSizeAndTruncationFailClosed(){
        val invalid=CmafStreamingFraming(16)
        assertThrows(IllegalArgumentException::class.java){invalid.accept(box(7,"moof"),0,8)}
        val oversized=CmafStreamingFraming(16)
        assertThrows(IllegalArgumentException::class.java){oversized.accept(box(20,"mdat"),0,8)}
        val truncated=CmafStreamingFraming(32)
        truncated.accept(box(16,"mdat"),0,8)
        assertThrows(IllegalArgumentException::class.java){truncated.finish()}
    }
    @Test fun zeroSizedLastBoxEndsAtEof(){
        val parser=CmafStreamingFraming(16)
        val bytes=box(0,"mdat")+ByteArray(8)
        parser.accept(bytes,0,bytes.size);parser.finish()
    }
}
