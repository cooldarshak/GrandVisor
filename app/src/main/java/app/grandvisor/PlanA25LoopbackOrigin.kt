package app.grandvisor

import app.grandvisor.cast.RelayHttpRange
import java.io.BufferedInputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Private loopback origin for the isolated clear replay transport fixtures. */
internal class PlanA25LoopbackOrigin @JvmOverloads constructor(
    private val file: File, private val disconnectOnce: Boolean = false, val bandwidthBps: Long = 0L,
    val faultMode: FaultMode = if (bandwidthBps == 0L) FaultMode.BYTE else FaultMode.NONE,
) : AutoCloseable {
    enum class FaultMode { BYTE, BEFORE_OUTPUT, DURING_OUTPUT, NONE }
    // The second TextureView update can arrive hundreds of milliseconds
    // apart on the two decoders. Trigger on the same relative output PTS.
    private val advancing = AtomicBoolean()
    @Volatile var codecProgress: java.util.function.LongSupplier? = null
    @Volatile var upstream:ReplayBufferWindow?=null
    @Volatile var queueReader:java.util.function.Supplier<LongArray?>?=null
    @Volatile var queueSampleNs = -1L
        private set
    @Volatile var faultQueue:LongArray?=null
        private set
    @Volatile var publication: ReplayPublication?=null
        set(value) {
            require(value==null || (value.size==size.toLong() && bandwidthBps==0L && faultMode==FaultMode.NONE))
            field=value
        }
    fun outputAdvanced() { advancing.set(true); publication?.motion() }
    init { require(bandwidthBps >= 0L && (!disconnectOnce || faultMode == FaultMode.BYTE)) }
    private val size = file.length().also { require(it in 1..ReplayProbeWindow.SEQUENCE_BYTES) }.toInt()
    private val route = "/${UUID.randomUUID()}.mp4"
    private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val gap = AtomicBoolean(false)
    private val requests = AtomicInteger()
    private val bytes = AtomicLong()
    private val transferNs = AtomicLong()
    private val pacedBytes = AtomicLong()
    private val peerClosures = AtomicInteger()
    val cancelledResponses: Int get() = peerClosures.get()
    private val injectedFileOffset = AtomicLong(-1L)
    val gapFileOffset: Long get() = injectedFileOffset.get()
    private val stalledAtBytes = AtomicLong(-1)
    @Volatile var gapAtNs = 0L
        private set
    private val faults = AtomicInteger()
    private val interruptionOffset = AtomicLong(-1)
    private val resumedAtOffset = AtomicLong(-1)
    @Volatile private var active: Socket? = null
    val url: String = "http://127.0.0.1:${server.localPort}$route"
    // A reader can receive the last packet before the sending thread
    // returns from write(). Publish completion and counters in one section.
    // A blocked peer must never hold the diagnostic thread indefinitely.
    private val delivery = java.util.concurrent.locks.ReentrantLock()
    private inline fun snapshot(read: () -> Long): Long {
        if (!delivery.tryLock(250, java.util.concurrent.TimeUnit.MILLISECONDS)) return -1L
        return try { read() } finally { delivery.unlock() }
    }
    val servedBytes: Long get() = snapshot { bytes.get() }
    val gapInjected: Boolean get() = gap.get()
    val gapAtBytes: Long get() = stalledAtBytes.get()
    val requestCount: Int get() = requests.get()
    val failureCount: Int get() = faults.get()
    val faultOffset: Long get() = interruptionOffset.get()
    val firstResumeOffset: Long get() = resumedAtOffset.get()
    val measuredBandwidthBps: Long get() = snapshot {
        val elapsed = transferNs.get()
        if (elapsed > 0L) pacedBytes.get() * 8_000_000_000L / elapsed else 0L
    }
    private val worker = thread(name = "a25-probe-origin", isDaemon = true) {
        while (!closed.get() && requests.get() < 96) {
            val connection = runCatching { server.accept() }.getOrNull() ?: break
            active = connection
            try {
                connection.use { client ->
                    if (!closed.get()) {
                        client.soTimeout = 2_000
                        requests.incrementAndGet()
                        serve(client)
                    }
                }
            } catch (error: java.net.SocketException) {
                // An extractor may abandon a range when seeking to the MP4 index.
                if (!closed.get()) {
                    if (error.message?.contains("Broken pipe", true) == true ||
                        error.message?.contains("Connection reset", true) == true) peerClosures.incrementAndGet()
                    else faults.incrementAndGet()
                }
            } catch (_: Exception) {
                if (!closed.get()) faults.incrementAndGet()
            } finally {
                active = null
            }
        }
    }

    private fun line(input: BufferedInputStream): String = buildString {
        while (length < 4096) {
            val next = input.read()
            require(next >= 0)
            if (next == 10) return@buildString
            if (next != 13) append(next.toChar())
        }
        error("Overlong loopback request line")
    }

    private fun serve(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val request = line(input).split(' ')
        require(request.size == 3 && request[2] in setOf("HTTP/1.0", "HTTP/1.1"))
        var range: String? = null
        var headerBytes = 0
        while (true) {
            val header = line(input)
            if (header.isEmpty()) break
            headerBytes += header.length
            require(headerBytes <= 16_384)
            if (header.substringBefore(':').equals("Range", ignoreCase = true)) {
                require(range == null)
                range = header.substringAfter(':').trim()
            }
        }
        val output = client.getOutputStream()
        val common = "Cache-Control: no-store\r\nConnection: close\r\n"
        fun headers(code: String, body: String) {
            output.write(("HTTP/1.1 $code\r\n$common$body\r\n").toByteArray(Charsets.US_ASCII))
        }
        if (request[1] != route || request[0] !in setOf("GET", "HEAD")) {
            headers("404 Not Found", "Content-Length: 0\r\n")
            return
        }
        val extent = RelayHttpRange.parse(range, size)
        if (extent == null) {
            headers("416 Range Not Satisfiable", "Content-Range: bytes */$size\r\nContent-Length: 0\r\n")
            return
        }
        val contentRange = if (range == null) "" else "Content-Range: bytes ${extent.start}-${extent.end}/$size\r\n"
        headers(if (range == null) "200 OK" else "206 Partial Content",
            "Content-Type: video/mp4\r\nAccept-Ranges: bytes\r\nContent-Length: ${extent.length}\r\n$contentRange")
        if (request[0] != "GET") return
        val fault = interruptionOffset.get()
        if (fault >= 0 && extent.start <= fault && extent.end >= fault)
            resumedAtOffset.compareAndSet(-1, extent.start.toLong())
        RandomAccessFile(file, "r").use { source ->
            source.seek(extent.start.toLong())
            val buffer = ByteArray(64 * 1024)
            var remaining = extent.length
            while (!closed.get() && remaining > 0) {
                val delivered = bytes.get()
                // MP4 extractors read the index out of order. Fault the same
                // file byte on both engines regardless of earlier range probes.
                val filePosition = extent.end.toLong() - remaining + 1L
                val midpoint = size / 2L
                val triggered = when (faultMode) {
                    FaultMode.BYTE -> filePosition == midpoint
                    FaultMode.BEFORE_OUTPUT -> delivered == 0L
                    FaultMode.DURING_OUTPUT -> !gap.get() && advancing.get() &&
                        (codecProgress?.asLong ?: -1L) >= 500_000L
                    FaultMode.NONE -> false
                }
                if (triggered && gap.compareAndSet(false, true)) {
                    injectedFileOffset.set(filePosition)
                    stalledAtBytes.set(delivered)
                    gapAtNs = System.nanoTime()
                    faultQueue=runCatching { queueReader?.get() }.getOrNull()
                    queueSampleNs=System.nanoTime()-gapAtNs
                    if (disconnectOnce) {
                        interruptionOffset.set(filePosition)
                        output.flush()
                        return
                    }
                    Thread.sleep(600)
                }
                val beforeFault = if (faultMode != FaultMode.BYTE || gap.get() || filePosition >= midpoint) Long.MAX_VALUE else midpoint - filePosition
                val limit = minOf(buffer.size.toLong(), remaining.toLong(), beforeFault).toInt()
                val amount = publication?.permitted(filePosition,limit) ?: limit
                val burstStart = System.nanoTime()
                source.readFully(buffer, 0, amount)
                if (bandwidthBps > 0L) {
                    // Idle time between extractor range requests buys no bandwidth credit.
                    val remainingNs = amount * 8_000_000_000L / bandwidthBps -
                        (System.nanoTime() - burstStart)
                    if (remainingNs > 0L) java.util.concurrent.TimeUnit.NANOSECONDS.sleep(remainingNs)
                    if (closed.get()) return
                }
                delivery.lock()
                try {
                    output.write(buffer, 0, amount)
                    publication?.delivered(filePosition,amount)
                    bytes.addAndGet(amount.toLong())
                    if (bandwidthBps > 0L) {
                        transferNs.addAndGet(System.nanoTime() - burstStart)
                        pacedBytes.addAndGet(amount.toLong())
                    }
                } finally { delivery.unlock() }
                remaining -= amount
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        runCatching { active?.close() }
        worker.interrupt()
        worker.join(1_000)
        check(!worker.isAlive) { "Loopback origin did not retire" }
    }
}
