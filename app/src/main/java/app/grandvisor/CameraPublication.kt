package app.grandvisor

/** Main-looper binding independent of the opt-in diagnostics trace. Never
 * grants playback permission. A missing binding only withholds attribution. */
internal class CameraPublication(
    val request: CameraDecision.Request,
    channels: List<Channel>,
    receiver: Any?,
    val programmeBefore: PlanA31PlaybackEndpoint? = null,
    naturalDirectorDrivers: Set<String> = emptySet(),
) {
    private val directorDrivers = naturalDirectorDrivers.takeIf {
        request.priority == 2 && receiver != null &&
            request.route in setOf(CameraPlaybackOwner.GRANDVISOR_CAST,CameraPlaybackOwner.GOOGLE_CAST)
    }?.sorted().orEmpty()
    private var directorMotion: org.json.JSONObject? = null
    private var protectedRead: Pair<Long, app.grandvisor.tiled.F1DashFeedCapture.SourceRead>? = null

    fun bindProtectedSourceRead(version: Long, read: app.grandvisor.tiled.F1DashFeedCapture.SourceRead) {
        if (read.beginNs >= request.signal && read.endNs >= read.beginNs) protectedRead = version to read
    }

    fun protectedSourceRead(): org.json.JSONObject? = protectedRead?.let { (version, read) ->
        fun prerequisite(source: app.grandvisor.tiled.F1DashFeedCapture.PrerequisiteRead?) =
            source?.takeIf { it.beginNs >= request.signal }?.let {
                org.json.JSONObject().put("requestId",it.requestId).put("bytes",it.bytes)
                    .put("beginNs",it.beginNs).put("endNs",it.endNs)
            }
        org.json.JSONObject().put("outputVersion",version).put("lane",read.lane).put("requestId",read.requestId)
            .put("bytes",read.bytes).put("beginNs",read.beginNs).put("endNs",read.endNs)
            .put("manifest",prerequisite(read.manifest)).put("initialization",prerequisite(read.initialization))
            .put("playlist",prerequisite(read.playlist)).put("directMedia",read.directMedia)
            .put("bodyHistory",read.bodyHistory?.name).put("protocol",read.protocol.name)
    }

    fun takeNaturalDirectorMotion(): org.json.JSONObject? = directorMotion.also { directorMotion = null }

    private val ordered = channels.toList()
    private val owner = receiver?.let { java.lang.ref.WeakReference(it) }
    private var revision = -1L
    private var sentNs = -1L
    private var loadId = ""
    private var pending = false
    private var complete = false
    private var earlyRetryUsed = false

    fun ownsReceiver(receiver: Any?): Boolean =
        if (owner == null) receiver == null else receiver != null && owner.get() === receiver

    fun matches(content: Long, epoch: Long, selected: List<Channel>, receiver: Any?): Boolean =
        request.current() && request.content == content && request.epoch == epoch &&
            ownsReceiver(receiver) &&
            ordered == selected && selected.isNotEmpty() && selected.distinct().size == selected.size

    fun needsDispatch() = !complete && !pending && request.current()

    fun cancelDispatch(load: String, version: Long): Boolean {
        if (complete || !pending || revision != version || load != loadId) return false
        if (!request.withdrawRevision(version, remote = true)) return false
        pending = false
        return true
    }

    // Only the first confirmed send failure may wake the sender ahead of
    // its normal cadence. A repeated failure still gets the ordinary retry.
    fun takeEarlyRetry(nowNs: Long): Boolean {
        if (!needsDispatch() || revision <= 0 || earlyRetryUsed || nowNs !in sentNs until request.deadline) return false
        earlyRetryUsed = true
        return true
    }

    /** The retained-layout grace has already elapsed. A receipt probe for
     * this intent must not start another wait for the same layout. */
    fun expireDispatch(load: String, version: Long) {
        if (complete || revision != version || load != loadId) return
        retire()
    }

    /** Preparation owns the request until a load has been accepted for dispatch. */
    fun retireUnsent() {
        if (!pending) retire()
    }

    fun retire() {
        if (complete) return
        complete = if (revision > 0L) request.retireRevision(revision, remote = true)
        else request.retireUnstagedPublication()
    }

    fun dispatch(load: String, version: Long, nowNs: Long): Boolean {
        if (complete || !request.current() || load.isBlank() || version <= revision || nowNs < request.signal) return false
        if (pending && load != loadId) return false
        if (!request.stageRevision(version, remote=true, stagedAt=nowNs)) return false
        revision = version
        loadId = load
        sentNs = nowNs
        pending = true
        return true
    }

    /** Register the revision before it can become visible to the receiver.
     * A refused send leaves the same request eligible for a newer revision. */
    fun dispatchTo(load: String, version: Long, nowNs: Long, send: () -> Boolean): Boolean {
        if (!dispatch(load,version,nowNs)) return false
        var sent = false
        try {
            sent = send()
            return sent
        } finally {
            if (!sent) cancelDispatch(load,version)
        }
    }

    /** Only call after the receiver gate verified the load, source rectangles
     * and both advancing media timestamps. Elapsed time includes retries and
     * return transport. Never treat it as a local presentation clock. */
    fun receive(load: String, version: Long, nowNs: Long,
                directorAcquisition: PairedDirectorAcquisition? = null): Long? {
        if (complete || !pending || !request.current() || load != loadId ||
            version != revision || nowNs <= sentNs) return null
        if (!request.finishRevision(version, remote=true, observedNs=nowNs)) return null
        complete = true
        if (directorDrivers.isNotEmpty()) directorMotion = org.json.JSONObject()
            .put("request",request.id).put("epoch",request.epoch).put("route",request.route.name)
            .put("revision",revision).put("drivers",directorDrivers.joinToString(","))
            .put("detectedNs",request.signal).put("senderDispatchNs",sentNs).put("senderReceiptNs",nowNs)
            .put("evidence","RECEIVER_MOTION_UPPER_BOUND")
            .apply {
                if (request.route == CameraPlaybackOwner.GRANDVISOR_CAST) {
                    directorAcquisition?.matchedOrigins(directorDrivers, request.signal, sentNs)?.let { origins ->
                        put("videoRead", directorAcquisition.video.json().apply { remove("relayResourceId") })
                        put("originReads", org.json.JSONArray(origins.map { it.json() }))
                    }
                }
            }
        return nowNs - request.signal
    }
}

