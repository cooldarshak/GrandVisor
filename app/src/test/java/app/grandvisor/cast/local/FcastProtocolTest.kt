package app.grandvisor.cast.local

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.BufferedOutputStream
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FcastProtocolTest {
    @Test fun retainedLoadErrorsRequireDistinctScopedPlaybackIds() {
        val receipt = requireNotNull(FcastProtocol.retainedLoadError("incumbent", "candidate", "refused"))
        assertEquals("incumbent", receipt.getString("retainedPlaybackId"))
        assertEquals("candidate", receipt.getString("playbackId"))
        assertNull(FcastProtocol.retainedLoadError("incumbent", "incumbent", "refused"))
        assertNull(FcastProtocol.retainedLoadError("incumbent", null, "refused"))
        assertNull(FcastProtocol.retainedLoadError("incumbent", " ", "refused"))
        assertNull(FcastProtocol.retainedLoadError("incumbent", "x".repeat(81), "refused"))
        assertNull(FcastProtocol.retainedLoadError("", "candidate", "refused"))
    }

    @Test fun malformedThirdLoadCannotRejectThePendingReplacement() {
        val error = requireNotNull(FcastProtocol.retainedLoadError("A", "C", "refused", protectedCandidateId = "B"))
        assertEquals("A", error.getString("retainedPlaybackId"))
        assertEquals("C", error.getString("playbackId"))
        for (unsafeId in listOf("A", "B", null)) {
            assertNull(FcastProtocol.retainedLoadError("A", unsafeId, "refused", protectedCandidateId = "B"))
        }
    }

    @Test fun replacementCancellationMatchesBothLoadIds() {
        val request = JSONObject().put("action", "cancelReplacement")
            .put("retainedPlaybackId", "incumbent").put("playbackId", "candidate")
        assertTrue(FcastProtocol.matchesReplacementCancellation(request, "incumbent", "candidate"))
        assertFalse(FcastProtocol.matchesReplacementCancellation(request, "older", "candidate"))
        assertFalse(FcastProtocol.matchesReplacementCancellation(request, "incumbent", "newer"))
        assertFalse(FcastProtocol.matchesReplacementCancellation(request, "candidate", "incumbent"))
        assertFalse(FcastProtocol.matchesReplacementCancellation(request.put("playbackId", 42), "incumbent", "42"))
    }

    @Test fun rejectedOrClosedPlaybackLoadCannotBeReportedAsAdmitted() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = Socket()
        val link = FcastConnection(scope, socket, {}, {})
        try {
            // An unstarted writer is intentionally not draining the bounded queue.
            repeat(32) { assertTrue(link.sendPlaybackLoad(JSONObject().put("time", it), playing = false)) }
            assertFalse(link.tryPlaybackSample { error("A full control queue must skip optional sample creation") })
            assertFalse(link.sendPlaybackLoad(JSONObject(),playing = true,preserveOnBackpressure = true))
            assertFalse(socket.isClosed)
            assertTrue(link.send(FcastProtocol.TIMING,JSONObject().put("kind","health")))
            assertFalse(link.sendPlaybackLoad(JSONObject(), playing = true))
            assertTrue(socket.isClosed)
            assertFalse(link.sendPlaybackLoad(JSONObject(), playing = false))
        } finally { link.close(); scope.cancel() }
    }

    @Test fun advertisedReplayPreparationOnAnUnpairedLinkDoesNotConsumeControlCapacity() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val link = FcastConnection(scope, Socket(), {}, {})
        try {
            link.observeReplayPreparationCapability(JSONObject().put(FcastProtocol.REPLAY_PREPARATION_CAPABILITY, 1))
            assertFalse(link.canPrepareReplay)
            repeat(32) { assertFalse(link.cancelReplayPreparation("old", "new")) }
            repeat(32) { assertTrue(link.sendPlaybackLoad(JSONObject().put("time", it), playing = true)) }
        } finally { link.close(); scope.cancel() }
    }

    @Test fun readsPublishedLittleEndianSeekAndBodylessPauseEvenWhenTcpSplitsEveryByte() {
        val bytes = byteArrayOf(13, 0, 0, 0, 5) + "{\"time\":120}".toByteArray() + byteArrayOf(1, 0, 0, 0, 2)
        val fragmented = object : InputStream() {
            var cursor = 0
            override fun read(): Int = if (cursor == bytes.size) -1 else bytes[cursor++].toInt() and 255
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (cursor == bytes.size) return -1
                b[off] = bytes[cursor++]; return 1
            }
        }
        val seek = FcastProtocol.read(fragmented)!!
        assertEquals(FcastProtocol.SEEK, seek.opcode)
        assertEquals(120, seek.body!!.getInt("time"))
        assertEquals(FcastProtocol.PAUSE, FcastProtocol.read(fragmented)!!.opcode)
        assertNull(FcastProtocol.read(fragmented))
    }
    @Test fun rejectsHugeUnsignedLengthsAndTruncatedFramesBeforeAllocatingBody() {
        for (bytes in listOf(byteArrayOf(0, 0, 0, 0), byteArrayOf(-1, -1, -1, -1), byteArrayOf(1, -128, 0, 0))) {
            assertThrows(IllegalArgumentException::class.java) { FcastProtocol.read(ByteArrayInputStream(bytes)) }
        }
        assertThrows(EOFException::class.java) { FcastProtocol.read(ByteArrayInputStream(byteArrayOf(1, 0))) }
        assertThrows(EOFException::class.java) { FcastProtocol.read(ByteArrayInputStream(byteArrayOf(1, 0, 0, 0))) }
        assertThrows(EOFException::class.java) { FcastProtocol.read(ByteArrayInputStream(byteArrayOf(3, 0, 0, 0, 1, 123))) }
        assertThrows(IllegalArgumentException::class.java) {
            FcastProtocol.write(ByteArrayOutputStream(), FcastProtocol.Packet(1, JSONObject().put("content", "x".repeat(32000))))
        }
    }
    @Test fun bufferedFramingPreservesLargeTimingPacketsAndControlOrdering() {
        val networkBytes = ByteArrayOutputStream()
        BufferedOutputStream(networkBytes, 32 * 1024).use { out ->
            FcastProtocol.write(out, FcastProtocol.Packet(FcastProtocol.VERSION,
                JSONObject().put("version", 3)))
            FcastProtocol.write(out, FcastProtocol.Packet(FcastProtocol.TIMING,
                JSONObject().put("kind", "frame").put("payload", "m".repeat(16000))))
            FcastProtocol.write(out, FcastProtocol.Packet(FcastProtocol.PAUSE))
        }
        BufferedInputStream(ByteArrayInputStream(networkBytes.toByteArray()), 32 * 1024).use { input ->
            assertEquals(FcastProtocol.VERSION, FcastProtocol.read(input)!!.opcode)
            val timing = FcastProtocol.read(input)!!
            assertEquals(FcastProtocol.TIMING, timing.opcode)
            assertEquals(16000, timing.body!!.getString("payload").length)
            assertEquals(FcastProtocol.PAUSE, FcastProtocol.read(input)!!.opcode)
            assertNull(FcastProtocol.read(input))
        }
    }

    @Test fun timingBatchesAreBoundedAndRemainOrdered() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { phone ->
                val connection = FcastConnection(scope, server.accept(), {}, {})
                try {
                    // No writer yet: deterministically exercise backpressure.
                    assertTrue(connection.sendTimingBatch(listOf(JSONObject().put("part",0),JSONObject().put("part",1))))
                    assertFalse(connection.sendTimingBatch(listOf(JSONObject().put("part",2))))
                    connection.send(FcastProtocol.PAUSE)
                    connection.start()
                    phone.soTimeout=3000
                    assertEquals(FcastProtocol.PAUSE,FcastProtocol.read(phone.getInputStream())!!.opcode)
                    assertEquals(0,FcastProtocol.read(phone.getInputStream())!!.body!!.getInt("part"))
                    assertEquals(1,FcastProtocol.read(phone.getInputStream())!!.body!!.getInt("part"))
                } finally { connection.close(); scope.cancel() }
            }
        }
    }
    @Test fun optionalSnapshotsCannotDisplaceControlsOrHandoffReceipts() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val closed = LinkedBlockingQueue<String>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { phone ->
                val connection = FcastConnection(scope, server.accept(), {}, closed::add)
                try {
                    repeat(100) { sample ->
                        for (kind in listOf("health", "drawn")) {
                            assertTrue(connection.send(FcastProtocol.TIMING, JSONObject().put("kind", kind).put("n", sample)))
                        }
                    }
                    assertTrue(connection.sendOptionalClock(JSONObject().put("kind", "clockProbe")))
                    assertFalse(connection.sendOptionalClock(JSONObject().put("kind", "clockProbe")))
                    assertTrue(connection.sendTimingBatch(listOf(JSONObject().put("kind", "frame"))))
                    assertTrue(connection.sendPlaybackLoad(JSONObject().put("id", "load"), false))
                    assertTrue(connection.send(FcastProtocol.TIMING, JSONObject().put("kind", "handoffDrawn")))
                    repeat(30) { assertTrue(connection.sendScene(JSONObject().put("n", it))) }
                    assertFalse(connection.sendScene(JSONObject()))
                    assertTrue(closed.isEmpty())
                    connection.start()
                    phone.soTimeout = 3000
                    fun read() = requireNotNull(FcastProtocol.read(phone.getInputStream()))
                    assertEquals(FcastProtocol.PLAY, read().opcode)
                    assertEquals(FcastProtocol.PAUSE, read().opcode)
                    assertEquals("handoffDrawn", read().body!!.getString("kind"))
                    repeat(30) { assertEquals(it, read().body!!.getInt("n")) }
                    assertEquals("clockProbe", read().body!!.getString("kind"))
                    assertEquals("frame", read().body!!.getString("kind"))
                    for (kind in listOf("drawn", "health")) {
                        val body = read().body!!
                        assertEquals(kind, body.getString("kind"))
                        assertEquals(99, body.getInt("n"))
                    }
                    assertTrue(closed.isEmpty())
                } finally { connection.close(); scope.cancel() }
            }
        }
    }

    @Test fun sceneCanPassRemainingTimingChunksAtPacketBoundary() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val blocked = CountDownLatch(1)
        val resume = CountDownLatch(1)
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { peer ->
                server.accept().use { transport ->
                    val socket = object : Socket() {
                        override fun getInputStream() = transport.getInputStream()
                        override fun getOutputStream() = object : java.io.FilterOutputStream(transport.getOutputStream()) {
                            override fun flush() {
                                super.flush()
                                blocked.countDown()
                                check(resume.await(5, TimeUnit.SECONDS))
                            }
                        }
                    }
                    val connection = FcastConnection(scope, socket, {}, {})
                    try {
                        assertTrue(connection.sendTimingBatch(List(3) { JSONObject().put("part", it) }))
                        connection.start()
                        peer.soTimeout = 3000
                        assertTrue(blocked.await(3, TimeUnit.SECONDS))
                        assertTrue(connection.sendScene(JSONObject().put("scene", 1)))
                        resume.countDown()
                        fun read() = requireNotNull(FcastProtocol.read(peer.getInputStream()))
                        assertEquals(0, read().body!!.getInt("part"))
                        assertEquals(FcastProtocol.SCENE, read().opcode)
                        assertEquals(1, read().body!!.getInt("part"))
                        assertEquals(2, read().body!!.getInt("part"))
                    } finally { resume.countDown(); connection.close(); scope.cancel() }
                }
            }
        }
    }

    @Test fun essentialOverflowStillFailsClosedAndRetiresOptionalWork() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val closed = LinkedBlockingQueue<String>()
        val connection = FcastConnection(scope, Socket(), {}, closed::add)
        try {
            repeat(32) { assertTrue(connection.send(FcastProtocol.PING)) }
            assertTrue(connection.send(FcastProtocol.TIMING, JSONObject().put("kind", "health")))
            assertTrue(connection.sendTimingBatch(listOf(JSONObject())))
            assertFalse(connection.send(FcastProtocol.STOP))
            assertEquals("CONTROL_QUEUE_FULL", closed.poll(3, TimeUnit.SECONDS))
            assertFalse(connection.sendScene(JSONObject()))
            assertFalse(connection.sendOptionalClock(JSONObject()))
            assertFalse(connection.sendTimingBatch(listOf(JSONObject())))
            assertTrue(closed.isEmpty())
        } finally { connection.close(); scope.cancel() }
    }

    @Test fun optionalClockRoundTripUsesReceiverTruthAndRejectsReplayedWireSamples() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var now = 1000L
        val sender = CastTimingClockProbe { now }
        val receiver = ReceiverClockProbeGate()
        val owner = Any()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { phone ->
                val tv = server.accept()
                val requests = LinkedBlockingQueue<JSONObject>()
                val connection = FcastConnection(scope, tv, { packet ->
                    if (packet.opcode == FcastProtocol.TIMING) packet.body?.let { requests.add(it) }
                }, {})
                connection.start()
                phone.soTimeout = 3000
                try {
                    val request = requireNotNull(sender.request("load", 3))
                    FcastProtocol.write(phone.getOutputStream(), FcastProtocol.Packet(FcastProtocol.TIMING, request))
                    val received = requireNotNull(requests.poll(3, TimeUnit.SECONDS))
                    val reply = requireNotNull(receiver.reply(owner, received, "load", 3, 20_000, true, 1.5f))
                    assertTrue(connection.sendOptionalClock(reply))
                    now += 100
                    val packet = requireNotNull(FcastProtocol.read(phone.getInputStream()))
                    assertEquals(FcastProtocol.TIMING, packet.opcode)
                    assertTrue(sender.accept(requireNotNull(packet.body), "load", 3))
                    assertEquals(20_075L, sender.position("load", 3, true, 1.5f, 0))
                    repeat(600) { assertNull(receiver.reply(owner, received, "load", 3, 20_001, true, 1.5f)) }
                    assertFalse(sender.accept(requireNotNull(packet.body), "load", 3))
                    now += 1_001
                    assertNull(sender.position("load", 3, true, 1.5f, 0))
                    val seek = requireNotNull(sender.request("load", 4))
                    assertNull(receiver.reply(owner, received, "load", 4, 7_000, false, 1f))
                    val fresh = requireNotNull(receiver.reply(owner, seek, "load", 4, 7_000, false, 1f))
                    assertTrue(sender.accept(fresh, "load", 4))
                    assertEquals(7_000L, sender.position("load", 4, false, 1f, 0))
                } finally { connection.close(); scope.cancel() }
            }
        }
    }

    @Test fun controlsAndLayoutTravelInOrderOverARealSocketAndClosingReleasesReader() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val messages = LinkedBlockingQueue<FcastProtocol.Packet>()
        val closed = LinkedBlockingQueue<String>()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            Socket(server.inetAddress, server.localPort).use { phone ->
                val tv = server.accept()
                val connection = FcastConnection(scope, tv, messages::add, closed::add)
                connection.start()
                try {
                    FcastProtocol.write(phone.getOutputStream(), FcastProtocol.Packet(FcastProtocol.VERSION, JSONObject().put("version", 3)))
                    FcastProtocol.write(phone.getOutputStream(), FcastProtocol.Packet(FcastProtocol.INITIAL, JSONObject().put("pitwallScene", 1)))
                    FcastProtocol.write(phone.getOutputStream(), FcastProtocol.Packet(FcastProtocol.PAUSE))
                    assertEquals(11, messages.poll(3, TimeUnit.SECONDS)?.opcode)
                    assertEquals(14, messages.poll(3, TimeUnit.SECONDS)?.opcode)
                    assertEquals(2, messages.poll(3, TimeUnit.SECONDS)?.opcode)
                    connection.send(FcastProtocol.RENDERING, JSONObject().put("sources", 4).put("playbackId", "new-stream"))
                    phone.soTimeout = 3000
                    val ack = FcastProtocol.read(phone.getInputStream())!!
                    assertEquals(129, ack.opcode)
                    assertEquals("new-stream", ack.body!!.getString("playbackId"))
                    connection.close()
                    assertEquals("LOCAL_CLOSE", closed.poll(3, TimeUnit.SECONDS))
                    assertTrue(tv.isClosed)
                } finally { connection.close(); scope.cancel() }
            }
        }
    }
}
