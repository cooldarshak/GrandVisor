package app.grandvisor.tiled

import app.grandvisor.DefaultNetworkEpoch
import app.grandvisor.DefaultNetworkEpochReducer
import app.grandvisor.CameraDecision
import app.grandvisor.ManifestProtocol
import app.grandvisor.PickerWarmSelectionPolicy
import kotlinx.coroutines.launch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Transient continuation of one authorized live offer. The ordinary network
 * path remains authoritative when timing, request identity or freshness changes. */
internal interface RollingFeedPreparation : AutoCloseable {
    val window: PublishedMediaWindow
    fun reusable(nowMs:Long):Boolean
}

internal typealias PublishedFeedRead = suspend (F1DashFeedCapture.Feed, ManifestProtocol) -> RollingFeedPreparation?

/** An overlap measured against an incumbent, tied to the original single-use
 * probe. A new shortlist cannot refresh its time window or substitute a probe. */
internal class PublishedWindowProof(
    private val feed: F1DashFeedCapture.Feed,
    private val probe: RollingFeedPreparation,
    private val untilUtcMs: Long,
    private val expiresAtMs: Long,
) {
    fun covers(ready: Map<F1DashFeedCapture.Feed, RollingFeedPreparation>, utcMs: Long, nowMs: Long,
               expected: F1DashFeedCapture.Feed = feed): Boolean =
        expected == feed && utcMs <= untilUtcMs && nowMs < expiresAtMs &&
            ready[feed] === probe && probe.reusable(nowMs)
}

internal class RollingFeedAuthority(
    private val userAgent: String,
    private val ascendon: String,
    private val entitlement: String,
    private val customTransport: Any?,
    val network: () -> DefaultNetworkEpochReducer.Snapshot = DefaultNetworkEpoch::snapshot,
) {
    fun matches(other: RollingFeedAuthority): Boolean = userAgent == other.userAgent &&
        ascendon == other.ascendon && entitlement == other.entitlement && customTransport === other.customTransport

    override fun toString() = "RollingFeedAuthority"
}

internal class RollingFeedHandoff<T : Any>(
    request: F1DashFeedCapture.Feed,
    authority: RollingFeedAuthority,
    private val network: DefaultNetworkEpochReducer.Snapshot,
    startedMs: Long,
    responseExpiryMs: Long,
    val window: PublishedMediaWindow,
    prepared: T?,
) {
    private class Pending<T>(val request: F1DashFeedCapture.Feed, val authority: RollingFeedAuthority, val value: T)
    private var pending = prepared?.let {
        Pending(request.copy(alternativeManifestUrls = request.alternativeManifestUrls.toList()), authority, it)
    }
    private val expiresMs = minOf(responseExpiryMs, startedMs + PickerWarmSelectionPolicy.PICKER_BUDGET_MS)
    private val beginsMs = startedMs

    // Checking eligibility does not consume the single-use offer or extend
    // its TTL. take() still checks the actual transport, offer and timeline.
    @Synchronized fun reusable(nowMs:Long):Boolean {
        val owned=pending ?: return false
        return nowMs in beginsMs until expiresMs && network.known && owned.authority.network()==network
    }

    @Synchronized fun clear() { pending = null }

    /** Internal labels may be rebound to the successor graph's lane labels.
     * The authorized request and its quality selection must be identical. */
    @Synchronized fun take(
        feed: F1DashFeedCapture.Feed,
        owner: RollingFeedAuthority,
        currentNetwork: DefaultNetworkEpochReducer.Snapshot,
        nowMs: Long,
        positionUtcMs: Long? = null,
    ): T? {
        if (nowMs !in beginsMs until expiresMs || !network.known || network != currentNetwork) {
            pending = null
            return null
        }
        val prepared = pending ?: return null
        if (!prepared.authority.matches(owner) || feed.manifestUrl != prepared.request.manifestUrl ||
            feed.alternativeManifestUrls != prepared.request.alternativeManifestUrls ||
            feed.preferredHeight != prepared.request.preferredHeight ||
            positionUtcMs?.let { it !in window.firstMs until window.endMs } == true) return null
        pending = null
        return prepared.value
    }
}

/** Main-thread ownership transfer between consecutive selections on the same
 * output. No new cache, media body, licence, subscriber or deadline. */
internal object PublishedProbeReuse {
    fun move(previous:MutableMap<F1DashFeedCapture.Feed,RollingFeedPreparation>,
             next:MutableMap<F1DashFeedCapture.Feed,RollingFeedPreparation>,
             requests:List<F1DashFeedCapture.Feed>,nowMs:Long,sameOwner:Boolean):Int {
        if (!sameOwner || previous===next) return 0
        var count=0
        for (feed in requests) {
            val probe=previous[feed] ?: continue
            if (feed in next || !probe.reusable(nowMs)) continue
            previous.remove(feed)
            next[feed]=probe
            count++
        }
        return count
    }

    fun skipLookup(active:Boolean,ageMs:Long,complete:Boolean):Boolean =
        ageMs in 0L until PickerWarmSelectionPolicy.PICKER_BUDGET_MS &&
            (active || complete || ageMs<200L)
}

