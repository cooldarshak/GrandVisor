package app.grandvisor

import org.junit.Assert.*
import org.junit.Test

class NativeA3BoundaryReceiptTest {
    @Test fun exactNativeExtentAndDroppedReceiptsRemainDistinct(){
        val values=LongArray(82)
        values[0]=7;values[2]=2;values[3]=1;values[4]=64;values[5]=88;values[8]=3;values[9]=200;values[11]=1
        val json=NativeA3BoundaryReceipt.fields(7,100,1_000_000_100,values)
        assertEquals("COMPLETE_INSTRUMENTED_SUBWINDOW",json.getString("status"))
        val row=json.getJSONArray("operations").getJSONObject(0)
        assertEquals(2.0,row.getDouble("callsPerSecond"),0.0)
        assertEquals(152.0,row.getDouble("jniCopiedBytesPerSecond"),0.0)
        assertEquals(3L,row.getLong("instrumentedLockAcquisitions"))
        assertEquals(1L,row.getLong("observedContendedAcquisitions"))
        values[1]=1
        assertEquals("PARTIAL_DROPPED_CALLS",NativeA3BoundaryReceipt.fields(7,100,200,values).getString("status"))
        values[3]=3
        assertEquals("UNAVAILABLE",NativeA3BoundaryReceipt.fields(7,100,200,values).getString("status"))
        assertEquals("UNAVAILABLE",NativeA3BoundaryReceipt.fields(8,100,200,values).getString("status"))
    }
}
