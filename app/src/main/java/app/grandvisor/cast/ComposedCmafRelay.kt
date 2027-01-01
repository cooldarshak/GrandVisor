package app.grandvisor.cast

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

/** Bounded peer-only HTTP publication of unchanged CBCS CMAF and its public DRM metadata. */
internal class ComposedCmafRelay(address: String, private val peer: InetAddress?, private val liveHls: Boolean = false,
                                 tls: app.grandvisor.cast.local.PitwallTls.Session? = null,
                                 private val requestDeadlineMs: Long = 30_000L,
                                 nowUs: () -> Long = { System.nanoTime() / 1000L },
                                 maximumResources: Int = 64) : AutoCloseable {
    init { require(requestDeadlineMs > 0L) }
    private val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val server = tls?.mediaServer(CastRelayBinding.address(address))
        ?: ServerSocket(0, 16, CastRelayBinding.address(address))
    val url = "${if (tls == null) "http" else "https"}://$address:${server.localPort}/p/$token/" + if (liveHls) "live.m3u8" else "manifest.mpd"
    private val accepting = Executors.newSingleThreadExecutor()
    private val workers = ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS, ArrayBlockingQueue(6))
    // SO_TIMEOUT limits reads, not blocked writes. One watchdog per relay
    // closes an overdue socket so a stalled peer cannot pin a media lease or
    // worker forever. At most nine scheduled deadlines; completed ones vanish.
    private val deadlines = ScheduledThreadPoolExecutor(1).apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val socketAdmissionLock=Any()
    internal fun hasAdmittedSocket(remotePort:Int):Boolean=synchronized(socketAdmissionLock){
        sockets.any{it.port==remotePort&&!it.isClosed}
    }
    private val closed = AtomicBoolean(false)
    private val resourcesClosed=AtomicBoolean(false)
    @Volatile private var releaseFailed = false
    private val releaseCompleted = kotlinx.coroutines.CompletableDeferred<Unit>()
    internal fun retirementVerified(): Boolean = releaseCompleted.isCompleted && !releaseFailed && server.isClosed &&
        accepting.isTerminated && workers.isTerminated && deadlines.isTerminated && sockets.isEmpty() && resources.retirementVerified()
    internal suspend fun awaitRetirement(): Boolean {
        releaseCompleted.await()
        return !releaseFailed && awaitRelayWorkerTermination(accepting, workers, deadlines) && retirementVerified()
    }
    private val resources = RelayResourceStore(maxResources = maximumResources, nowUs = nowUs)
    internal fun expireDisk() { if (liveHls) resources.expireDisk() }
    private val relayId = java.util.UUID.randomUUID().toString()
    internal val diagnosticRelayId get() = relayId
    internal fun videoResourceId(sequence: Long) = resources.diagnosticId("segment-$sequence.m4s")
    internal fun resourceSnapshot() = resources.snapshot()
    private val relayStartedNs = System.nanoTime()
    private val firstResponses = ConcurrentHashMap.newKeySet<String>()
    internal fun publishResources(
        next: Map<String, ByteArray>,
        shared: Map<String, SharedRelayResource> = emptyMap(),
        native: Map<String, app.grandvisor.tiled.NativeFragmentLease> = emptyMap(),
        sharedHeap: Map<String, app.grandvisor.tiled.HeapFragmentLease> = emptyMap(),
        disk: Map<String, BakedCastDiskStore.Lease> = emptyMap(),
    ) {
        check(!closed.get())
        require(disk.isEmpty() || liveHls) { "Disk retirement is restricted to clear baked HLS" }
        resources.publish(next, shared, native, sharedHeap, disk)
        // Publication owns all supplied leases from this point. Diagnostics cannot roll it back.
        runCatching {
        val s = resources.snapshot()
        android.util.Log.i("PitwallCast", "GC_RELAY_MEMORY currentBytes=${s.currentBytes} " +
            "pinnedBytes=${s.pinnedBytes} retiredPinnedBytes=${s.retiredPinnedBytes} uniqueLogicalBytes=${s.uniqueBytes} " +
            "exclusiveHeapBytes=${s.exclusiveHeapBytes} sharedHeapBytes=${s.sharedHeapBytes} " +
            "nativeLogicalBytes=${s.nativeLogicalBytes} retiredDiskBytes=${s.diskBytes} readers=${s.readers}")
        }
    }
    init { accepting.execute {
        while (!closed.get()) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            val admitted=synchronized(socketAdmissionLock){
                if(closed.get()||peer!=null&&socket.inetAddress!=peer||sockets.size>=9)false
                else {sockets.add(socket);true}
            }
            if(!admitted){runCatching{socket.close()};continue}
            try{socket.soTimeout=8_000}catch(_:java.io.IOException){
                runCatching{socket.close()};synchronized(socketAdmissionLock){sockets.remove(socket)};continue
            }
            val deadline = try {
                deadlines.schedule({ runCatching { socket.close() } }, requestDeadlineMs, TimeUnit.MILLISECONDS)
            } catch (_: RuntimeException) {
                runCatching { socket.close() }; synchronized(socketAdmissionLock){sockets.remove(socket)}; continue
            }
            try {
                workers.execute {
                    try { socket.use { runCatching { serve(it) } } }
                    finally { deadline.cancel(false); synchronized(socketAdmissionLock){sockets.remove(socket)} }
                }
            } catch (_: RuntimeException) {
                deadline.cancel(false); runCatching { socket.close() }; synchronized(socketAdmissionLock){sockets.remove(socket)}
            }
        }
    } }
    private fun serve(socket: Socket) {
        val requestStartedNs = System.nanoTime()
        val input = BufferedInputStream(socket.getInputStream())
        fun line(): String {
            val bytes = ByteArrayOutputStream()
            while (bytes.size() < 4096) { val c = input.read(); if (c == -1 || c == 10) break; if (c != 13) bytes.write(c) }
            require(bytes.size() < 4096); return bytes.toString("US-ASCII")
        }
        val request = line().split(' '); require(request.size == 3 && request[2] in setOf("HTTP/1.0", "HTTP/1.1"))
        var total = 0; var range: String? = null
        while (true) {
            val header = line(); if (header.isEmpty()) break
            total += header.length; require(total <= 16384)
            if (header.substringBefore(':').equals("Range", true)) {
                require(range == null) { "Repeated range" }
                range = header.substringAfter(':').trim()
            }
        }
        val prefix = "/p/$token/"
        val path = request[1].substringBefore('?')
        val name = if (path.startsWith(prefix)) path.removePrefix(prefix) else ""
        check(!closed.get())
        val output = socket.getOutputStream()
        val cors = if (liveHls) "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: Range, Content-Type\r\n" +
            "Access-Control-Allow-Private-Network: true\r\n" else ""
        if (liveHls && request[0] == "OPTIONS" && name.isNotEmpty()) {
            output.write("HTTP/1.1 204 No Content\r\n${cors}Content-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val acquisition = if (request[0] in setOf("GET", "HEAD") && name.matches(Regex("[a-zA-Z0-9.-]{1,80}")))
            resources.tryAcquire(name) else RelayResourceStore.Acquisition.Missing
        val body = when (acquisition) {
            is RelayResourceStore.Acquisition.Available -> acquisition.lease
            RelayResourceStore.Acquisition.Busy -> {
                android.util.Log.w("PitwallCast", "CAST_RELAY_BUSY id=$relayId route=${if (liveHls) "BAKED" else "COMPOSED"}")
                output.write("HTTP/1.1 503 Service Unavailable\r\n${cors}Retry-After: 1\r\nCache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            RelayResourceStore.Acquisition.Missing -> {
                if (liveHls && name.matches(Regex("view-[0-9]+\\.ts")))
                    android.util.Log.w("PitwallCast", "CAST_RELAY_SEGMENT_MISSING id=$relayId sequence=${name.removePrefix("view-").removeSuffix(".ts")}")
                output.write("HTTP/1.1 404 Not Found\r\n${cors}Cache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
        }
        try {
            val selected = RelayHttpRange.parse(range, body.size)
            if (selected == null) {
                output.write("HTTP/1.1 416 Range Not Satisfiable\r\n${cors}Cache-Control: no-store\r\nContent-Range: bytes */${body.size}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val start = selected.start
            val end = selected.end
            val mime = when {
                name.endsWith(".mpd") -> "application/dash+xml"
                name.endsWith(".m3u8") -> "application/x-mpegURL"
                name.endsWith(".ts") -> "video/mp2t"
                else -> "video/mp4"
            }
            val length = selected.length
            val fragmentReceipt = if (request[0] == "GET" && range == null && composedVideoFragment.matches(name))
                "$RELAY_VIDEO_RECEIPT_HEADER: ${body.diagnosticId}\r\n" else ""
            val extra = if (range != null) "Content-Range: bytes $start-$end/${body.size}\r\n" else ""
            output.write(("HTTP/1.1 ${if (range == null) "200 OK" else "206 Partial Content"}\r\nContent-Type: $mime\r\n" +
                "Content-Length: $length\r\n${cors}Accept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n$extra$fragmentReceipt\r\n").toByteArray())
            if (request[0] == "GET") body.writeTo(output, start, length)
            output.flush()
            // The last byte has been handed to the socket. Release the
            // immutable reader before diagnostics, so logging cannot pin an
            // expired disk extent. The finally block also handles write errors.
            body.close()
            if (request[0] == "GET") {
                val kind = when {
                    name.endsWith(".mpd") || name.endsWith(".m3u8") -> "PLAYLIST"
                    name.endsWith(".ts") || name.endsWith(".m4s") -> "MEDIA"
                    else -> "INIT_OR_OTHER"
                }
                if (firstResponses.add(kind)) android.util.Log.i("PitwallCast",
                    "CAST_RELAY_FIRST_RESPONSE id=$relayId route=${if (liveHls) "BAKED" else "COMPOSED"} kind=$kind bytes=$length " +
                    "elapsedMs=${(System.nanoTime()-relayStartedNs)/1_000_000L} requestMs=${(System.nanoTime()-requestStartedNs)/1_000_000L}")
            }
        } finally { body.close() }
    }
    /** Authorization revocation is independent of publisher retirement.
     * Close the listening and admitted sockets before waiting for any mux/disk owner. */
    internal fun revokeServing() {
        if (!closed.compareAndSet(false, true)) return
        val steps = app.grandvisor.scene.SceneReleaseSteps { step, error ->
            releaseFailed = true
            android.util.Log.w("PitwallCast", "COMPOSED_RELAY_RELEASE_FAILED step=$step type=${error.javaClass.simpleName}")
        }
        steps.run("server") { server.close() }
        val admitted=synchronized(socketAdmissionLock){sockets.toList()}
        admitted.forEach { socket -> steps.run("admitted-socket") { socket.close() } }
        synchronized(socketAdmissionLock){sockets.removeAll(admitted.toSet())}
        steps.run("acceptor") { accepting.shutdownNow() }
        steps.run("deadlines") { deadlines.shutdownNow() }
        steps.run("workers") { workers.shutdownNow() }
    }
    override fun close() {
        revokeServing()
        if(resourcesClosed.compareAndSet(false,true)) {
            val steps = app.grandvisor.scene.SceneReleaseSteps { step, error ->
                releaseFailed = true
            android.util.Log.w("PitwallCast", "COMPOSED_RELAY_RELEASE_FAILED step=$step type=${error.javaClass.simpleName}")
            }
            steps.run("resources") { resources.close() }
            releaseCompleted.complete(Unit)
        }
    }
}

internal const val RELAY_VIDEO_RECEIPT_HEADER = "X-GrandVisor-Video-Receipt"
private val composedVideoFragment = Regex("segment-[0-9]+[.]m4s")
