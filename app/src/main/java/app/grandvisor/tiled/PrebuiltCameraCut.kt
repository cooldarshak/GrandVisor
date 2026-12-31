package app.grandvisor.tiled

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A staged parent can still be useful at an inner entry after its start
 * has passed. Discard only windows with no reachable entry in the current
 * owner's queue or at their own published start. This grants no cut rights. */
internal fun prebuiltWindowHasUnreadEntry(
    startUs: Long, endUs: Long, positionUs: Long, readUs: Long,
    reservedThroughUs: Long, queuedCutsUs: List<Long>,
): Boolean {
    if (startUs < 0L || endUs <= startUs || positionUs < 0L) return false
    val leadUs = ArchiveCameraChange.indexedLeadUs(1f, pinned = true)
    val fence = maxOf(reservedThroughUs, positionUs.coerceAtMost(Long.MAX_VALUE - leadUs) + leadUs)
    if (endUs <= fence || !ArchiveCameraChange.unread(endUs, readUs)) return false
    if (startUs > fence && ArchiveCameraChange.unread(startUs, readUs)) return true
    return queuedCutsUs.any { it > maxOf(startUs, fence) && it < endUs && ArchiveCameraChange.unread(it, readUs) }
}

/** A single runner and one replaceable wakeup. Busy work may finish, but
 * queued snapshots cannot accumulate. The winner rechecks its own authority. */
internal class LatestCutWorker(private val execute: (Runnable) -> Unit) {
    private data class Request(val id: Long, val build: () -> Unit)
    private var serial = 0L
    private var running = 0L
    private var latest: Request? = null

    /** Zero for immediate admission, otherwise the generation holding the worker. */
    fun submit(build: () -> Unit): Long {
        val first = synchronized(this) {
            val request = Request(++serial, build)
            if (running != 0L) {
                latest = request
                return running
            }
            running = request.id
            request
        }
        execute(Runnable {
            var task: Request? = first
            while (task != null) {
                try { task.build() }
                catch (_: RuntimeException) { /* Optional work cannot interrupt playback. */ }
                catch (_: LinkageError) { /* Ordinary composer remains authoritative. */ }
                task = synchronized(this) {
                    val pending = latest
                    latest = null
                    running = pending?.id ?: 0L
                    pending
                }
            }
        })
        return 0L
    }
}

/** Only previous failures with unchanged inputs consume the retry delay.
 * Called on the serial cut worker. No media payload is retained. */
internal class CutRetry {
    private var previous: Any? = null
    private var failedAt = 0L
    fun deferred(key: Any, now: Long) = key == previous && now - failedAt in 0L until 400L
    fun result(key: Any, now: Long, ready: Boolean) {
        previous = if (ready) null else key
        failedAt = now
    }
}

/** The constructor belongs to the authenticated archive cache, across compatible
 * graph changes. It is a private clear candidate, with no publication rights. */
