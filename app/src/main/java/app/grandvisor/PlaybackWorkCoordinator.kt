package app.grandvisor

import app.grandvisor.tiled.CmafCaptureLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.ensureActive

/** Main-looper playback transitions. Detached capture workers drain before their backing data is reset. */
internal class PlaybackWorkCoordinator(
    private val cleanupScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val seekClockNs: () -> Long = System::nanoTime,
) {
    internal class CaptureTicket internal constructor()
    // Identity only. Rebinding the same set of cameras creates a different token.
    internal class CameraRetirement
    private class Capture(
        val source: CmafCaptureLifecycle,
        var previousCleanup: CompletableDeferred<Boolean>?,
        val afterDrain: () -> Unit,
    ) {
        val cleanup = CompletableDeferred<Boolean>()
        val ticket=CaptureTicket()
        var job: Job? = null
        var retirement: CameraRetirement? = null
        var handoffClaimed = false
        var refreshable = false
        var refreshing:Capture? = null
        var rejectedRefresh: RejectedRefresh? = null
    }
    private data class RejectedRefresh(val combined: CompletableDeferred<Boolean>,
                                      val detached: CompletableDeferred<Boolean>)

    private var currentCapture: Capture? = null
    private var latestCleanup: CompletableDeferred<Boolean>? = null
    val captureJob: Job? get() = currentCapture?.job
    val capture: CmafCaptureLifecycle? get() = currentCapture?.source
    private var retryJob: Job? = null
    val retryPending get()=retryJob?.isActive==true
    private var seekJob: Job? = null
    private var pendingSeekCommit: ((Long) -> Unit)? = null
    private var pendingSeekReady: (() -> Boolean)? = null
    private var pendingSeekTimeout: (() -> Unit)? = null
    private var qualityRestartJob: Job? = null
    private var offerJob: Job? = null
    val offerMutex = Mutex()
    private val offerLifecycleMutex = Mutex()
    var castRestartJob: Job? = null
        private set
    val pendingSeek = ControlSeekBatch()

    /** Only an installed rolling archive can refresh its existing MPD while
     * the next local group prepares. No previous cleanup barrier is skipped
     * unless the exact running owner itself already passed that barrier. */
    fun allowRollingRefresh(ticket:CaptureTicket) {
        currentCapture?.takeIf { it.ticket===ticket && it.refreshing==null }?.refreshable=true
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun canRefreshInstalled(): Boolean {
        val incumbent = currentCapture ?: return false
        val rejected = incumbent.rejectedRefresh
        if (rejected != null && latestCleanup === rejected.combined && rejected.detached.isCompleted &&
            rejected.detached.getCompleted()) {
            latestCleanup = incumbent.cleanup
            incumbent.rejectedRefresh = null
        }
        return incumbent.refreshable && incumbent.job?.isActive == true && latestCleanup === incumbent.cleanup
    }

    fun refreshing(source:CmafCaptureLifecycle):Boolean =
        currentCapture?.refreshing?.source === source

    /** Restore the exact producer after a candidate failed before claiming
     * the player. Its retired candidate has independent backing storage. */
    fun restoreRollingRefresh(ticket: CaptureTicket): Boolean {
        val candidate = currentCapture?.takeIf { it.ticket === ticket && !it.handoffClaimed } ?: return false
        val incumbent = candidate.refreshing?.takeIf { it.job?.isActive == true } ?: return false
        if (latestCleanup !== candidate.cleanup || candidate.previousCleanup !== incumbent.cleanup) return false
        candidate.refreshing = null
        candidate.previousCleanup = null
        currentCapture = incumbent
        // A future producer must await both drains. Independent candidate
        // storage can be reclaimed immediately while the incumbent runs.
        val both = CompletableDeferred<Boolean>()
        latestCleanup = both
        incumbent.rejectedRefresh = RejectedRefresh(both, candidate.cleanup)
        cleanupScope.launch {
            val candidateReleased = candidate.cleanup.await()
            val incumbentReleased = incumbent.cleanup.await()
            both.complete(candidateReleased && incumbentReleased)
        }.invokeOnCompletion { both.complete(false) }
        return true
    }

    private fun stopRefresh(owner:Capture) {
        val old=owner.refreshing ?: return
        owner.refreshing=null
        retireCapture(old)
    }

    fun beginRollingRefreshRetirement(ticket: CaptureTicket): CompletableDeferred<Boolean>? {
        val owner=currentCapture?.takeIf { it.ticket===ticket }
            ?: throw kotlinx.coroutines.CancellationException("Rolling capture superseded")
        if (owner.refreshing == null) return null
        stopRefresh(owner)
        return checkNotNull(owner.previousCleanup)
    }

    suspend fun drainRollingRefresh(ticket:CaptureTicket) {
        val retirement = beginRollingRefreshRetirement(ticket) ?: return
        check(retirement.await()) { "Rolling source retirement failed" }
        if(!ownsCapture(ticket)) throw kotlinx.coroutines.CancellationException("Rolling transfer superseded")
    }

    /** A camera edit can prepare alongside its exact incumbent once that
     * producer is installed. It cannot take the cold replacement path. */
    fun prepareRetainedCameraCapture(
        incumbent: CmafCaptureLifecycle,
        source: CmafCaptureLifecycle,
        afterDrain: () -> Unit = {},
    ): CaptureTicket? {
        val running = currentCapture?.takeIf { it.source === incumbent && source !== incumbent } ?: return null
        if (!canRefreshInstalled()) return null
        return installCapture(source, running, afterDrain)
    }

    fun prepareCapture(source: CmafCaptureLifecycle, refreshInstalled:Boolean=false,
                       afterDrain: () -> Unit = {}):CaptureTicket {
        val retained = currentCapture?.takeIf {
            refreshInstalled && it.source !== source && canRefreshInstalled()
        }
        return installCapture(source, retained, afterDrain)
    }

    private fun installCapture(source: CmafCaptureLifecycle, retained: Capture?, afterDrain: () -> Unit): CaptureTicket {
        val old = currentCapture
        val owner = Capture(source, latestCleanup, afterDrain)
        // A cancellation completion may synchronously start an even newer
        // capture. Install the exact successor and its drain chain first.
        owner.refreshing = retained
        currentCapture = owner
        latestCleanup = owner.cleanup
        if (retained == null) old?.let(::retireCapture)
        return owner.ticket
    }
    fun ownsCapture(ticket:CaptureTicket)=currentCapture?.ticket===ticket

    fun launchCapture(scope: CoroutineScope,ticket:CaptureTicket,onRetirementFailure: () -> Unit = {},
                      onCompletion: () -> Unit = {},
                      work: suspend CoroutineScope.() -> Unit):Boolean {
        val owner=currentCapture?.takeIf{it.ticket===ticket}?:return false
        check(owner.job == null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val retired = owner.refreshing != null || owner.previousCleanup?.await() != false
                if (currentCapture === owner) {
                    if (retired) work() else onRetirementFailure()
                }
            } finally {
                stopRefresh(owner)
                if (currentCapture === owner) currentCapture = null
            }
        }
        owner.job = job
        job.invokeOnCompletion {
            // Cancellation before first dispatch skips the coroutine finally.
            // Do not wait on a predecessor that nobody has stopped.
            try {
                onCompletion()
            } finally {
                stopRefresh(owner)
                drain(owner)
            }
        }
        if(!job.start()){
            stopRefresh(owner)
            if(currentCapture===owner)currentCapture=null
            return false
        }
        return true
    }

    /** Append an already-revoked exact-owner retirement to the same drain
     * chain. It survives Activity cancellation; future captures await it. */
    fun retireDetached(retirement:()->Unit){
        val previous=latestCleanup
        val completed=CompletableDeferred<Boolean>()
        latestCleanup=completed
        cleanupScope.launch {
            val prior=previous?.await()!=false
            val released=runCatching{retirement()}.isSuccess
            completed.complete(prior&&released)
        }.invokeOnCompletion{completed.complete(false)}
    }

    /** Only background pruning or a quality upgrade of installed tiles is interruptible. The
     * transfer claim is irreversible even if its publication fence has cleared. */
    fun markCameraRetirement(ticket: CaptureTicket, retirement: CameraRetirement) {
        val owner = checkNotNull(currentCapture)
        check(owner.ticket === ticket && owner.job == null && owner.retirement == null)
        owner.retirement = retirement
    }

    fun ownsCameraRetirement(retirement: CameraRetirement): Boolean =
        currentCapture?.retirement === retirement

    fun claimCameraHandoff(ticket: CaptureTicket) {
        val owner = currentCapture?.takeIf { it.ticket === ticket }
            ?: throw kotlinx.coroutines.CancellationException("Camera retirement superseded")
        owner.handoffClaimed = true
    }

    fun yieldCameraRetirement(retirement: CameraRetirement, revoked: () -> Unit): Boolean {
        val owner = currentCapture ?: return false
        if (owner.retirement !== retirement || owner.handoffClaimed || owner.job?.isActive != true) return false
        currentCapture = null
        // Cancellation can synchronously install another owner. Clear the old
        // preparation flags first. New workers still await the normal drain.
        try { revoked() } finally { retireCapture(owner) }
        return true
    }

    fun cancelCapture() {
        val old = currentCapture ?: return
        currentCapture = null
        retireCapture(old)
    }
    private fun retireCapture(old:Capture) {
        stopRefresh(old)
        val job = old.job
        if (job == null) drain(old) else job.cancel()
    }

    private fun drain(owner: Capture) {
        cleanupScope.launch {
            val prior = owner.previousCleanup?.await() != false
            // Every independent release runs even when another fails. Keep
            // failure sticky for this process owner; do not start another
            // capture on a graph whose previous backing may still be leased.
            val source = runCatching { owner.source.reset() }
            val extra = runCatching { owner.afterDrain() }
            owner.cleanup.complete(prior && source.isSuccess && extra.isSuccess)
        }.invokeOnCompletion { owner.cleanup.complete(false) }
    }

    fun launchOffer(scope: CoroutineScope, work: suspend CoroutineScope.() -> Unit): Job {
        val old=offerJob
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Cancellation is a request, not proof that the previous offer's IO has drained.
                offerLifecycleMutex.withLock {
                    coroutineContext.ensureActive()
                    if (offerJob === coroutineContext[Job]) work()
                }
            } finally { if (offerJob === coroutineContext[Job]) offerJob = null }
        }
        // Install the new identity before cancellation can run a reentrant
        // completion callback. A still newer request may cancel this lazy job.
        offerJob = job
        old?.cancel()
        if(offerJob===job)job.start() else job.cancel()
        return job
    }

    fun cancelOffer() {
        val old = offerJob
        offerJob = null
        old?.cancel()
    }

    fun scheduleRetry(scope: CoroutineScope, delayMs: Long, retry: () -> Unit) {
        val old=retryJob
        val job=scope.launch(start=CoroutineStart.LAZY) {
            delay(delayMs)
            if(retryJob===coroutineContext[Job]){
                retryJob=null
                retry()
            }
        }
        retryJob=job
        old?.cancel()
        if(retryJob===job)job.start() else job.cancel()
    }

    fun cancelRetry() {
        val old = retryJob
        retryJob = null
        old?.cancel()
    }

    fun coalesceSeek(scope: CoroutineScope, targetMs: Long, canCommit: () -> Boolean = { true },
                     onTimeout: () -> Unit = {}, commit: (Long) -> Unit) {
        // The latest target belongs to the latest caller's exact owner. A
        // replacement during this fixed window must not inherit the first
        // caller's stale owner guard.
        pendingSeekCommit = commit
        pendingSeekReady = canCommit
        pendingSeekTimeout = onTimeout
        if (!pendingSeek.offer(targetMs)) return
        seekJob = scope.launch {
            delay(ControlSeekBatch.WINDOW_MS)
            val blockedAt = seekClockNs()
            while (pendingSeekReady?.invoke() == false) {
                if (seekClockNs() - blockedAt >= 35_000_000_000L) {
                    val timeout = pendingSeekTimeout
                    pendingSeek.clear(); pendingSeekCommit = null; pendingSeekReady = null; pendingSeekTimeout = null
                    seekJob = null
                    timeout?.invoke()
                    return@launch
                }
                delay(40L)
            }
            val latest = pendingSeek.take()
            val callback = pendingSeekCommit
            pendingSeekCommit = null
            pendingSeekReady = null
            pendingSeekTimeout = null
            seekJob = null
            if (latest != null) callback?.invoke(latest)
        }
    }

    /** One pending quality replacement on the main looper. The first request
     * establishes the short bounded window; subsequent choices replace its
     * callback without opening another capture or decoder. */
    private var pendingQualityRestart: (() -> Unit)? = null

    fun coalesceQualityRestart(scope: CoroutineScope, restart: () -> Unit) {
        pendingQualityRestart = restart
        if (qualityRestartJob?.isActive == true) return
        qualityRestartJob = scope.launch(start = CoroutineStart.LAZY) {
            // Drain same-turn UI changes. No fixed timer before validation.
            kotlinx.coroutines.yield()
            val latest = pendingQualityRestart
            pendingQualityRestart = null
            qualityRestartJob = null
            latest?.invoke()
        }
        qualityRestartJob?.start()
    }

    fun cancelQualityRestart() {
        val old = qualityRestartJob
        qualityRestartJob = null
        pendingQualityRestart = null
        old?.cancel()
    }

    fun scheduleCastRestart(scope: CoroutineScope, restart: () -> Unit) {
        val old=castRestartJob
        val job=scope.launch(start=CoroutineStart.LAZY) {
            delay(1_000)
            if(castRestartJob===coroutineContext[Job]){
                castRestartJob=null
                restart()
            }
        }
        castRestartJob=job
        old?.cancel()
        if(castRestartJob===job)job.start() else job.cancel()
    }

    fun cancelCastRestart() {
        val old = castRestartJob
        castRestartJob = null
        old?.cancel()
    }

    fun cancelControlSeek() {
        val old = seekJob
        seekJob = null
        pendingSeekCommit = null
        pendingSeekReady = null
        pendingSeekTimeout = null
        pendingSeek.clear()
        old?.cancel()
        cancelCastRestart()
    }
}
