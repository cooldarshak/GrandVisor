package app.grandvisor

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Main-thread timing ownership; each open of the same race has a new identity. */
internal class TimingWorkCoordinator {
    class Session internal constructor(val contentId: Long)
    class SpeedRequest internal constructor(val session: Session, val radioBase: String)
    @Volatile private var current: Session? = null
    @Volatile private var speedRequest: SpeedRequest? = null
    val contentId get() = current?.contentId
    val sessionOwner get() = current
    val speedsFor get() = speedRequest?.radioBase
    var archiveSpeeds: Map<String, SpeedLog> = emptyMap()
        private set
    var timingJob: Job? = null
    var speedJob: Job? = null
    fun owns(owner: Session) = current === owner
    fun begin(contentId: Long): Session {
        val owner=Session(contentId)
        val oldTiming=timingJob
        val oldSpeed=speedJob
        current=owner
        timingJob=null;speedJob=null;speedRequest=null;archiveSpeeds=emptyMap()
        // Cancellation completion may synchronously re-open timing. Publish
        // the replacement before cancel so the newest owner always wins.
        oldTiming?.cancel();oldSpeed?.cancel()
        return owner
    }
    data class Target(val reference: SessionRef?, val token: String?, val knownLive: Boolean?)

    /** Own source discovery, retry and live-to-archive handoff for one viewer session. */
    fun load(
        scope: CoroutineScope,
        contentId: Long,
        target: () -> Target,
        probeLive: suspend (Session) -> Boolean?,
        report: (String, String) -> Unit,
        diagnostic: (String) -> Unit,
        live: suspend (Session, SessionRef, String) -> Unit,
        replay: suspend (Session, SessionRef, String, Int) -> Unit,
    ) {
        val owner = begin(contentId)
        if(!owns(owner))return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var attempt = 0
            var publicationRetries = 0
            var priorReplay: Target? = null
            while (owns(owner)) {
                val requested = target()
                if (!owns(owner)) return@launch
                val (reference, token, knownLive) = requested
                diagnostic("Session metadata: " +
                    (reference?.let { "meeting=${it.meetingKey}, session=${it.sessionKey}, year=${it.year}" } ?: "missing") +
                    "; timing token=" + if (token == null) "missing" else "present")
                val problem = when {
                    reference == null -> "F1 TV didn't say which session this is"
                    token == null -> "not signed in to F1's timing yet"
                    else -> null
                }
                if (problem != null) {
                    report("Map unavailable: $problem. Trying again…", "BLOCKED: $problem")
                } else {
                    val followsLive = knownLive ?: probeLive(owner)
                    if (!owns(owner)) return@launch
                    when (followsLive) {
                        null -> {
                            report("Waiting for the video stream to identify live timing or replay…", "Video timeline not ready")
                            delay(1_000)
                            continue
                        }
                        true -> {
                            report("Connecting to F1 live timing…", "Source selected: LIVE")
                            live(owner, requireNotNull(reference), requireNotNull(token))
                        }
                        false -> {
                            if (priorReplay?.reference != reference || priorReplay?.token != token) {
                                publicationRetries = 0
                                attempt = 0
                                priorReplay = requested
                            }
                            report("Loading F1 timing archive…", "Source selected: ARCHIVE")
                            try {
                                replay(owner, requireNotNull(reference), requireNotNull(token), attempt)
                                return@launch
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                if (!owns(owner)) return@launch
                                val http = error as? TimingArchiveHttpException
                                val topic = (error as? TimingArchiveEmptyException)?.topic
                                    ?: (error as? TimingArchiveFormatException)?.topic
                                val panel = when (topic) {
                                    TimingArchiveTopic.POSITIONS -> "track positions"
                                    TimingArchiveTopic.TOWER -> "timing tower data"
                                    null -> null
                                }
                                val issue = archiveIssue(error, requireNotNull(reference),
                                    publicationRetries = publicationRetries)
                                if (issue == ArchiveIssue.TRANSIENT &&
                                    (http?.status == 404 || error is TimingSessionMappingException ||
                                        error is TimingArchiveEmptyException)) publicationRetries++
                                val status = when (issue) {
                                    ArchiveIssue.ACCESS -> "F1 declined access to the timing archive (HTTP ${http?.status})."
                                    ArchiveIssue.ABSENT -> "F1 has no archived ${panel ?: "timing"} for this request."
                                    ArchiveIssue.MAPPING -> "Couldn’t match this replay to a timing session."
                                    ArchiveIssue.PARSE -> "Couldn’t read the archived ${panel ?: "timing data"}."
                                    ArchiveIssue.REFUSED -> "F1 refused the timing request (HTTP ${http?.status})."
                                    ArchiveIssue.TRANSIENT -> "Archive timing unavailable. Retrying…"
                                    ArchiveIssue.OTHER -> "Couldn’t load archived timing."
                                }
                                report(status, "ARCHIVE ERROR: type=${error.javaClass.simpleName} " +
                                    "topic=${http?.topic ?: topic} status=${http?.status} issue=$issue")
                                if (issue != ArchiveIssue.TRANSIENT) {
                                    // Keep this owner and its already published panels. No
                                    // further HTTP until corrected metadata or credentials
                                    // arrive. A refused token specifically needs replacement.
                                    while (owns(owner)) {
                                        val updated = target()
                                        if (updated.token != null && updated.reference != null &&
                                            (updated.token != token ||
                                                issue != ArchiveIssue.ACCESS && updated.reference != reference)) break
                                        delay(1_000L)
                                    }
                                    continue
                                }
                            }
                        }
                    }
                }
                if (!owns(owner)) return@launch
                delay(retryDelayMs(attempt++))
            }
        }
        timingJob = job
        job.start()
    }

    fun loadSpeeds(
        scope: CoroutineScope,
        radioBase: String,
        fetch: suspend () -> Map<String, SpeedLog>,
        publish: (Map<String, SpeedLog>) -> Unit,
        reportFailure: (Exception) -> Unit,
    ) {
        val request = beginSpeed(radioBase) ?: return
        if(speedRequest!==request||!owns(request.session))return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var lastFailure: Exception? = null
                for (attempt in 0..3) {
                    if (speedRequest !== request || !owns(request.session)) return@launch
                    val loaded = try {
                        fetch().takeIf { it.isNotEmpty() }.also {
                            if (it == null) lastFailure = IllegalStateException("Car data archive is empty")
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        lastFailure = error
                        if (error is TimingArchiveHttpException && !transientHttp(error.status)) break
                        null
                    }
                    if (loaded != null) {
                        // A throwing observer must not trigger another HTTP read.
                        if (completeSpeed(request, loaded)) publish(loaded)
                        return@launch
                    }
                    if (attempt < 3) delay(retryDelayMs(attempt))
                }
                if (failSpeed(request)) reportFailure(requireNotNull(lastFailure))
            } catch (cancelled: CancellationException) {
                failSpeed(request)
                throw cancelled
            } catch (error: Exception) {
                if (failSpeed(request)) reportFailure(error)
            }
        }
        speedJob = job
        job.start()
    }

    fun beginSpeed(radioBase: String): SpeedRequest? {
        val owner = current ?: return null
        if (speedRequest?.radioBase == radioBase) return null
        val old = speedJob
        speedJob = null
        val request = SpeedRequest(owner, radioBase)
        speedRequest = request
        archiveSpeeds = emptyMap()
        old?.cancel()
        return request
    }
    fun completeSpeed(request: SpeedRequest, loaded: Map<String, SpeedLog>): Boolean {
        if (speedRequest !== request || !owns(request.session)) return false
        archiveSpeeds = loaded
        return true
    }
    fun failSpeed(request: SpeedRequest): Boolean {
        if (speedRequest !== request || !owns(request.session)) return false
        speedRequest = null
        speedJob = null
        archiveSpeeds = emptyMap()
        return true
    }
    fun close() {
        current = null
        speedRequest = null
        archiveSpeeds = emptyMap()
        val oldTiming = timingJob
        val oldSpeed = speedJob
        timingJob = null
        speedJob = null
        oldTiming?.cancel()
        oldSpeed?.cancel()
    }

    internal enum class ArchiveIssue { ACCESS, ABSENT, MAPPING, PARSE, REFUSED, TRANSIENT, OTHER }

    companion object {
        private fun transientHttp(status: Int) = when (status) {
            408, 425, 429, 500, 502, 503, 504 -> true
            else -> false
        }

        // A newly ended live session can precede publication of its index
        // and streams. Old archive misses do not become transient by retrying.
        internal fun archiveIssue(error: Exception, ref: SessionRef, nowMs: Long = System.currentTimeMillis(),
                                  publicationRetries: Int = 0): ArchiveIssue {
            // Without a scheduled start allow the 3, 10 and 30 second
            // discovery retries, never the indefinite one-minute cadence.
            val discovering = publicationRetries < retryDelaysMs.lastIndex
            val publishing = ref.sessionStartUtcMs?.let { nowMs - it in 0L..LiveTimingArchive.SESSION_SPAN_MS }
                ?: (discovering && ref.year == java.time.Instant.ofEpochMilli(nowMs).atOffset(java.time.ZoneOffset.UTC).year)
            return when (error) {
                is TimingArchiveHttpException -> when (error.status) {
                    401, 403 -> ArchiveIssue.ACCESS
                    404 -> if (publishing) ArchiveIssue.TRANSIENT else ArchiveIssue.ABSENT
                    410 -> ArchiveIssue.ABSENT
                    else -> if (transientHttp(error.status)) ArchiveIssue.TRANSIENT else ArchiveIssue.REFUSED
                }
                is TimingArchiveEmptyException -> if (publishing) ArchiveIssue.TRANSIENT else ArchiveIssue.ABSENT
                is TimingSessionMappingException -> if (!error.ambiguous && (error.awaitingClock && discovering || publishing))
                    ArchiveIssue.TRANSIENT else ArchiveIssue.MAPPING
                is org.json.JSONException, is TimingArchiveFormatException, is java.util.zip.DataFormatException ->
                    ArchiveIssue.PARSE
                is java.io.IOException -> ArchiveIssue.TRANSIENT
                else -> ArchiveIssue.OTHER
            }
        }

        fun canRequestArchiveSpeeds(live: Boolean, radioBase: String): Boolean = !live && radioBase.isNotBlank()

        private val retryDelaysMs = longArrayOf(3_000L, 10_000L, 30_000L, 60_000L)
        fun retryDelayMs(attempt: Int) = retryDelaysMs.getOrElse(attempt) { retryDelaysMs.last() }
    }
}
