package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class PlanJTraceCoverageTest {
    private fun varint(n:Long):ByteArray {
        var x=n
        val result=ArrayList<Byte>()
        while(x>=128){result.add(((x and 127) or 128).toByte());x=x ushr 7}
        result.add(x.toByte())
        return result.toByteArray()
    }
    private fun scalar(f:Int,v:Long)=varint(f.toLong()*8)+varint(v)
    private fun nested(f:Int,bytes:ByteArray)=varint(f.toLong()*8+2)+varint(bytes.size.toLong())+bytes
    private fun packet(bytes:ByteArray)=nested(1,scalar(10,1)+bytes)
    private fun checkTrace(bytes:ByteArray,mode:String)=PlanJTraceCoverage.inspect(bytes.inputStream(),bytes.size.toLong(),mode,123)
    @Test fun nativeRequiresThreeSnapshotsAndNoMissingIndexes() {
        fun sample(index:Long,pid:Long=123,continued:Long=0)=packet(nested(37,scalar(7,index)+scalar(6,continued)+nested(5,scalar(1,pid)+scalar(9,100+index)+nested(2,scalar(1,1)))))
        assertTrue(checkTrace(sample(0)+sample(1)+sample(2),"NATIVE").valid)
        assertFalse(checkTrace(sample(0)+sample(2)+sample(3),"NATIVE").valid)
        assertFalse(checkTrace(sample(0)+sample(1)+sample(2,456),"NATIVE").valid)
        assertFalse(checkTrace(sample(0)+sample(1)+sample(2,continued=1),"NATIVE").valid)
    }
    @Test fun javaRequiresTargetObjectsRootsTypesAndCompleteGraph() {
        fun heap(pid:Long=123,more:Long=0,roots:Boolean=true)=packet(nested(56,scalar(1,pid)+scalar(5,more)+nested(2,scalar(1,1))+(if(roots)nested(7,scalar(2,1))else byteArrayOf())+nested(9,scalar(1,1))))
        assertTrue(checkTrace(heap(),"JAVA").valid)
        assertFalse(checkTrace(heap(456),"JAVA").valid)
        assertFalse(checkTrace(heap(more=1),"JAVA").valid)
        assertFalse(checkTrace(heap(roots=false),"JAVA").valid)
    }
    @Test fun incompleteGraphsCannotBorrowRootsOrTypesFromAnotherGraph(){
        fun graph(index:Long,more:Long,objects:Boolean,roots:Boolean,types:Boolean)=packet(nested(56,
            scalar(1,123)+scalar(5,more)+scalar(6,index)+
            (if(objects)nested(2,scalar(1,1))else byteArrayOf())+
            (if(roots)nested(7,scalar(2,1))else byteArrayOf())+
            (if(types)nested(9,scalar(1,1))else byteArrayOf())))
        assertTrue(checkTrace(graph(0,1,true,false,false)+graph(1,0,false,true,true),"JAVA").valid)
        assertFalse(checkTrace(graph(0,0,true,false,false)+graph(0,0,false,true,true),"JAVA").valid)
        assertFalse(checkTrace(graph(0,1,true,false,false)+graph(2,0,false,true,true),"JAVA").valid)
    }
    @Test fun systemRequiresTargetSchedAndFramePayload() {
        val sched=packet(nested(1,nested(4,nested(3,varint(123)))))
        val frame=packet(nested(76,nested(4,scalar(4,123))))
        assertTrue(checkTrace(sched+frame,"SYSTEM").valid)
        assertFalse(checkTrace(sched,"SYSTEM").valid)
        assertFalse(checkTrace(frame,"SYSTEM").valid)
        assertFalse(checkTrace(sched+packet(nested(76,nested(4,scalar(4,456)))),"SYSTEM").valid)
    }
    @Test fun truncatedOrCompressedPacketsDoNotQualify() {
        assertFalse(checkTrace(packet(nested(50,byteArrayOf(1))),"JAVA").valid)
        assertTrue(runCatching{checkTrace(byteArrayOf(10,99,1),"SYSTEM")}.isFailure)
        assertTrue(runCatching{PlanJTraceCoverage.inspect(byteArrayOf(10,0).inputStream(),2,"SYSTEM",123){true}}.isFailure)
    }
}
