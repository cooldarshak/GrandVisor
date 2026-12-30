package app.grandvisor

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

/** JNI regression on the same Android TLS gate; no synthetic performance
 * claim. Repeated failed native opens must never exhaust the 12 slots. */
internal object NativePlanRTransportRegression {
    // A confirmed socket failure now has its own non-capacity wire status.
    // Keep timeout and unknown I/O distinct; local runtime, trust rejection,
    // cancellation (except the explicit QUIC case) and capacity are not accepted.
    private fun ordinaryFailure(code:Long)=code == -10L||code == -3L||code == -2L
    fun verify() {
        val port=ServerSocket(0,1,InetAddress.getByName("127.0.0.1")).use{it.localPort}
        val packet=ByteArrayOutputStream().also{bytes->
            DataOutputStream(bytes).use{out->
                val uri="https://127.0.0.1:$port/".toByteArray(Charsets.UTF_8)
                out.writeInt(uri.size);out.write(uri);out.writeInt(0)
            }
        }.toByteArray()
        try{
            for(mode in 1..3){
                assertTrue("Native transport setup mode=$mode",NativePlanRMediaSource.prepare(mode))
                // HTTP/1.1 and HTTP/2 must actually enter reqwest send() with
                // the configured read timeout. More than the full slot cap
                // failed opens catches the old leaked reservations.
                if(mode!=3)repeat(13){
                    val spans=LongArray(10){-1}
                    val code=NativePlanRHttp.openTimed(mode,packet,false,0L,-1L,false,spans)
                    if(code>0L)NativePlanRHttp.closeTimed(code,spans)
                    assertTrue("Expected ordinary connection failure, mode=$mode code=$code",ordinaryFailure(code))
                    assertTrue(spans[0]>=0 && spans[1]>=0 && spans[3]>=0)
                    assertEquals(-1L,spans[2])
                    assertTrue(spans.drop(4).all{it == -1L})
                }
                // QUIC may have no server. Interrupt the initiating JNI thread
                // after send has been polled; cancellation must release it.
                if(mode==3){
                    val owner=Thread.currentThread()
                    val canceller=Thread{try{Thread.sleep(150);owner.interrupt()}catch(_:InterruptedException){}}
                    canceller.start()
                    try{
                        val code=NativePlanRHttp.open(mode,packet,false,0L,-1L)
                        if(code>0L)NativePlanRHttp.close(code)
                        assertTrue("QUIC failure/cancellation code=$code",code == -6L||ordinaryFailure(code))
                    }finally{
                        canceller.interrupt()
                        // Clear any test-owned interrupt, then ensure the
                        // helper cannot interrupt later tests.
                        Thread.interrupted()
                        // The owner interrupt can race the first clear; join
                        // again once if necessary, always with a bounded wait.
                        try{canceller.join(2000)}catch(_:InterruptedException){canceller.join(2000)}
                        Thread.interrupted()
                        assertTrue(!canceller.isAlive)
                    }
                }
                val metrics=checkNotNull(NativePlanRHttp.metrics(mode))
                assertEquals("Native transport metrics schema",11,metrics.size)
                assertEquals("Each failed request must acquire a slot",if(mode==3)1L else 13L,metrics[0])
                assertEquals("Sequential requests peak at one slot",1L,metrics[1])
                assertEquals(0L,metrics[2])
                assertEquals(0L,metrics[3])
                // Failed opens must not accept or discard bytes, retire a published
                // response, or leave an open reservation behind.
                assertArrayEquals("Failed-open byte and slot counts",LongArray(4),metrics.copyOfRange(7,11))
                if(mode==3)assertEquals(-1L,metrics[6]) else assertTrue(metrics[6]>0)
                NativePlanRMediaSource.retire()
                assertTrue(NativePlanRHttp.metrics(mode)==null)
                assertEquals(-7L,NativePlanRHttp.open(mode,packet,false,0L,-1L))
            }
            assertTrue(NativePlanRMediaSource.prepare(1))
            val last=NativePlanRHttp.open(1,packet,false,0L,-1L)
            if(last>0L)NativePlanRHttp.close(last)
            assertTrue("Capacity must still be available, code=$last",ordinaryFailure(last))
        }finally{NativePlanRMediaSource.retire();packet.fill(0)}
    }
}