internal data class PairedCameraOrigin(val fragmentId: String, val version: Long,
                                       val read: app.grandvisor.tiled.F1DashFeedCapture.SourceRead) {
    fun json() = org.json.JSONObject().put("outputVersion", version).put("lane", read.lane)
        .put("requestId", read.requestId).put("bytes", read.bytes).put("beginNs", read.beginNs)
        .put("endNs", read.endNs).put("protocol", read.protocol.name)
}

internal data class PairedDirectorAcquisition(
    val video: app.grandvisor.cast.local.ReceiverVideoRead,
    val sourceByDriver: Map<String, Int>,
    val origins: List<PairedCameraOrigin>,
) {
    fun matchedOrigins(drivers: List<String>, signalNs: Long, dispatchNs: Long): List<PairedCameraOrigin>? {
        val fragment = video.relayResourceId ?: return null
        val lanes = drivers.map { sourceByDriver[it] ?: return null }
        if (lanes.isEmpty() || lanes.distinct().size != lanes.size) return null
        val matched = lanes.map { lane ->
            origins.singleOrNull {
                it.fragmentId == fragment && it.read.lane == lane &&
                    it.read.beginNs >= signalNs && it.read.endNs in it.read.beginNs..dispatchNs
            } ?: return null
        }
        return matched.takeIf {
            it.map { entry -> entry.version }.distinct().size == 1 &&
                it.map { entry -> entry.read.requestId }.distinct().size == lanes.size
        }
    }
}

/** A cold paired load must prove its own advancing scene. A renderer ACK
 * or two samples from the incumbent load cannot settle the selection. */
internal class PairedCameraReplacement(val publication: CameraPublication, private val load: String,
                                       private val revision: Long, private val lanes: String,
                                       private val originReads: List<PairedCameraOrigin> = emptyList(),
                                       private val relayOrigins: ((String) -> List<PairedCameraOrigin>)? = null) {
    data class Evidence(val elapsedNs: Long, val audioHealthy: Boolean?, val revision: Long = 0L,
                        val videoRead: app.grandvisor.cast.local.ReceiverVideoRead? = null,
                        val originRead: PairedCameraOrigin? = null)

    fun receive(receiver: Any, epoch: Long, selected: List<Channel>,
                window: app.grandvisor.cast.local.ReceiverProgrammeWindow,
                atMs: Long, atNs: Long, receiverEpoch: Long): Evidence? {
        val request = publication.request
        if (!publication.matches(request.content, epoch, selected, receiver) ||
            window.sceneStart(receiver, load, receiverEpoch, atMs, lanes) == null) return null
        val elapsed = publication.receive(load, revision, atNs) ?: return null
        val video = window.sceneVideoRead(receiver, load, receiverEpoch, atMs, lanes)
        val fragment = video?.relayResourceId
        val origin = (fragment?.let { relayOrigins?.invoke(it) } ?: originReads).singleOrNull {
            fragment != null && it.fragmentId == fragment && it.read.beginNs >= request.signal &&
                it.read.endNs in it.read.beginNs..atNs
        }
        return Evidence(elapsed, window.sceneAudioHealthy(receiver, load, receiverEpoch, atMs, lanes),
            revision, video, origin)
    }
}
