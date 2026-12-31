package app.grandvisor.cast

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import org.junit.Assert.*
import org.junit.Test

class RelaySocketDeadlineTest {
    @Test fun blockedResponseReleasesRetiredMediaLeaseAtDeadline() {
        ComposedCmafRelay("127.0.0.1", InetAddress.getLoopbackAddress(),
            liveHls = true, requestDeadlineMs = 2_000L).use { relay ->
            val old = ByteArray(16 * 1024 * 1024) { 7 }
            relay.publishResources(mapOf("view-0.ts" to old))
            val url = URL(URL(relay.url), "view-0.ts")
            Socket().use { client ->
                client.receiveBufferSize = 1024
                client.soTimeout = 5_000
                client.connect(InetSocketAddress(url.host, url.port))
                client.getOutputStream().apply {
                    write(("GET ${url.path} HTTP/1.1\r\nHost: ${url.host}\r\n\r\n").toByteArray())
                    flush()
                }
                val header = StringBuilder()
                val input = client.getInputStream()
                while (!header.endsWith("\r\n\r\n") && header.length < 4096) {
                    val byte = input.read()
                    check(byte >= 0) { "Response ended before headers" }
                    header.append(byte.toChar())
                }
                assertTrue(header.startsWith("HTTP/1.1 200 OK"))
                assertEquals(1, relay.resourceSnapshot().readers)
                relay.publishResources(mapOf("view-1.ts" to byteArrayOf(9)))
                assertEquals(old.size.toLong(), relay.resourceSnapshot().retiredPinnedBytes)
                assertEquals(7.toByte(), old[0])
                // Do not drain the 16 MiB response. The watchdog must close
                // the stalled writer and release its retired backing.
                val until = System.nanoTime() + 5_000_000_000L
                while (relay.resourceSnapshot().readers != 0 && System.nanoTime() < until)
                    Thread.sleep(20)
                assertEquals(0, relay.resourceSnapshot().readers)
                assertEquals(0L, relay.resourceSnapshot().retiredPinnedBytes)
                assertEquals(0.toByte(), old[0])
                assertEquals(0.toByte(), old.last())
                assertArrayEquals(byteArrayOf(9), URL(URL(relay.url), "view-1.ts").readBytes())
            }
        }
    }

    @Test fun authorizationRevocationWithdrawsServingBeforeResourceRetirement(){
        val relay=ComposedCmafRelay("127.0.0.1",InetAddress.getLoopbackAddress(),liveHls=true)
        val old=ByteArray(64){7}
        try{
            relay.publishResources(mapOf("view-0.ts" to old))
            val url=URL(URL(relay.url),"view-0.ts")
            assertArrayEquals(old,url.readBytes())
            relay.revokeServing()
            // The old immutable storage can still exist while the producer
            // retires, but no new reader may connect or publish.
            assertThrows(java.io.IOException::class.java){url.openConnection().apply{connectTimeout=1000;readTimeout=1000}.getInputStream().use{it.read()}}
            assertThrows(IllegalStateException::class.java){relay.publishResources(mapOf("view-1.ts" to byteArrayOf(1)))}
            assertEquals(7.toByte(),old[0])
        }finally{relay.close();relay.close()}
        // close() revokes serving immediately, but reader retirement is
        // deliberately asynchronous. Even after readBytes() returns, a
        // worker can still be releasing its lease. Require actual retirement
        // within the same deadline as the concurrent-retirement tests.
        val retiredBy=System.nanoTime()+5_000_000_000L
        while(!relay.retirementVerified()&&System.nanoTime()<retiredBy)Thread.sleep(10)
        assertTrue("Relay did not retire all sockets, executors and resource leases within 5s",relay.retirementVerified())
        assertEquals(0,relay.resourceSnapshot().readers)
        assertEquals(0L,relay.resourceSnapshot().retiredPinnedBytes)
        assertTrue("Retired media backing was not erased",old.all{it==0.toByte()})
    }

    @Test fun actualRelayRetirementIsAcknowledgedOnlyAfterServingAndReaderExit() = runBlocking<Unit> {
        for (live in listOf(false, true)) {
            val relay = ComposedCmafRelay("127.0.0.1", InetAddress.getLoopbackAddress(), liveHls = live)
            val inventory = CastRetirementInventory<ComposedCmafRelay>(2) { it.retirementVerified() }
            val bytes = ByteArray(16 * 1024 * 1024) { 12 }
            try {
                relay.publishResources(mapOf("fixture.m4s" to bytes))
                val url = URL(URL(relay.url), "fixture.m4s")
                Socket().use { client ->
                    client.receiveBufferSize = 1024
                    client.soTimeout = 5000
                    client.connect(InetSocketAddress(url.host, url.port))
                    client.getOutputStream().apply {
                        write(("GET ${url.path} HTTP/1.1\r\nHost: ${url.host}\r\n\r\n").toByteArray())
                        flush()
                    }
                    val header = StringBuilder()
                    while (!header.endsWith("\r\n\r\n") && header.length < 4096) {
                        val b = client.getInputStream().read()
                        check(b >= 0)
                        header.append(b.toChar())
                    }
                    assertTrue(header.startsWith("HTTP/1.1 200 OK"))
                    assertEquals(1, relay.resourceSnapshot().readers)
                    inventory.track(relay)
                    assertTrue(inventory.hasPending())
                    assertFalse(relay.retirementVerified())
                    val retirement = async(start = CoroutineStart.UNDISPATCHED) {
                        withTimeout(5_000L) { relay.awaitRetirement() }
                    }
                    relay.revokeServing()
                    assertFalse(relay.retirementVerified())
                    assertFalse("Revoking access alone must not wake a replacement", retirement.isCompleted)
                    assertThrows(java.io.IOException::class.java) {
                        url.openConnection().apply { connectTimeout = 1000; readTimeout = 1000 }.getInputStream().use { it.read() }
                    }
                    relay.close()
                    assertTrue(retirement.await())
                    assertFalse("Route replacement stays blocked until true retirement", inventory.hasPending())
                    assertEquals(0, relay.resourceSnapshot().readers)
                    assertTrue(bytes.all { it == 0.toByte() })
                }
            } finally { relay.close() }
        }
    }

    @Test fun admittedPartialRequestsAreClosedDuringConcurrentRetirement(){
        val address=InetAddress.getByName("127.0.0.1")
        repeat(8){
            val relay=ComposedCmafRelay("127.0.0.1",address)
            val clients=ArrayList<Socket>()
            try{
                val port=URL(relay.url).port
                repeat(6){
                    val client=Socket(address,port)
                    clients.add(client)
                    client.soTimeout=5000
                    client.getOutputStream().apply{write("GET ".toByteArray());flush()}
                }
                val admittedBy=System.nanoTime()+5_000_000_000L
                while(!clients.all{relay.hasAdmittedSocket(it.localPort)}&&System.nanoTime()<admittedBy)Thread.sleep(10)
                assertTrue(clients.all{relay.hasAdmittedSocket(it.localPort)})
                relay.close()
                val retiredBy=System.nanoTime()+5_000_000_000L
                while(!relay.retirementVerified()&&System.nanoTime()<retiredBy)Thread.sleep(10)
                assertTrue(relay.retirementVerified())
                for(client in clients){
                    // A read timeout is a failure, never evidence of closure.
                    val ended=try{client.getInputStream().read()==-1}catch(_:java.net.SocketException){true}
                    assertTrue("Retired partial HTTP client remains open",ended)
                }
            }finally{
                clients.forEach{runCatching{it.close()}}
                relay.close()
            }
        }
    }
}
