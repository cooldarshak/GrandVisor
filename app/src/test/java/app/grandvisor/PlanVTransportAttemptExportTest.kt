package app.grandvisor

import java.io.ByteArrayInputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class PlanVTransportAttemptExportTest {
    @Test fun requiresExactContentAndEndOfStream(){
        val bytes="transport record".toByteArray()
        assertTrue(PlanVTransportAttemptExport.exactBytes(ByteArrayInputStream(bytes),bytes))
        assertFalse(PlanVTransportAttemptExport.exactBytes(ByteArrayInputStream(bytes.copyOf(bytes.size-1)),bytes))
        assertFalse(PlanVTransportAttemptExport.exactBytes(ByteArrayInputStream(bytes+1),bytes))
        val changed=bytes.copyOf().also{it[2]=(it[2].toInt() xor 1).toByte()}
        assertFalse(PlanVTransportAttemptExport.exactBytes(ByteArrayInputStream(changed),bytes))
    }
    @Test fun handlesZeroLengthReadWithoutFalseMatch(){
        val input=object:InputStream(){
            private val source=ByteArrayInputStream(byteArrayOf(1,2))
            override fun read()=source.read()
            override fun read(b:ByteArray,off:Int,len:Int)=0
        }
        assertTrue(PlanVTransportAttemptExport.exactBytes(input,byteArrayOf(1,2)))
    }
}