/**
 * Confined to the same main looper as the pool. Decreasing the limit lets
 * existing owners drain and stops further admissions until they fit. Raising
 * it admits queued calls by priority and original deadline.
 */
internal class PublishedReadPermits(limit: Int, private val maximum: Int = 3) {
    private class Waiter(val order: () -> Long, val ready: CompletableDeferred<Unit> = CompletableDeferred())
    private val waiting = ArrayDeque<Waiter>()
    private var held = 0
    var limit = limit.also { require(it in 1..maximum) }
        private set
    val availablePermits: Int get() = (limit - held).coerceAtLeast(0)

    fun resize(value: Int) {
        require(value in 1..maximum)
        limit = value
        admit()
    }

    private fun admit() {
        while (held < limit && waiting.isNotEmpty()) {
            val next = waiting.minByOrNull { it.order() } ?: break
            waiting.remove(next)
            held++
            next.ready.complete(Unit)
        }
    }

    suspend fun acquire(order: () -> Long = { Long.MAX_VALUE }) {
        currentCoroutineContext().ensureActive()
        if (held < limit && waiting.isEmpty()) {
            held++
            return
        }
        val turn = Waiter(order)
        waiting.addLast(turn)
        try {
            admit()
            turn.ready.await()
        } catch (failure: Throwable) {
            // Cancellation can win after the slot is granted but before
            // await resumes. Return only a slot we actually received.
            if (!waiting.remove(turn)) release()
            throw failure
        }
    }

    fun release() {
        check(held > 0)
        held--
        admit()
    }
}

/** One main-looper owner per authorized transport. A successor may assume a
 * pending read, but never the previous selection's presentation authority.
 * Completed offers remain single-use and retain their original expiry. */