internal class PrebuiltCameraCut(
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val dispose: (Long) -> Boolean = NativeProgressiveDownload::close,
) {
    data class Lane(val label: String, val initDigest: String, val discontinuity: Int, val height: Int,
                    val width: Int = -1, val timescale: Long = 0, val relativeStartUs: Long = 0,
                    val durationUs: Long = 0, val mediaSequence: Long = 0)
    data class Window(val scope: Long, val network: Any, val startUs: Long, val durationUs: Long,
                      val incumbents: Int = 0, val lanes: List<Lane> = emptyList(),
                      val programme: String = "", val outputWidthLimit: Int = 0,
                      val vacantIndex: Int = incumbents) {
        // This ABI binds the last *encoded* lane. Never let a non-tail edit swap
        // an incumbent or the programme: decline unless mapping is exact.
        fun compatible(size: Int) = incumbents in 1..9 && lanes.size == incumbents &&
            size == incumbents + 1 && vacantIndex == incumbents &&
            lanes.count { it.label == programme } == 1
    }
    /** Physical output cells never move. This maps the caller's requested
     * source order to the already encoded incumbent order and its final slot.
     * No mapping is possible for a second new lane or changed programme. */
    class Binding(val window: Window, val encodedToRequested: List<Int>) {
        val changed = encodedToRequested.last()
        val requestedToEncoded = IntArray(encodedToRequested.size).also { inverse ->
            encodedToRequested.forEachIndexed { encoded, requested -> inverse[requested] = encoded }
        }
        fun cells(geometry: NativeClearArchiveJob.Geometry): NativeClearArchiveJob.Geometry =
            geometry.copy(cells = geometry.cells.map { it.copy(feedIndex = requestedToEncoded[it.feedIndex]) })
    }

    @Synchronized fun resolve(request: Window): Binding? {
        val lanes = request.lanes
        if (lanes.size !in 2..10 || request.incumbents != lanes.size ||
            lanes.map { it.label }.distinct().size != lanes.size) return null
        for ((window, cut) in staged) {
            if (cut.expires <= now() || !window.compatible(lanes.size) ||
                window.copy(incumbents = lanes.size, lanes = lanes, vacantIndex = lanes.size) != request) continue
            val order = window.lanes.map { lanes.indexOf(it) }
            if (-1 in order || order.distinct().size != order.size) continue
            val changed = lanes.indices.singleOrNull { it !in order } ?: continue
            return Binding(window, order + changed)
        }
        return null
    }

    data class Input(val bytes: ByteArray, val token: Any, val expiresAtMs: Long)
    /** One private, non-adoptable stage. Tokens are detached scalar receipts,
     * never heap bodies. The worker exclusively owns a draft between take and
     * park. Its first opening bounds both the partial and completed lifetime. */
    class Draft(val window: Window, val session: Any, val epoch: Long, val donor: Any,
                val handle: Long, val reservation: AutoCloseable, var until: Long) {
        val lanes = arrayOfNulls<Input>(window.incumbents)
        var bytes = 0L
            private set
        fun record(index: Int, input: Input) {
            check(lanes[index] == null && input.bytes.size > 1)
            lanes[index] = Input(EMPTY, input.token, input.expiresAtMs)
            bytes += input.bytes.size
            until = minOf(until, input.expiresAtMs)
        }
        fun matches(key: Window, graph: Any, generation: Long, format: Any,
                    owners: List<Any?>, now: Long): Boolean =
            window == key && session === graph && epoch == generation && donor === format &&
                now < until && lanes.size == owners.size &&
                lanes.indices.all { lanes[it] == null || lanes[it]?.token === owners[it] }
        private companion object { val EMPTY = ByteArray(0) }
    }

    private var draft: Draft? = null
    private var draftExpiry: ScheduledFuture<*>? = null

    private fun detachDraft(): Draft? {
        draftExpiry?.cancel(false)
        draftExpiry = null
        return draft.also { draft = null }
    }

    fun resume(window: Window, session: Any, epoch: Long, donor: Any, owners: List<Any?>): Draft? {
        val previous = synchronized(this) {
            if (building != window || generation != buildingGeneration) return null
            detachDraft()
        } ?: return null
        if (previous.matches(window, session, epoch, donor, owners, now())) return previous
        discard(previous)
        return null
    }

    @Synchronized fun roomForDraft(): Boolean =
        staged.size < (if (app.grandvisor.CameraDeliveryPolicy.TWO_WINDOWS) 2 else 1)

    @Synchronized fun park(item: Draft): Boolean {
        val remaining = item.until - now()
        if (building != item.window || generation != buildingGeneration || draft != null ||
            !roomForDraft() || remaining <= 0L || item.lanes.none { it != null } ||
            item.lanes.all { it != null }) return false
        draftExpiry = expiryExecutor.schedule({
            val retired = synchronized(this) { if (draft === item) detachDraft() else null }
            retired?.let(::discard)
        }, remaining, TimeUnit.MILLISECONDS)
        draft = item
        return true
    }

    fun discard(item: Draft) = release(item.handle, item.reservation)

    private data class Staged(
        val window: Window, val owners: List<Any>, val handle: Long, val expires: Long,
        val reservation: AutoCloseable,
    )

    val owner = owners.incrementAndGet()
    private var building: Window? = null
    private var buildingGeneration = -1L
    private var generation = 0L
    private val staged = linkedMapOf<Window, Staged>()
    private val expiry = mutableMapOf<Window, ScheduledFuture<*>>()
    enum class Miss { EMPTY, WINDOW, SHAPE, OWNER, BIND, RETIRED }

    @Synchronized fun contains(window: Window) = (staged[window]?.expires ?: Long.MIN_VALUE) > now()

    fun makeRoom(window: Window): Boolean {
        val victim = synchronized(this) {
            if (building != window || generation != buildingGeneration) return false
            val slots = if (app.grandvisor.CameraDeliveryPolicy.TWO_WINDOWS) 2 else 1
            if (staged.size < slots) return true
            val old = staged.keys.firstOrNull { it.incumbents != window.incumbents || it.lanes != window.lanes }
                ?: staged.keys.minBy { it.startUs }
            detach(old)
        }
        victim?.let(::retire)
        return synchronized(this) { building == window && generation == buildingGeneration }
    }

    fun prepare(window: Window, build: () -> Triple<Long, List<Input>, AutoCloseable>?): Boolean {
        val expired = mutableListOf<Staged>()
        val ticket = synchronized(this) {
            if (building != null || contains(window)) return false
            staged.values.filter { it.expires <= now() }.forEach { detach(it.window)?.let(expired::add) }
            buildingGeneration = generation
            building = window
            generation
        }
        try {
            expired.forEach(::retire)
            val (handle, inputs, reservation) = build() ?: return false
            val candidate = Staged(window, inputs.map { it.token }, handle,
                minOf(now() + HOLD_MS, inputs.minOfOrNull { it.expiresAtMs } ?: Long.MIN_VALUE), reservation)
            var installed = false
            try {
                if (candidate.expires <= now() || !makeRoom(window)) return false
                synchronized(this) {
                    if (generation != ticket || candidate.expires <= now()) return false
                    expiry[window] = expiryExecutor.schedule({
                        val old = synchronized(this) { if (staged[window] === candidate) detach(window) else null }
                        old?.let(::retire)
                    }, (candidate.expires - now()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
                    staged[window] = candidate
                    installed = true
                    app.grandvisor.A12Trace.stageCreated()
                }
                return true
            } finally {
                if (!installed) retire(candidate)
            }
        } finally {
            synchronized(this) { building = null }
        }
    }

    fun adopt(window: Window, inputs: List<Any?>, miss: (Miss) -> Unit = {}, bind: (Long) -> Boolean): Long {
        fun reject(reason: Miss): Long { miss(reason); return 0L }
        var failure: Miss? = null
        val (candidate, ticket) = synchronized(this) {
            val item = staged[window]
            failure = when {
                item == null && staged.isEmpty() -> Miss.EMPTY
                item == null && staged.keys.any { it.scope == window.scope && it.network == window.network &&
                    it.startUs == window.startUs && it.durationUs == window.durationUs } -> Miss.SHAPE
                item == null -> Miss.WINDOW
                item.expires <= now() -> Miss.RETIRED
                inputs.size != item.owners.size -> Miss.SHAPE
                inputs.indices.any { inputs[it] !== item.owners[it] } -> Miss.OWNER
                else -> null
            }
            (if (failure == null || failure == Miss.RETIRED) detach(window) else null) to generation
        }
        if (candidate == null) return reject(requireNotNull(failure))
        var transferred = false
        try {
            failure?.let { return reject(it) }
            if (!bind(candidate.handle)) return reject(Miss.BIND)
            transferred = synchronized(this) { generation == ticket && candidate.expires > now() }
            return if (transferred) candidate.handle else reject(Miss.RETIRED)
        } finally {
            if (transferred) candidate.reservation.close() else retire(candidate)
        }
    }

    fun clear() {
        val released = synchronized(this) {
            generation++
            staged.keys.toList().mapNotNull(::detach) to detachDraft()
        }
        released.first.forEach(::retire)
        released.second?.let(::discard)
    }

    private fun detach(window: Window): Staged? {
        expiry.remove(window)?.cancel(false)
        return staged.remove(window)
    }

    private fun retire(candidate: Staged) = release(candidate.handle, candidate.reservation)

    private fun release(handle: Long, reservation: AutoCloseable) {
        val confirmed = try { dispose(handle) }
        catch (_: RuntimeException) { false }
        catch (_: LinkageError) { false }
        if (confirmed) reservation.close()
        else Log.e("GrandVisorSingleDecoder", "A7_PREBUILD retirement=UNCONFIRMED")
    }

    companion object {
        const val HOLD_MS = 3_200L
        const val SOURCE_LIMIT = 24 * 1024 * 1024
        private val owners = AtomicLong()
        private val worker by lazy {
            val executor = java.util.concurrent.ThreadPoolExecutor(0, 1, 8, TimeUnit.SECONDS,
                java.util.concurrent.ArrayBlockingQueue<Runnable>(1)) { task ->
                Thread(task, "GrandVisorCutPrebuild").apply { isDaemon = true }
            }
            LatestCutWorker { executor.execute(it) }
        }

        fun submit(build: () -> Unit): Long = worker.submit(build)

        private val expiryExecutor by lazy {
            ScheduledThreadPoolExecutor(1) { task ->
                Thread(task, "GrandVisorCutExpiry").apply { isDaemon = true }
            }.apply { removeOnCancelPolicy = true }
        }
    }
}