internal class PublishedReadPool(limit: Int,
    private val nowMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : AutoCloseable {
    val permits = PublishedReadPermits(limit)
    val limit get() = permits.limit
    fun resize(value: Int) = permits.resize(value)

    private class Flight(var target: F1DashFeedCapture.Feed, private val originalOrder: Long) {
        lateinit var job: Job
        var opened = false
        var completed: RollingFeedPreparation? = null
        val waiters = mutableListOf<Long>()
        fun order(): Long = minOf(originalOrder,waiters.minOrNull() ?: originalOrder)
    }
    // Labels can change across edits. Keep the same identity contract as
    // RollingFeedHandoff.take, within this authorized transport and epoch.
    private fun identity(feed: F1DashFeedCapture.Feed) =
        feed.copy(label = "", alternativeManifestUrls = feed.alternativeManifestUrls.toList())

    private val pending = mutableMapOf<F1DashFeedCapture.Feed, Flight>()
    val ready = mutableMapOf<F1DashFeedCapture.Feed,RollingFeedPreparation>()
    private var closed = false
    // A retained handoff is a subscriber in its own right. It spans the
    // gap between cancelling the previous picker and launching its successor.
    // A standalone caller has no such claim. An explicitly empty handoff
    // must also reject a stale child which has not entered acquire yet.
    private var retained: Map<F1DashFeedCapture.Feed,F1DashFeedCapture.Feed>? = null

    /** Transfer an already completed offer without waiting for an open read. */
    fun takeReady(feed: F1DashFeedCapture.Feed, now: Long): RollingFeedPreparation? {
        if (closed) return null
        val key = identity(feed)
        val staged = retained?.get(key) ?: return null
        val probe = ready.remove(staged) ?: return null
        if (probe.reusable(now)) return probe
        probe.close()
        return null
    }

    /** A foreground lane can adopt an active read without queueing behind a
     * forecast that has yet to obtain a permit. Neither deadline is renewed. */
    suspend fun takeOpened(feed: F1DashFeedCapture.Feed, budgetMs: Long,
                          retireQueued: Boolean = false, current: () -> Boolean): RollingFeedPreparation? {
        if (!current()) return null
        val started = nowMs()
        takeReady(feed, started)?.let { return it }
        if (budgetMs <= 0 || closed) return null
        val key = identity(feed)
        val claims = retained ?: return null
        if (key !in claims) return null
        val flight = pending[key]
        if (flight?.opened != true) {
            if (retireQueued && current()) {
                // The foreground is about to open this exact source. Remove
                // the claim before cancellation can wake another queued task.
                retained = claims - key
                pending.remove(key)?.job?.cancel()
            }
            return null
        }
        return withTimeoutOrNull(budgetMs) {
            flight.job.join()
            val now = nowMs()
            if (!current() || remaining(started, budgetMs, now) == 0L ||
                ready[flight.target] !== flight.completed || flight.completed == null) null
            else takeReady(feed, now)
        }
    }

    // A busy looper can delay both LAZY dispatch and timeout delivery. The
    // producer's clock starts at registration, independent of later joins.
    private fun remaining(start: Long, budget: Long, now: Long): Long {
        val elapsed = now - start
        return if (elapsed in 0L until budget) budget - elapsed else 0L
    }

    // Secondary readers share the same permits. A manual label wins even
    // when the same locator has a different label in the Director draft.
    fun retainAlongside(primary: List<F1DashFeedCapture.Feed>, secondary: List<F1DashFeedCapture.Feed>,
                        now: Long): List<F1DashFeedCapture.Feed> {
        val claimed = primary.mapTo(hashSetOf(), ::identity)
        val added = secondary.filter { claimed.add(identity(it)) }
        retain(primary + added, now)
        return added
    }

    fun retain(feeds: List<F1DashFeedCapture.Feed>, now: Long) {
        val wanted = if (closed) emptyMap() else feeds.associateBy(::identity)
        retained = wanted
        // Cancelling the current owner may immediately release a permit and
        // resume the next waiter inline. Withdraw all obsolete claims first.
        val retired = mutableListOf<Job>()
        for ((key,flight) in pending.toMap()) {
            val target = wanted[key]
            if (target == null) {
                pending.remove(key)
                retired.add(flight.job)
            } else flight.target = target
        }
        retired.forEach { it.cancel() }
        for ((key,probe) in ready.toMap()) {
            val target = wanted[identity(key)]
            if (target == null || !probe.reusable(now)) {
                ready.remove(key)
                probe.close()
            } else if (target != key) {
                ready.remove(key)
                if (target in ready) probe.close() else ready[target] = probe
            }
        }
    }

    suspend fun acquire(owner: CoroutineScope, feed: F1DashFeedCapture.Feed,
                        budgetMs: Long, priority: CameraDecision.ReadPriority = CameraDecision.ReadPriority.SPECULATIVE,
                        beforeOpen: (suspend () -> Boolean)? = null,
                        programmeBusy: (() -> Boolean)? = null,
                        load: suspend () -> RollingFeedPreparation?): PublishedMediaWindow? {
        require(programmeBusy == null || beforeOpen != null)
        if (closed || budgetMs <= 0 || owner.coroutineContext[Job]?.isActive == false) return null
        currentCoroutineContext().ensureActive()
        val registered = nowMs()
        val key = identity(feed)
        val target = retained?.let { it[key] ?: return null } ?: feed
        ready[target]?.let {
            if (it.reusable(registered)) return it.window
            ready.remove(target)
            it.close()
        }
        val waiterBudget = remaining(registered, budgetMs, nowMs())
        if (waiterBudget == 0L) return null
        val order = CameraDecision.readOrder(priority,registered,budgetMs)
        val flight = pending[key]?.takeUnless { it.job.isCompleted } ?: Flight(target,order).also { fresh ->
            fresh.job = owner.launch(start = CoroutineStart.LAZY) {
                var result: RollingFeedPreparation? = null
                try {
                    val completed = withTimeoutOrNull(remaining(registered, budgetMs, nowMs())) {
                        // Only a new producer waits. Exact joins and reusable
                        // offers do not spend a worker or wait for the programme.
                        // A refill can start while this producer waits for a
                        // permit. Keep its subscribers and original deadline,
                        // and await the next idle edge outside the permit.
                        var dispatched = false
                        while (!dispatched) {
                            if (beforeOpen?.invoke() == false) return@withTimeoutOrNull false
                            permits.acquire(fresh::order)
                            try {
                                if (closed || pending[key] !== fresh ||
                                    remaining(registered, budgetMs, nowMs()) == 0L) return@withTimeoutOrNull false
                                if (programmeBusy?.invoke() != true) {
                                    fresh.opened = true
                                    result = load()
                                    dispatched = true
                                }
                            } finally { permits.release() }
                        }
                        dispatched
                    }
                    if (completed == true && !closed && pending[key] === fresh) result?.let {
                        currentCoroutineContext().ensureActive()
                        val now = nowMs()
                        if (remaining(registered, budgetMs, now) == 0L || !it.reusable(now)) return@let
                        val replaced = ready.put(fresh.target, it)
                        result = null
                        fresh.completed = it
                        replaced?.close()
                    }
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    // Optional manifest failure leaves ordinary acquisition intact.
                } finally {
                    if (pending[key] === fresh) pending.remove(key)
                    result?.close()
                }
            }
            pending[key] = fresh
        }
        // A short subscriber deadline cannot cancel another owner's longer
        // read. A late subscriber cannot extend the producer's original TTL.
        flight.waiters.add(order)
        try {
            return withTimeoutOrNull(waiterBudget) {
                flight.job.join()
                if (pending[key] === flight) pending.remove(key)
                val now = nowMs()
                flight.completed?.takeIf {
                    !closed && ready[flight.target] === it &&
                        remaining(registered, budgetMs, now) > 0L && it.reusable(now)
                }?.window
            }
        } finally {
            flight.waiters.remove(order)
            if (pending[key] === flight && (flight.job.isCompleted ||
                    flight.waiters.isEmpty() && retained?.containsKey(key) != true)) {
                pending.remove(key)
                flight.job.cancel()
            }
        }
    }

    override fun close() {
        closed = true
        retain(emptyList(),0L)
    }
}
