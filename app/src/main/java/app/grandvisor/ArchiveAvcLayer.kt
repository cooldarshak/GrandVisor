package app.grandvisor

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.grandvisor.tiled.AvcCadence
import app.grandvisor.tiled.AvcManifestBootstrap
import androidx.media3.exoplayer.hls.HlsManifest
import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import app.grandvisor.tiled.AvcArchiveSamples
import app.grandvisor.tiled.AvcArchiveWindow
import app.grandvisor.tiled.AvcCpuCounters
import app.grandvisor.tiled.AvcHlsSegments
import app.grandvisor.tiled.AvcPhasedRows
import app.grandvisor.tiled.AvcPhasedTransport
import app.grandvisor.tiled.AvcProgrammeClock
import app.grandvisor.tiled.AvcPhasedLookahead
import app.grandvisor.tiled.AvcRenditions
import app.grandvisor.tiled.AvcSceneSink
import app.grandvisor.tiled.AvcSequenceDecoder
import app.grandvisor.tiled.AvcSurfaceFrames
import app.grandvisor.tiled.AvcOutputFailure
import app.grandvisor.tiled.AvcPictureHealth
import app.grandvisor.tiled.AvcTexturePixels
import app.grandvisor.tiled.AvcTransportInput
import app.grandvisor.tiled.ArchiveCameraChange
import app.grandvisor.tiled.ArchiveStartupClock
import app.grandvisor.tiled.ArchiveFetchDeadline
import app.grandvisor.tiled.NativeStitchingDeviceBudget
import app.grandvisor.tiled.PreparedArchivePlaylistStore
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class AvcCamera(val tile: Tile, val feed: FeedPlayer, val channel: Int)

@Composable
internal fun ArchiveAvcLayer(app: AppState, cameras: List<AvcCamera>, width: Float, height: Float) {
    if (width <= 0 || height <= 0) return
    val scope = rememberCoroutineScope()
    val epoch = app.avcPlaybackEpoch
    // A→subset→A can return the same list key while the decoder is already
    // consuming fewer lanes. Key against the last visible set as well.
    val retainedSurface = app.avcHandoff.retainedSurface(cameras, epoch, app.playbackSpeed)
    val surface = retainedSurface ?: cameras
    if (cameras.size == 1 && surface.size == 1) return
    val owner = androidx.compose.runtime.remember { AvcSurfaceIdentity() }
    val serial = owner.next(cameras, retaining = retainedSurface != null)
    androidx.compose.runtime.SideEffect { owner.commit(cameras, serial) }
    key(surface, serial, epoch, app.playbackSpeed) {
        AndroidView(
            factory = { context -> AvcOutputContainer(context, app, cameras, scope, epoch) },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.output.detach() },
            update = { container ->
                container.output.update(cameras, VideoScene(width, height, 2 * cameras.size, 2, cameras.size,
                    cameras.mapIndexed { index, camera ->
                        val t = camera.tile
                        VideoWindow(t.id, index, t.x, t.y, t.w, t.h, t.z)
                    }))
            }
        )
    }
}

@android.annotation.SuppressLint("ViewConstructor")
private class AvcOutputContainer(context: Context, app: AppState, cameras: List<AvcCamera>,
                                 scope: CoroutineScope, epoch: Long) : FrameLayout(context) {
    private val retained = ImageView(context).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ImageView.ScaleType.FIT_CENTER
        visibility = GONE
    }
    val output = AvcOutputView(context, app, cameras, scope, epoch, ::hold)

    init {
        addView(retained)
        addView(output, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun hold(frame: android.graphics.Bitmap?, window: VideoWindow?) {
        retained.setImageBitmap(frame)
        if (frame == null || window == null) {
            retained.visibility = GONE
            return
        }
        retained.layoutParams = LayoutParams(window.width.toInt().coerceAtLeast(1),
            window.height.toInt().coerceAtLeast(1)).apply {
            leftMargin = window.x.toInt()
            topMargin = window.y.toInt()
        }
        retained.visibility = VISIBLE
    }
}

internal class AvcSurfaceIdentity {
    private var previous = emptyList<AvcCamera>()
    private var serial = 0L

    fun next(cameras: List<AvcCamera>, retaining: Boolean): Long =
        if (!retaining && cameras != previous && previous.isNotEmpty()) serial + 1 else serial

    fun commit(cameras: List<AvcCamera>, value: Long) {
        previous = cameras
        serial = value
    }
}

// Created exclusively by the Compose factory with a live session. XML inflation is unsupported.
@android.annotation.SuppressLint("ViewConstructor")
private class AvcOutputView(context: Context, private val app: AppState,
                            private var cameras: List<AvcCamera>, private val scope: CoroutineScope,
                            private val epoch: Long,
                            private val holdFrame: (android.graphics.Bitmap?, VideoWindow?) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private class Display(val cameras: List<AvcCamera>, val qualities: List<VideoQuality>, val scene: VideoScene) {
        val ids = cameras.map { it.channel }
        val projection = ids to scene
    }
    @Volatile private var displayState: Display? = null
    private val projectionWake = java.lang.Object()

    private fun wakeLookahead() = synchronized(projectionWake) { projectionWake.notifyAll() }

    fun update(next: List<AvcCamera>, scene: VideoScene) {
        val qualities = next.map(app::avcQuality)
        val previous = displayState
        // Keep the same scene object on quality-only updates. The EGL worker
        // rebuilds vertex buffers when the geometry object changes.
        val model = previous?.takeIf { it.cameras == next && it.qualities == qualities && it.scene == scene }
            ?: Display(next, qualities, previous?.scene?.takeIf { it == scene } ?: scene)
        val owner = session
        if (owner?.reconcileExpansion(model) == false) return
        if (model === previous) return
        if (next == cameras && previous != null && previous.qualities != qualities &&
            owner?.restartPhasedQuality(next) == true) return
        if (next != cameras) {
            if (owner != null && app.avcHandoff.canChangeAtBoundary(next, epoch, app.playbackSpeed)) {
                owner.prepareExpansion(model)
                return
            }
            if (session?.project(next) == false) {
                session?.stop()
                return
            }
            cameras = next
        }
        displayState = model
        if (previous?.ids?.size == 1 && model.ids.size > 1) wakeLookahead()
    }
    private var session: Attempt? = null
    private var released = false
    private val viewportRevision = AtomicLong()
    private companion object {
        const val HANDOFF_TIMEOUT_MS = 5_000L
        const val MAX_LATCH_LAG_MS = 750L
    }

    init {
        isOpaque = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        alpha = 1f / 255f
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        if (released) return
        alpha = 1f / 255f
        val next = Attempt(texture)
        session = next
        next.start()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        if (session?.texture === texture) viewportRevision.incrementAndGet()
    }
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        session?.takeIf { it.texture === texture }?.observed()
    }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        val prior = session?.takeIf { it.texture === texture } ?: return true
        session = null
        prior.stop()
        // TextureView transfers ownership. Never release while EGL can still swap.
        prior.job.invokeOnCompletion { texture.release() }
        return false
    }

    fun detach() {
        released = true
        session?.stop()
    }

    private class StalePreflight : IllegalStateException()
    private class OutputFault(val reason: AvcOutputFailure) : IllegalStateException()
    private class FrameStall(val programmeMs: Long, val pictureUs: Long) : IllegalStateException()

    private data class ReservedSlot(val priorId: Int?, val limit: AvcRenditions.Size)
    private data class ProgrammeDrop(val before: List<Int>, val after: List<Int>)

    private class Expansion(private val initialDisplay: Display, val previous: Display, val selectionEpoch: Long,
                            val trace: A4SwitchTiming?) {
        @Volatile var display = initialDisplay
        val newIndices = initialDisplay.ids.indices.filter { initialDisplay.ids[it] !in previous.ids }
        val streams = initialDisplay.cameras.map { it.feed.sourceStream }
        @Volatile var incoming: List<AvcHlsSegments.Choice>? = null
        @Volatile var lanes: Map<Int, AvcRenditions> = emptyMap()
        @Volatile var assigned: Map<Int, ReservedSlot> = emptyMap()
        val fence = AvcExpansionFence()
        val accepted get() = fence.accepted

        fun matches(next: Display) = display.cameras == next.cameras && display.qualities == next.qualities &&
            display.scene.width == next.scene.width && display.scene.height == next.scene.height &&
            matchesIncomingQuality(next)

        private fun matchesIncomingQuality(next: Display): Boolean = newIndices.all { i ->
            if (next.qualities[i] != VideoQuality.AUTO) return@all true
            val channel = next.ids[i]
            val lane = lanes[channel] ?: return@all true
            val limit = if (accepted) assigned[channel]?.limit ?: return@all true else lane.offeredEnvelope
            val before = initialDisplay.scene.windows[i]
            val after = next.scene.windows[i]
            lane.sameAutoTarget(limit, before.width.toInt(), before.height.toInt(),
                after.width.toInt(), after.height.toInt())
        }
    }

    private inner class Attempt(val texture: SurfaceTexture) {
        private val speed = app.playbackSpeed
        private val original = cameras
        private val originalStreams = original.map { it.feed.sourceStream }
        private val authorized = app.avcAuthorization(original.first().tile.contentId)
        private val networkAtStart = DefaultNetworkEpoch.snapshot()
        private val commentaryNetwork = { DefaultNetworkEpoch.snapshot().takeIf { it == networkAtStart } }
        private val commentaryPlaylists = PreparedArchivePlaylistStore(currentScope = commentaryNetwork)
        @Volatile private var lastSwapNs = 0L
        private var retire: Job? = null
        @Volatile private var expansion: Expansion? = null
        private var expansionJob: Job? = null
        private var programmePlaylist: androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist? = null
        private var expansionBudget: AvcPlaybackAdmission.ExpansionBudget? = null
        private val addedLeases = mutableMapOf<FeedPlayer, PlayInfo>()
        @Volatile private var laneLimits: Map<Int, AvcRenditions.Size> = emptyMap()
        private var originalLimits: Map<Int, AvcRenditions.Size> = emptyMap()
        @Volatile private var addedLanes: Map<Int, AvcRenditions> = emptyMap()
        @Volatile private var maximumGroupFrames = 0
        @Volatile private var codecGeneration = 0L
        private val cpuCounters = if (PlanRProductionBenchmark.collectAvcCpu) AvcCpuCounters() else null
        @Volatile private var programmeDrop: ProgrammeDrop? = null
        @Volatile private var phasedTransportActive = false

        fun restartPhasedQuality(next: List<AvcCamera>): Boolean {
            if (!phasedTransportActive || !authorized() || !job.isActive) return false
            app.restartAvcExpansion(next)
            return true
        }

        private fun permitsProgrammeDrop(previous: List<Int>, next: List<Int>): Boolean {
            val drop = programmeDrop ?: return false
            return job.isActive && networkAtStart == DefaultNetworkEpoch.snapshot() && next == drop.after &&
                previous.firstOrNull() == drop.before.firstOrNull() &&
                previous.filter { it in drop.before } == drop.before
        }

        fun reconcileExpansion(next: Display): Boolean {
            val request = expansion ?: return true
            if (request.selectionEpoch == app.avcSelectionEpoch() && request.matches(next)) return true
            if (!request.fence.discardUnclaimed()) {
                app.restartAvcExpansion(next.cameras)
                return false
            }
            expansion = null
            expansionJob?.cancel()
            expansionJob = null
            for (i in request.newIndices) {
                releaseExpansionLease(request.display.cameras[i].feed)
            }
            report("EXPANSION_SUPERSEDED")
            return true
        }

        private fun takeAdditionalVideo(feed: FeedPlayer) {
            addedLeases[feed] = feed.sourceStream
            feed.takeDirectAvcVideo(this, programme = false)
        }

        private fun releaseExpansionLease(feed: FeedPlayer) {
            if (feed !in addedLeases) return
            try {
                feed.returnAvcVideo(this, programme.player.currentPosition, app.playing)
                addedLeases.remove(feed)
            } catch (error: Exception) {
                report("EXPANSION_RELEASE_FAILED", error.javaClass.simpleName)
            }
        }

        fun prepareExpansion(next: Display) {
            val currentRequest = expansion
            if (currentRequest != null) {
                if (currentRequest.display.scene != next.scene) {
                    currentRequest.display = next
                }
                return
            }
            val budget = expansionBudget
            val prior = displayState
            val programmeTimeline = programmePlaylist
            if (budget == null || prior == null || programmeTimeline == null ||
                AvcManifestBootstrap.usesTransportStream(programmeTimeline) || !installed || !job.isActive || !authorized() ||
                next.cameras.size > budget.maxCameras || prior.ids.size < 2) {
                app.restartAvcExpansion(next.cameras)
                return
            }

            val trace = app.avcSwitchTiming(next.cameras.first().tile.contentId)
            val request = Expansion(next, prior, app.avcSelectionEpoch(), trace)
            val networkScope = { DefaultNetworkEpoch.snapshot().takeIf { it == networkAtStart } }
            val requested = request.newIndices.map { i ->
                AvcManifestBootstrap.Source(next.ids[i], request.streams[i].url, next.qualities[i],
                    next.scene.windows[i].width.toInt(), next.scene.windows[i].height.toInt())
            }
            val metadata = app.avcMetadataScope()
            val reader = app.avcArchiveReader()
            val windowMs = (programmeTimeline.targetDurationUs / (1_000.0 * speed)).toLong()
            // Allow more than one segment opportunity without holding the
            // old layout indefinitely when the provider is slow.
            val deadlineMs = windowMs.coerceIn(1_000L, 5_000L) * 3
            expansion = request
            fun ownsRequest() = expansion === request && request.selectionEpoch == app.avcSelectionEpoch()
            expansionJob = scope.launch {
                try {
                    val incoming = withTimeoutOrNull(deadlineMs) {
                        val worker = currentCoroutineContext()
                        withContext(Dispatchers.IO) { metadata.noteCameraEdit() }
                        val newLanes = AvcManifestBootstrap.loadIncoming(requested, programmeTimeline, reader, trace,
                            metadata, networkScope, cadenceUs = cadence) {
                            worker.isActive && ownsRequest() && networkScope() != null
                        }
                        ensureActive()
                        check(ownsRequest() && current())
                        val cameras = request.newIndices.map(next.cameras::get)
                        check(newLanes.all { it.cadenceUs == 0L || it.cadenceUs == cadence })
                        request.assigned = assignSlots(next.ids, cameras.map { it.channel },
                            newLanes.map { it.size }, budget) ?: error("AVC lane capacity")
                        request.lanes = newLanes.mapIndexed { i, lane ->
                            val camera = cameras[i]
                            camera.channel to AvcRenditions(camera.channel, lane.master, lane.playlist,
                                lane.size, next.qualities[request.newIndices[i]], cadence, metadata, networkScope)
                        }.toMap()
                        val currentDisplay = request.display
                        if (!request.matches(currentDisplay)) {
                            if (reconcileExpansion(currentDisplay)) prepareExpansion(currentDisplay)
                            return@withTimeoutOrNull true
                        }
                        check(cameras.all { it.feed.canTransferDirectAvc })
                        for (camera in cameras) takeAdditionalVideo(camera.feed)
                        check(cameras.all { it.feed.avcVideoRetired(this@Attempt, false) })
                        request.incoming = newLanes.mapIndexed { i, lane ->
                            AvcHlsSegments.Choice(cameras[i].channel, lane.playlist, lane.size.width to lane.size.height,
                                switchTrace = trace)
                        }
                        while (ownsRequest() && current()) delay(50)
                        !ownsRequest()
                    }
                    if (incoming != true && ownsRequest() && current())
                        app.restartAvcExpansion(request.display.cameras)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    report("EXPANSION_DEFERRED", failure.javaClass.simpleName)
                    if (ownsRequest() && current()) app.restartAvcExpansion(request.display.cameras)
                }
            }
        }

        private fun assignSlots(
            nextIds: List<Int>, newIds: List<Int>, sizes: List<AvcRenditions.Size>,
            budget: AvcPlaybackAdmission.ExpansionBudget
        ): Map<Int, ReservedSlot>? {
            // Replacements inherit a retired slot's maximum resolution and
            // rate. Matching whole slots keeps the total admitted envelope.
            val slots = laneLimits.filterKeys { it !in nextIds || it in newIds }.map { (id, size) ->
                ReservedSlot(id, size)
            } + List((budget.maxCameras - laneLimits.size).coerceAtLeast(0)) {
                ReservedSlot(null, AvcRenditions.Size(budget.cost.width, budget.cost.height, budget.additionalRate))
            }
            val used = BooleanArray(slots.size)
            val assigned = linkedMapOf<Int, ReservedSlot>()
            fun match(index: Int): Boolean {
                if (index == newIds.size) return true
                val id = newIds[index]
                val size = sizes[index]
                for ((slotIndex, slot) in slots.withIndex()) {
                    if (used[slotIndex] || !size.fits(slot.limit)) continue
                    val original = originalLimits[id]
                    val limit = if (original == null) slot.limit else AvcRenditions.Size(
                        minOf(slot.limit.width, original.width), minOf(slot.limit.height, original.height),
                        minOf(slot.limit.rate, original.rate))
                    if (!size.fits(limit)) continue
                    assigned[id] = slot.copy(limit = limit)
                    used[slotIndex] = true
                    if (match(index + 1)) return true
                    used[slotIndex] = false
                    assigned.remove(id)
                }
                return false
            }
            return assigned.takeIf { match(0) }
        }

        private fun presentExpansion(request: Expansion) {
            if (expansion !== request || !request.accepted || request.selectionEpoch != app.avcSelectionEpoch() || !current())
                return
            val next = request.display
            val offers = request.newIndices.map(next.cameras::get).associate { camera ->
                val limit = request.assigned.getValue(camera.channel).limit
                camera.feed.sourceStream.profileLabel to request.lanes.getValue(camera.channel).sizes()
                    .filter { it.fits(limit) }.map { it.width to it.height }.distinct()
            }
            if (!app.avcHandoff.changeAtBoundary(token, next.cameras, offers)) {
                app.restartAvcExpansion(next.cameras)
                return
            }
            cameras = next.cameras
            displayState = next
            channelIds = next.ids
            sourceLabels = next.cameras.map { it.feed.sourceStream.profileLabel }.toSet()
            recordedMotion = false
            visibleSwaps = AvcSwapPair(next.scene.windows.map { it.id }, lastSwapNs)
            expansion = null
            expansionJob?.cancel()
            expansionJob = null
            val survivors = next.cameras.mapTo(mutableSetOf()) { it.feed }
            addedLeases.keys.filter { it !in survivors }.forEach(::releaseExpansionLease)
            report("EXPANSION_PRESENTED")
        }

        fun project(next: List<AvcCamera>): Boolean {
            if (!authorized() || !job.isActive) return false
            val grace = if (next.size == 1) RetainedArchiveProjection.dispatchGraceMs(0, 1,
                programme.player.totalBufferedDuration, programme.recoveringProgramme, speed,
                app.avcRetentionUnderPressure || !programme.player.isPlaying) else 0L
            val prior = displayState
            val added = next.filter { it !in cameras }
            if (!installed || !app.avcHandoff.project(token, next, grace,
                    canRetain = { !app.avcRetentionUnderPressure }, claimRestored = {
                        try {
                            for (camera in added) takeAdditionalVideo(camera.feed)
                            added.all { it.feed.avcVideoRetired(this, programme = false) }
                        } catch (error: Exception) {
                            report("PROJECTION_RESTORE_FAILED", error.javaClass.simpleName)
                            false
                        }
                    }) {
                    authorized() && networkAtStart == DefaultNetworkEpoch.snapshot() && prior != null &&
                        prior.cameras.indices.all { app.avcQuality(prior.cameras[it]) == prior.qualities[it] }
                }) return false
            // A single survivor can use the buffered picture during retirement.
            // The multi-lane decoder must not receive a one-lane splice.
            if (next.size > 1 && prior != null && prior.ids.first() != next.first().channel) {
                programmeDrop = ProgrammeDrop(prior.ids, next.map { it.channel })
            }
            retire?.cancel()
            if (next.size == 1) {
                retire = scope.launch {
                    yield()
                    delay(grace)
                    if (session === this@Attempt && cameras.size == 1) stop()
                }
            } else if (phasedTransportActive && next != original) {
                // Apply the authorized projection now. Re-admit the reduced
                // source set on the next control turn to stop obsolete reads.
                retire = scope.launch {
                    yield()
                    if (session === this@Attempt && cameras == next && authorized())
                        app.restartAvcExpansion(next)
                }
            }
            addedLeases.keys.removeAll { it.terminalPlayerReleased }
            app.avcProjection(added.size, next.size)
            channelIds = next.map { it.channel }
            sourceLabels = next.map { it.feed.sourceStream.profileLabel }.toSet()
            recordedMotion = false
            visibleSwaps = AvcSwapPair(next.map { it.tile.id }, lastSwapNs)
            report(if (prior?.ids?.firstOrNull() != next.first().channel) "PROGRAMME_VIDEO_REMOVED" else "PROJECTED")
            return true
        }
        private val programme = cameras.first().feed
        private val sources = originalStreams
        private var channelIds = cameras.map { it.channel }
        private var sourceLabels = sources.map { it.profileLabel }.toSet()
        @Volatile private var visibleSwaps: AvcSwapPair? = null
        private var recordedMotion = false
        private val output = Surface(texture)
        private val last = AtomicLong(-1L)
        private val late = AtomicLong()
        private val lastDroppedUs = AtomicLong(-1L)
        private val surfaceFrames = AvcSurfaceFrames()
        private val awaitingTextureReceipt = AtomicLong(-1L)
        private val submitted = AtomicLong()
        private val token = Any()
        private var claimed = false
        private var observedAt = -1L
        private var observedStampNs = -1L
        private val pictureHealth = AvcPictureHealth()
        private val texturePixels = AvcTexturePixels()
        private var lastPixelSample = -1L
        private var pictureReady = false
        private var verifiedScene: VideoScene? = null
        private var blackOutput = false
        private var retriedVideoUpload = false
        private var leased = false
        private var heldSinceNs = 0L
        @Volatile private var installed = false
        @Volatile private var clock: AvcProgrammeClock? = null
        private var cadence = 0L
        lateinit var job: Job

        fun current(): Boolean {
            if (released || session !== this || epoch != app.avcPlaybackEpoch || speed != app.playbackSpeed ||
                !authorized()) return false
            val requested = app.avcArchiveSelection(requireLayout = !installed) ?: return false
            val pending = expansion
            val selectionEpoch = app.avcSelectionEpoch()
            if (pending?.accepted == true && pending.selectionEpoch != selectionEpoch) return false
            if (pending != null && pending.selectionEpoch == selectionEpoch && requested == pending.display.cameras) {
                return requested.indices.all { i ->
                    requested[i].feed.sourceStream == pending.streams[i] && !requested[i].feed.hasLoadedDrmKeys
                }
            }
            if (requested != cameras) return installed &&
                app.avcHandoff.retainedSurface(requested, epoch, speed) != null
            return cameras.all { camera ->
                val i = original.indexOfFirst { it.channel == camera.channel }
                val source = addedLeases[camera.feed] ?: originalStreams.getOrNull(i)
                !camera.feed.hasLoadedDrmKeys && source != null && camera.feed.sourceStream == source
            }
        }

        fun start() {
            job = scope.launch(start = CoroutineStart.LAZY) {
                var missingInitialization = false
                try {
                    val available = withTimeoutOrNull(5000) {
                        while (app.avcHandoff.phase != null) delay(16)
                        true
                    } == true
                    claimed = available && current() && app.avcHandoff.begin(token, channelIds)
                    if (claimed) {
                        try {
                            runPlayback()
                        } catch (_: StalePreflight) {
                            // Rebase one late preflight while the ordinary programme
                            // still owns its video decoder. The fresh metadata can be reused.
                            clock?.close()
                            clock = null
                            if (current()) runPlayback()
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: AvcManifestBootstrap.NoRendition) {
                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                        "AVC_RENDITION_REJECT camera=${failure.camera} offers=${failure.offers} " +
                            "unsupportedRates=${failure.unsupportedRates.joinToString(",")}")
                    report("DECLINED", if (failure.unsupportedRates.isEmpty()) "NO_AVC_RENDITION" else "AVC_MANIFEST_RATE")
                } catch (_: AvcManifestBootstrap.MissingVideoInitialization) {
                    missingInitialization = true
                    report("DECLINED", "NO_MAP")
                } catch (failure: AvcTransportInput.Unsupported) {
                    report("DECLINED", "MPEG_TS_${failure.proof.name}")
                } catch (failure: OutputFault) {
                    report("DECLINED", failure.reason.name)
                } catch (failure: FrameStall) {
                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                        "AVC_FRAME_STALL programmeMs=${failure.programmeMs} pictureUs=${failure.pictureUs} " +
                            "lastLatchedUs=$observedAt lastDroppedUs=${lastDroppedUs.get()} " +
                            "attempt=${System.identityHashCode(token)}")
                    report("DECLINED", "FRAME_STALL")
                } catch (e: Exception) {
                    if (!current()) {
                        report("SUPERSEDED", "PLAYBACK_OWNER_CHANGED")
                        throw CancellationException("AVC selection changed", e)
                    }
                    if (DiagnosticLogs.recording) {
                        val site = e.stackTrace.firstOrNull { it.className.startsWith("app.grandvisor.") }
                        android.util.Log.i("GrandVisorSingleDecoder",
                            "AVC_FAILURE type=${e.javaClass.simpleName} cause=${e.cause?.javaClass?.simpleName} " +
                            "site=${site?.className}.${site?.methodName} line=${site?.lineNumber}")
                    }
                    report("DECLINED", e.javaClass.simpleName)
                } catch (e: LinkageError) {
                    report("DECLINED", e.javaClass.simpleName)
                } finally {
                    retire?.cancel()
                    expansionJob?.cancel()
                    val fallback = cameras.size > 1 && isActive && current() &&
                        (claimed || app.avcHandoff.phase == null) &&
                        programme.playerOrNull?.playbackState != androidx.media3.common.Player.STATE_ENDED
                    commentaryPlaylists.close()
                    val clockTermination = clock?.termination?.name ?: if (clock != null) "OWNER_RETIRED" else "NO_CLOCK"
                    val preservePicture = fallback && leased && (heldSinceNs != 0L || installed && pictureReady)
                    val recoverySerial = programme.planRFirstFrameSerial
                    val recoverySelection = app.avcSelectionEpoch()
                    try {
                        restore(preservePicture)
                        if (preservePicture) withTimeoutOrNull(1_000L) {
                            // The composite codec is already released. Retain
                            // its last latch until direct video renders again.
                            while (session === this@Attempt && !released && epoch == app.avcPlaybackEpoch &&
                                recoverySelection == app.avcSelectionEpoch() &&
                                programme.sourceStream == sources.first() && !programme.hasLoadedDrmKeys &&
                                app.tiles.any { it.audible && it.feed === programme } &&
                                programme.planRFirstFrameSerial == recoverySerial) delay(16)
                        }
                    } finally {
                        if (preservePicture) hidePicture("DIRECT_RESTORE")
                        if (claimed) {
                            report("RETIRED", clockTermination)
                            app.avcHandoff.finish(token)
                        }
                        if (fallback && current()) {
                            report("FALLBACK", rejection)
                            app.declineAvc(cameras, missingInitialization, rejection)
                        }
                    }
                }
            }
            job.invokeOnCompletion {
                output.release()
                texturePixels.close()
            }
            job.start()
        }

        fun stop() {
            job.cancel()
            clock?.close()
            wakeLookahead()
            // The worker owns decoder retirement. Its finally block restores
            // the programme after the codec is released, even on detach.
        }

        fun observed() {
            if (!job.isActive) return
            val stamp = texture.timestamp
            if (stamp <= observedStampNs) return
            val receipt = surfaceFrames.lookup(stamp) ?: run {
                // TextureView may latch while eglSwapBuffers is returning.
                // Recheck after publishing the wait so either order works.
                awaitingTextureReceipt.set(stamp)
                surfaceFrames.lookup(stamp)?.also { awaitingTextureReceipt.compareAndSet(stamp, -1L) }
            } ?: return
            observedStampNs = stamp
            val time = receipt.programmeUs
            val expectedScene = expansion?.takeIf { it.accepted && it.selectionEpoch == app.avcSelectionEpoch() }
                ?.display?.scene ?: displayState?.scene
            receipt.pixels?.takeIf {
                it.id != lastPixelSample && !blackOutput && it.scene === expectedScene && current()
            }?.let { sample ->
                // TextureView copies the consumer image, including the path omitted
                // by a successful EGL swap. A stalled/retired view cannot certify it.
                lastPixelSample = sample.id
                val copyStartedNs = System.nanoTime()
                val output = try {
                    texturePixels.read(this@AvcOutputView, sample.grid)
                } catch (failure: IllegalStateException) {
                    null
                }
                if (output != null && texture.timestamp == stamp) {
                    val result = pictureHealth.observe(sample.decoded, output, System.nanoTime() / 1_000_000)
                    if (DiagnosticLogs.recording && (pictureReady != (result == AvcPictureHealth.Verdict.READY) ||
                            result == AvcPictureHealth.Verdict.BLACK)) {
                        android.util.Log.i("GrandVisorSingleDecoder", "AVC_PICTURE attempt=${System.identityHashCode(token)} " +
                            "programmeUs=$time decodedTiles=${sample.decoded} consumerTiles=$output verdict=$result " +
                            "copyUs=${(System.nanoTime() - copyStartedNs) / 1000}")
                    }
                    pictureReady = result == AvcPictureHealth.Verdict.READY
                    blackOutput = result == AvcPictureHealth.Verdict.BLACK
                    if (pictureReady) retriedVideoUpload = false
                    else if (!blackOutput && !retriedVideoUpload && sample.decoded and output.inv() != 0) {
                        // Rebind the viewport and upload fresh planes once on this same decoder.
                        // An empty result after that must still go through normal recovery.
                        retriedVideoUpload = true
                        viewportRevision.incrementAndGet()
                    }
                    if (pictureReady && current()) {
                        val request = expansion?.takeIf { it.accepted && it.display.scene === sample.scene }
                        if (request != null) presentExpansion(request)
                        val drawn = displayState?.takeIf { it.scene === sample.scene }
                        if (drawn != null && drawn.ids == channelIds) {
                            if (verifiedScene !== drawn.scene) {
                                app.avcHandoff.presented(token, drawn.scene,
                                    drawn.cameras.map { it.feed.sourceStream.profileLabel })
                                verifiedScene = drawn.scene
                            }
                            if (request != null) app.avcHandoff.swapped(token,
                                drawn.cameras.map { it.feed.sourceStream.profileLabel }, sample.sizes)
                        }
                    }
                }
            }
            if (installed) {
                val now = System.nanoTime()
                observedAt = time
                app.avcHandoff.updated(token, stamp, time, now, cadence)
                val proof = visibleSwaps?.proof
                if (pictureReady && !recordedMotion && proof != null && app.avcHandoff.phase == AvcHandoffEvidence.Phase.SINGLE_ACTIVE &&
                    app.avcHandoff.moving(channelIds, Long.MIN_VALUE, now) &&
                    current() && sourceLabels.size == cameras.size && app.planRScenarioLayoutReady) {
                    recordedMotion = app.recordAvcMotion(cameras.first().tile.contentId, sourceLabels, proof, programme)
                }
                return
            }
            if (!current()) return
            if (time < 0 || time <= observedAt) return
            val position = programme.player.currentPosition * 1000
            val moving = observedAt >= 0 && time - observedAt <= 3 * cadence
            observedAt = time
            if (!moving || position - time !in 0..minOf(3 * cadence, 100_000L) || !programme.player.isPlaying) return
            if (!pictureReady || verifiedScene !== expectedScene || blackOutput || !leased ||
                !app.avcCodecs.singleRunning() || app.observedActiveVideoDecoders != 1) return
            installed = true
            alpha = 1f
            clearHeldFrame("MOTION")
            report("HANDOFF")
        }

        private fun clearHeldFrame(reason: String) {
            if (heldSinceNs == 0L) return
            if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "AVC_HANDOFF_HOLD attempt=${System.identityHashCode(token)} outcome=$reason " +
                    "heldMs=${(System.nanoTime() - heldSinceNs) / 1_000_000L}")
            heldSinceNs = 0L
            holdFrame(null, null)
        }

        private fun hidePicture(reason: String) {
            clearHeldFrame(reason)
            if (session === this || session == null) alpha = if (released) 0f else 1f / 255f
        }

        private fun restore(preservePicture: Boolean) {
            if (claimed) app.avcHandoff.move(token, AvcHandoffEvidence.Phase.RETIRING)
            clock?.close()
            clock = null
            if (!preservePicture) hidePicture("RESTORE")
            if (!leased) return
            leased = false
            installed = false
            val currentPosition = programme.playerOrNull?.takeUnless { it.isReleased }?.currentPosition ?: app.positionMs
            val position = app.avcRetirementPosition(programme, currentPosition)
            try {
                app.installDetachedAvcStandby(programme, position)
            } catch (e: Exception) {
                report("STANDBY_RESTORE_FAILED", e.javaClass.simpleName)
            }
            val rolledBackStandby = app.rollbackDetachedAvcStandby(programme)
            val retiredDetachedProgramme = !rolledBackStandby && app.releaseDetachedAvcProgramme(programme)
            val selectedProgramme = app.tiles.firstOrNull { it.audible }?.feed
            (cameras.map { it.feed } + original.map { it.feed } + addedLeases.keys).distinct().forEach { feed ->
                if (retiredDetachedProgramme && feed === programme) return@forEach
                try {
                    feed.returnAvcVideo(this, position, app.playing,
                        enableProgrammeVideo = selectedProgramme == null || selectedProgramme === feed)
                } catch (e: Exception) {
                    report("RESTORE_FAILED", e.javaClass.simpleName)
                }
            }
            app.applyVideoBudget()
            if (retiredDetachedProgramme || rolledBackStandby) app.resumeAvcSurvivorAfterDetach()
        }

        private var rejection = "PLAYBACK_ENDED_BEFORE_HANDOFF"

        private fun report(state: String, reason: String = "NONE") {
            if (state == "DECLINED") rejection = reason
            android.util.Log.i("GrandVisorSingleDecoder",
                "AVC_OWNER state=$state feeds=${cameras.size} reason=$reason submitted=${submitted.get()} late=${late.get()} ${app.avcCodecs.report(codecGeneration)} ${app.avcHandoff.motionReport()}" +
                    " content=${cameras.first().tile.contentId} channels=${cameras.joinToString(",") { it.channel.toString() }} " +
                    "attempt=${System.identityHashCode(token)} elapsedNs=${System.nanoTime()}")
        }

        private suspend fun runPlayback() {
            maximumGroupFrames = 0
            val player = programme.player
            val initial = requireNotNull(displayState).qualities
            val ids = cameras.map { it.channel }
            val labels = sources.map { it.profileLabel }
            val network = networkAtStart
            if (!network.known) return report("DECLINED", "NO_NETWORK_OWNER")
            val reader = app.avcArchiveReader()
            val parent = currentCoroutineContext()
            val finiteReuse = app.avcMetadataScope()
            val networkScope = { DefaultNetworkEpoch.snapshot().takeIf { it == network } }
            val cacheMayExpand = AtomicBoolean(app.avcArchiveMayExpandCache)
            fun fragmentBudget(): Long {
                if (!PlanRProduction.reuse || networkScope() == null) return 0L
                val memory = runCatching { NativeStitchingDeviceBudget.sample(context) }.getOrNull() ?: return 0L
                if (memory.lowRam || memory.lowMemory || NativeStitchingDeviceBudget.observePressure(memory)) return 0L
                val count = displayState?.ids?.size ?: ids.size
                return finiteReuse.sourceBudget(memory.available - memory.threshold, memory.jvmHeadroom,
                    cacheMayExpand.get(), count >= 5)
            }
            val switchTiming = app.avcSwitchTiming(cameras.first().tile.contentId)
            val requests = sources.mapIndexed { i, source ->
                val tile = cameras[i].tile
                AvcManifestBootstrap.Source(ids[i], source.url, initial[i], tile.w.toInt(), tile.h.toInt())
            }
            val candidates = withContext(Dispatchers.IO) {
                AvcManifestBootstrap.load(requests, reader, switchTiming, finiteReuse, networkScope,
                    allowTransportStream = true) {
                    parent.isActive && DefaultNetworkEpoch.snapshot() == network
                }
            }
            // A compatibility survivor can still be rendering here. Check
            // every role before mutating even the first player.
            fun readyToClaim() = current() && cameras.indices.all {
                cameras[it].feed.canClaimDirectAvc(programme = it == 0)
            }
            var waitedMs = 0L
            while (current() && !readyToClaim() && waitedMs < 15_000L) {
                delay(50)
                if (player.playWhenReady) waitedMs += 50
            }
            if (!readyToClaim()) return report("DECLINED", "NO_PROGRAMME")
            val manifest = player.currentManifest as? HlsManifest
                ?: return report("DECLINED", "NO_HLS_PLAYLIST")
            val playing = manifest.mediaPlaylist
            val decodedSize = player.videoFormat?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width to it.height }
            val predicted = candidates.first().playlist
            val binding = withContext(Dispatchers.Default) {
                AvcManifestBootstrap.bindProgramme(candidates, playing, requests.first(), manifest.multivariantPlaylist, decodedSize) {
                    parent.isActive && DefaultNetworkEpoch.snapshot() == network
                }
            }
            if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                "AVC_PROGRAMME_CLOCK result=${binding.reason} dateTime=${playing.hasProgramDateTime} " +
                    "ended=${playing.hasEndTag} sameVariant=${playing.baseUri == predicted.baseUri} " +
                    "startDeltaUs=${playing.startTimeUs - predicted.startTimeUs} " +
                    "durationDeltaUs=${playing.durationUs - predicted.durationUs}")
            val manifests = binding.lanes ?: return report("DECLINED", "PROGRAMME_CLOCK_${binding.reason}")
            val first = manifests.first().playlist
            programmePlaylist = first
            val start = player.currentPosition * 1000
            val playlists = manifests.map { it.playlist }
            val currentWindow = AvcArchiveWindow.locate(playlists, start, allowTransportStream = true)
            val window = if (currentWindow.status == AvcArchiveWindow.Status.MISALIGNED) {
                val bufferedMs = player.bufferedPosition
                if (bufferedMs in 0L..Long.MAX_VALUE / 1000L)
                    AvcArchiveWindow.nextCommonTransportWindow(playlists, start, bufferedMs * 1000L) ?: currentWindow
                else currentWindow
            } else currentWindow
            val staggeredTransport = (manifests.any { it.cadenceUs != 20_000L && it.cadenceUs != 40_000L } ||
                manifests.map { it.cadenceUs }.distinct().size > 1 || binding.reason == "PRIMARY_CLOCK" || window.status == AvcArchiveWindow.Status.MISALIGNED ||
                window.status == AvcArchiveWindow.Status.OUTSIDE) &&
                playlists.all(AvcManifestBootstrap::usesTransportStream)
            if (window.status != AvcArchiveWindow.Status.ALIGNED && !staggeredTransport)
                return report("DECLINED", window.summary())
            val groupsStartUs = maxOf(start, window.startUs)
            if (staggeredTransport) report("PREFLIGHT", "MPEG_TS_STAGGERED")
            else if (window.transportStream)
                report("PREFLIGHT", if (window.startUs > start) "MPEG_TS_NEXT_COMMON_WINDOW" else "MPEG_TS")
            val outputWidth = width
            val outputHeight = height
            val end = minOf(playing.durationUs, playlists.minOf {
                Math.subtractExact(Math.addExact(it.startTimeUs, it.durationUs), playing.startTimeUs)
            })
            val pickerFence = AvcHlsSegments.PickerFence()
            val demandClock = AtomicReference<AvcPlaybackAdmission.ClockSample?>(null)
            coroutineScope {
                val language = app.settings.commentary
                val offers = AtomicReference<Map<Int, android.net.Uri>>(emptyMap())
                val discoverCommentary = launch(Dispatchers.IO) {
                    val discovery = currentCoroutineContext()
                    val verified = withTimeoutOrNull(PickerWarmSelectionPolicy.PICKER_BUDGET_MS) {
                        AvcManifestBootstrap.programmeOffers(ids, manifests, language, reader, finiteReuse, networkScope,
                            commentaryPlaylists) {
                            discovery.isActive && parent.isActive
                        }
                    }.orEmpty()
                    offers.set(verified.filter { (id, uri) ->
                        id != ids.first() && uri != verified[ids.first()]
                    })
                }
                val watch = launch {
                    var confirmed = false
                    var baseline = player.currentPosition
                    var cachePosition = -1L
                    try {
                        while (isActive) {
                            delay(AvcPlaybackAdmission.CLOCK_SAMPLE_MS)
                            if (!current()) {
                                report("SUPERSEDED", "PLAYBACK_OWNER_CHANGED")
                                parent.cancel(CancellationException("AVC playback owner changed"))
                                return@launch
                            }
                            check(clock?.valid != false)
                            cacheMayExpand.set(app.avcArchiveMayExpandCache)
                            if (!player.isPlaying) {
                                demandClock.set(null)
                                continue
                            }
                            val now = player.currentPosition
                            val validPosition = now in 0L..(Long.MAX_VALUE / 1_000L)
                            if (validPosition) clock?.observePlayingPosition(now * 1_000L)
                            demandClock.set(if (validPosition && installed && !programme.recoveringProgramme)
                                AvcPlaybackAdmission.ClockSample(now * 1_000L,
                                    player.totalBufferedDuration, System.nanoTime()) else null)
                            if (validPosition && now != cachePosition) {
                                finiteReuse.playbackPosition(now * 1_000L)
                                cachePosition = now
                            }
                            val time = last.get()
                            if (blackOutput) throw OutputFault(AvcOutputFailure.BLACK_PICTURE)
                            if (!installed) {
                                if (!leased) baseline = now
                                else if (now - baseline >= HANDOFF_TIMEOUT_MS)
                                    throw OutputFault(AvcOutputFailure.NO_VERIFIED_PICTURE)
                                continue
                            }
                            if (time < 0 || now - time / 1000 > 250) throw FrameStall(now, time)
                            if (observedAt < 0 || now - observedAt / 1000 > MAX_LATCH_LAG_MS)
                                throw OutputFault(AvcOutputFailure.OUTPUT_NOT_LATCHING)
                            val requested = app.avcArchiveSelection(requireLayout = false).orEmpty()
                            if (app.avcCodecs.singleRunning() && app.observedActiveVideoDecoders == 1 &&
                                cameras.all { camera ->
                                    camera !in requested || camera.feed.avcVideoRetired(this@Attempt, camera.feed === programme)
                                }) {
                                if (!confirmed) {
                                    check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.SINGLE_ACTIVE))
                                    app.avcHandoff.bind(token, cameras, epoch, speed, cadence,
                                        expansionBudget?.maxCameras ?: cameras.size,
                                        canReplace = expansionBudget?.canReplace == true)
                                    app.avcHandoff.bindPickerFence(token, codecGeneration, network, first, pickerFence)
                                    app.avcHandoff.bindCpuCounters(token, cpuCounters)
                                    if (programme.hasAttachedAvcCommentary)
                                        app.avcHandoff.bindCommentary(token, this@Attempt, cameras) {
                                            job.isActive && authorized() && expansion == null &&
                                                DefaultNetworkEpoch.snapshot() == networkAtStart
                                        }
                                    app.confirmAvcProgramme(cameras.first().tile.contentId, programme)
                                    app.avcHandoff.observeDrops(token, late)
                                    visibleSwaps = AvcSwapPair(cameras.map { it.tile.id })
                                    report("SINGLE_ACTIVE")
                                }
                                confirmed = true
                                baseline = now
                            } else check(!confirmed && now - baseline < 5000)
                        }
                    } catch (failure: IllegalStateException) {
                        clock?.close()
                        throw failure
                    }
                }
                suspend fun takeProgramme(firstRowUs: Long, firstWindowEndUs: Long, period: Long,
                                          lanes: List<AvcRenditions>, limits: List<AvcRenditions.Size>,
                                          reserved: AvcPlaybackAdmission.ExpansionBudget,
                                          active: () -> Boolean,
                                          minimumLeadUs: Long = 0L, preRollUs: Long = 0L): AvcProgrammeClock = withContext(Dispatchers.Main.immediate) {
                    val releaseAtUs = firstRowUs - preRollUs
                    if (releaseAtUs > start) {
                        val waitMs = ((releaseAtUs - start) / (speed * 1000.0)).toLong()
                        val reached = withTimeoutOrNull(waitMs.coerceIn(1_000L, 5_000L) +
                            AvcPlaybackAdmission.CLOCK_SAMPLE_MS) {
                            while (current() && active() && (!player.playWhenReady ||
                                    player.currentPosition * 1000L < releaseAtUs))
                                delay(AvcPlaybackAdmission.CLOCK_SAMPLE_MS)
                            current() && active()
                        }
                        if (reached != true) throw StalePreflight()
                    } else {
                        while (current() && active() && !player.playWhenReady)
                            delay(AvcPlaybackAdmission.CLOCK_SAMPLE_MS)
                    }
                    check(active() && readyToClaim())
                    // An adaptive track change while the probe ran can invalidate the
                    // time mapping. Re-probe before releasing a single incumbent decoder.
                    val currentMedia = (player.currentManifest as? HlsManifest)?.mediaPlaylist
                    if (currentMedia == null || !currentMedia.hasProgramDateTime || !currentMedia.hasEndTag ||
                        currentMedia.startTimeUs != playing.startTimeUs || currentMedia.durationUs != playing.durationUs) {
                        report("PREFLIGHT_STALE", "PROGRAMME_CLOCK_CHANGED")
                        throw StalePreflight()
                    }
                    val remainingUs = firstWindowEndUs - player.currentPosition * 1000L
                    if (remainingUs <= 0L || remainingUs < minimumLeadUs) {
                        report("PREFLIGHT_STALE", "PROGRAMME_ADVANCED_PAST_WINDOW")
                        throw StalePreflight()
                    }
                    val programmeWindow = displayState?.scene?.windows?.firstOrNull { it.source == 0 }
                    val held = if (programmeWindow != null)
                        withTimeoutOrNull(250L) { programme.copyAvcHandoffFrame() } else null
                    if (!current() || !active() || !readyToClaim() ||
                        firstWindowEndUs - player.currentPosition * 1000L <= minimumLeadUs) {
                        held?.recycle()
                        throw StalePreflight()
                    }
                    if (preRollUs > minimumLeadUs && held == null) {
                        report("PREFLIGHT_STALE", "NO_INCUMBENT_FRAME")
                        throw StalePreflight()
                    }
                    if (held != null) {
                        holdFrame(held, programmeWindow)
                        heldSinceNs = System.nanoTime()
                    }
                    check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.OVERLAP))
                    // HWUI can skip a fully transparent warm surface.
                    alpha = 1f / 255f
                    app.avcHandoff.offers(token, labels, lanes.map { lane ->
                        lane.sizes().map { it.width to it.height }.distinct()
                    }, lanes.zip(limits).map { (lane, limit) -> lane.sizes().filter { it.fits(limit) }.maxOf { it.height } })
                    cadence = period
                    expansionBudget = reserved
                    originalLimits = ids.zip(limits).toMap()
                    laneLimits = originalLimits
                    check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.HANDOFF))
                    leased = true
                    cameras.forEachIndexed { i, camera -> camera.feed.takeDirectAvcVideo(this@Attempt, i == 0) }
                    suspend fun awaitProgramme(): Boolean = withTimeoutOrNull(3000L) {
                        while (app.observedActiveVideoDecoders != 0 || cameras.indices.any {
                                !cameras[it].feed.avcVideoRetired(this@Attempt, it == 0)
                            }) {
                            if (!current() || !active()) throw CancellationException("AVC release superseded")
                            delay(16)
                        }
                        true
                    } == true
                    check(awaitProgramme())
                    discoverCommentary.cancel()
                    val choices = offers.get()
                    if (choices.isNotEmpty() && app.settings.commentary == language) {
                        val position = player.currentPosition
                        val origin = programme.windowStartMs()
                        val length = player.duration
                        if (origin != null && length > 0 &&
                            programme.installAvcCommentary(this@Attempt, choices, commentaryPlaylists,
                                position, player.playWhenReady)) {
                            val available = withTimeoutOrNull(PickerWarmSelectionPolicy.PICKER_BUDGET_MS) {
                                while (current() && active() && player.playerError == null) {
                                    if (player.isPlaying && programme.windowStartMs() == origin &&
                                        player.duration == length && player.currentPosition >= position &&
                                        programme.isAttachedAvcCommentarySelected(this@Attempt, null) &&
                                        programme.supportedAvcCommentaryCameras(this@Attempt).isNotEmpty()) return@withTimeoutOrNull true
                                    delay(16)
                                }
                                false
                            } == true
                            if (!available) {
                                check(current() && active())
                                val resumeAt = if (programme.windowStartMs() == origin && player.duration == length)
                                    player.currentPosition.coerceIn(position, length) else position
                                check(programme.restoreAvcCommentary(this@Attempt, resumeAt, player.playWhenReady))
                                check(awaitProgramme())
                            }
                            report(if (available) "COMMENTARY_ATTACHED" else "COMMENTARY_ROLLED_BACK")
                        }
                    }
                    // Audio may resume on the next group while the loader
                    // publishes READY. The clock drops already elapsed rows.
                    check(current() && active() && player.currentPosition * 1000L < end)
                    AvcProgrammeClock(player).also { clock = it }
                }

                fun render(groups: Sequence<List<AvcArchiveSamples.Lane>>,
                           audio: AvcProgrammeClock, reserved: AvcPlaybackAdmission.ExpansionBudget,
                           active: () -> Boolean, codec: String, limits: List<AvcRenditions.Size>,
                           firstInput: AvcSequenceDecoder.PrimedInput? = null,
                           phased: AvcSceneSink.PhasedInput? = null) {
                    AvcSceneSink.play(groups, ids, output, { requireNotNull(displayState).scene },
                        audio, reserved.cost.width, reserved.cost.height, reserved.cost.pictures,
                        active, { time ->
                            lastDroppedUs.accumulateAndGet(time) { previous, dropped -> maxOf(previous, dropped) }
                            late.incrementAndGet()
                        }, codec,
                        limits.map { it.width to it.height }, owners = app.avcCodecs,
                        swapped = { model, time, ns ->
                            visibleSwaps?.submitted(model, time, ns)
                            lastSwapNs = ns
                        },
                        projection = {
                            val display = requireNotNull(displayState)
                            display.projection
                        },
                        onProjectedSize = { time, selectedIds, sizes ->
                            scope.launch {
                                if (selectedIds == channelIds) {
                                    val selectedLabels = cameras.map { it.feed.sourceStream.profileLabel }
                                    app.avcHandoff.swapped(token, selectedLabels, sizes)
                                }
                            }
                            if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                "AVC_SWAP positionUs=$time heights=${sizes.joinToString(",") { it.second.toString() }}")
                        }, codecRate = reserved.cost.codecRate, maxCameras = reserved.maxCameras, primed = firstInput,
                        allowProgrammeDrop = ::permitsProgrammeDrop,
                        onCodecGeneration = { codecGeneration = it },
                        cpu = cpuCounters, phased = phased, checkPixels = true,
                        viewportRevision = viewportRevision::get, presentedStamp = { stamp, time, pixels ->
                            surfaceFrames.commit(stamp, time, pixels)
                            if (awaitingTextureReceipt.compareAndSet(stamp, -1L))
                                post { if (session === this@Attempt && !released) observed() }
                        },
                        rowProjection = { _, rowIds ->
                            val request = expansion
                            val oldDisplay = requireNotNull(displayState)
                            when {
                                request?.accepted == true && app.avcPlaybackEpoch == epoch &&
                                    request.selectionEpoch == app.avcSelectionEpoch() &&
                                    rowIds == request.display.ids -> request.display.projection
                                oldDisplay.ids.all { it in rowIds } -> oldDisplay.projection
                                else -> null
                            }
                        }) {
                        submitted.incrementAndGet()
                        last.set(it)
                    }
                }

                var primed: AvcSequenceDecoder.PrimedInput? = null
                try {
                    withContext(Dispatchers.IO) {
                        val worker = currentCoroutineContext()
                        val active = { worker.isActive && clock?.valid != false && output.isValid &&
                            DefaultNetworkEpoch.snapshot() == network }
                        if (staggeredTransport) {
                            val sizes = manifests.map { it.size }
                            val rates = sizes.map { it.rate }
                            val targetUs = playlists.maxOf { it.targetDurationUs }
                            val input = AvcPlaybackAdmission.inputAllowance(rates, targetUs, embeddedInit = true)
                            val stagingBytes = AvcArchiveSamples.stagingBytes(2).toLong()
                            val headroom = requireNotNull(NativeStitchingDeviceBudget.sample(context))
                            val sourceBudget = AvcPlaybackAdmission.phasedInputBudget(input, stagingBytes, headroom)
                            if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                "AVC_PHASE_INPUT feeds=${ids.size} fullBytes=${input * 3} admittedBytes=${sourceBudget ?: 0} " +
                                    "stagingBytes=$stagingBytes jvmHeadroom=${headroom.jvmHeadroom}")
                            if (sourceBudget == null) {
                                report("DECLINED", "TS_INPUT_BUDGET")
                                return@withContext
                            }
                            val choices = manifests.mapIndexed { i, m ->
                                AvcHlsSegments.Choice(ids[i], m.playlist, m.size.width to m.size.height)
                            }
                            val phaseActive = { active() && authorized() }
                            val transport = AvcPhasedTransport(reader, choices, ids.first(), sourceBudget, networkScope,
                                phaseActive, ownsProgrammeVideo = { installed }, programmeOriginUs = playing.startTimeUs,
                                attemptId = System.identityHashCode(token))
                            val probeOwner = Any()
                            val probeKind = MediaMemoryAccounting.Kind.AVC_DIRECT
                            val timeoutMs = ((targetUs / (1000.0 * speed)).toLong() * 3)
                                .coerceIn(1_000L, ArchiveFetchDeadline.GROUP_TIMEOUT_MS)
                            data class PreparedPhase(
                                val window: AvcPhasedTransport.Window,
                                val plan: AvcPhasedRows.Plan,
                                val groups: List<AvcSequenceDecoder.PackedGroup>,
                            )
                            AvcPhasedLookahead<List<PreparedPhase>>(timeoutMs, transport::invalidate) {
                                try { transport.close() } finally {
                                    MediaMemoryAccounting.process.record(probeOwner, probeKind, 0L)
                                }
                            }.use { lookahead ->
                                val minimumLeadUs = ArchiveCameraChange.queueLeadUs(speed)
                                // Keep the original programme running during I/O. Reuse loaded
                                // parents when preflight crosses a boundary, instead of opening
                                // every stream again from a stale position.
                                val runwayUs = minimumLeadUs + (AvcPlaybackAdmission.CLOCK_SAMPLE_MS *
                                    speed * 1000).toLong() + 40_000L
                                // Work backwards from the first visible row. The programme
                                // clock keeps advancing during codec startup and IDR decoding.
                                val horizon = minOf(end, start + 3 * targetUs)
                                // Reuse the HEVC handoff's clock, probe estimate and backpressure.
                                // A probe only selects a parent. Actual PTS and the live position
                                // still decide whether it is safe to retire the existing player.
                                suspend fun startupClock() = withContext(Dispatchers.Main.immediate) {
                                    check(current() && phaseActive())
                                    ArchiveStartupClock(player.currentPosition.coerceAtLeast(0L), speed,
                                        player.isPlaying, upcomingCameraChange = true,
                                        programmeBufferMs = player.totalBufferedDuration)
                                }
                                val initialClock = startupClock()
                                val probeUs = if (initialClock.advancing)
                                    (ArchiveCameraChange.probeRunwayMs(ids.size, initialClock) * speed * 1000.0).toLong()
                                else 0L
                                var cursorUs = maxOf(start, initialClock.positionMs * 1000L) + minOf(targetUs, probeUs)
                                var preRollUs = minimumLeadUs
                                val initialWindow: AvcPhasedTransport.Window
                                while (true) {
                                    val candidate = AvcArchiveWindow.phasedStart(playlists, cursorUs, horizon, runwayUs, playing.startTimeUs)
                                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                        "AVC_PHASE_CUT attempt=${System.identityHashCode(token)} cursorUs=$cursorUs " +
                                            "candidateUs=$candidate endUs=$end horizonUs=$horizon runwayUs=$runwayUs " +
                                            "minimumLeadUs=$minimumLeadUs speed=$speed")
                                    if (candidate == null) {
                                        report("DECLINED", "NO_TRANSPORT_RUNWAY")
                                        return@withContext
                                    }
                                    val clockNow = startupClock()
                                    val workers = ArchiveCameraChange.cameraReadLimit(minOf(ids.size, 4), clockNow,
                                        0, MediaOriginRecovery.programmeReads.get(), ids.size)
                                    transport.preload(candidate, workers)
                                    val loaded = transport.prepare(candidate, end)
                                    val atUs = withContext(Dispatchers.Main.immediate) {
                                        check(current() && phaseActive())
                                        player.currentPosition * 1000L
                                    }
                                    val availableUs = loaded.nextProgrammeUs - maxOf(loaded.startUs, atUs)
                                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                        "AVC_PHASE_READY attempt=${System.identityHashCode(token)} atUs=$atUs " +
                                            "startUs=${loaded.startUs} nextUs=${loaded.nextProgrammeUs} remainingUs=$availableUs " +
                                            "workers=$workers newGroups=${loaded.newGroupCount} carryBytes=${loaded.carryBytes} " +
                                            "pictures=${loaded.lanes.joinToString(",") { it.size.toString() }}")
                                    preRollUs = AvcPlaybackAdmission.phaseLeadUs(loaded.lanes.map { it.size },
                                        loaded.periodsUs, speed, minimumLeadUs)
                                    if (availableUs >= minimumLeadUs && loaded.startUs - atUs >= preRollUs - minimumLeadUs &&
                                        loaded.nextProgrammeUs - atUs >= preRollUs) {
                                        initialWindow = loaded
                                        break
                                    }
                                    cursorUs = maxOf(atUs + preRollUs + minimumLeadUs, loaded.nextProgrammeUs)
                                    transport.abandonPrepared(loaded)
                                }
                                val period = initialWindow.periodsUs.first()
                                require(initialWindow.periodsUs.all(AvcCadence::valid))
                                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                    "AVC_PHASE_START periodsUs=${initialWindow.periodsUs.joinToString(",")} preRollUs=$preRollUs")
                                val initialPlan = requireNotNull(AvcPhasedRows.plan(0, initialWindow.programmePts,
                                    initialWindow.lanes, Long.MAX_VALUE))
                                // Price all lanes at the fastest admitted cadence. Two
                                // adjacent windows can coexist during codec output reorder.
                                val fastestUs = initialWindow.periodsUs.min()
                                val nominalRows = ((targetUs + fastestUs - 1) / fastestUs).coerceIn(2L, 100L).toInt()
                                val spans = sizes.map {
                                    AvcSampleWindow.Span(0, fastestUs * nominalRows, nominalRows,
                                        it.width, it.height, fastestUs, false)
                                }
                                val base = requireNotNull(AvcPlaybackAdmission.cost(spans, targetUs, rates,
                                    outputWidth, outputHeight, speed, usesTransportStream = true))
                                val rowBytes = sizes.sumOf { it.width.toLong() * it.height * 3 / 2 }
                                val refillRows = ((minimumLeadUs + fastestUs - 1) / fastestUs)
                                    .coerceIn(2L, nominalRows.toLong())
                                // Account one full ready phase plus carry and a short refill lead.
                                // A second complete phase need not be resident while rows drain.
                                val pictures = maxOf(base.pictures, initialPlan.detachedBytes) +
                                    initialWindow.carryBytes + rowBytes * refillRows
                                val packedLimit = sourceBudget / 2
                                val extraHeap = (sourceBudget + 2 * packedLimit + stagingBytes - base.heap)
                                    .coerceAtLeast(0L)
                                val cost = base.copy(pictures = pictures, heap = base.heap + extraHeap,
                                    total = base.total + extraHeap + pictures - base.pictures)
                                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                    "AVC_PHASE_COST feeds=${ids.size} inputBytes=$sourceBudget heapBytes=${cost.heap} " +
                                        "pictureBytes=$pictures totalBytes=${cost.total} codecRate=${cost.codecRate}")
                                if (!AvcPlaybackAdmission.fits(cost, headroom)) {
                                    report("DECLINED", "TS_PICTURE_BUDGET")
                                    return@withContext
                                }
                                val codec = AvcPlaybackAdmission.hardwareSelection()(cost)
                                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                    "AVC_PHASE_CODEC attempt=${System.identityHashCode(token)} name=$codec " +
                                        "width=${cost.width} height=${cost.height} fps=${cost.fps} rate=${cost.codecRate} " +
                                        "rows=${initialPlan.rows.size} detachedBytes=${initialPlan.detachedBytes}")
                                if (codec == null) {
                                    report("DECLINED", "TS_CODEC_CAPACITY")
                                    return@withContext
                                }
                                val lanes = manifests.mapIndexed { i, m ->
                                    AvcRenditions(ids[i], m.master, m.playlist, m.size, initial[i], initialWindow.periodsUs[i], finiteReuse, networkScope)
                                }
                                val probe = java.nio.ByteBuffer.allocateDirect(stagingBytes.toInt())
                                MediaMemoryAccounting.process.record(probeOwner, probeKind, stagingBytes)
                                fun stage(window: AvcPhasedTransport.Window, plan: AvcPhasedRows.Plan): PreparedPhase {
                                    val began = System.nanoTime()
                                    var bytes = 0L
                                    val groups = transport.groups(window, requireSeparateProbe = false).map { group ->
                                        val format = group.lane.source.getTrackFormat(group.lane.track)
                                        val limit = sizes[ids.indexOf(group.lane.camera)]
                                        require(format.getInteger(android.media.MediaFormat.KEY_WIDTH) <= limit.width &&
                                            format.getInteger(android.media.MediaFormat.KEY_HEIGHT) <= limit.height &&
                                            group.lane.hasLimitedBt709(format))
                                        AvcSequenceDecoder.packIndependent(group, probe, cost.width, cost.height,
                                            cost.pictures, packedLimit - bytes, phaseActive, cpuCounters).also {
                                            bytes += it.bytes
                                        }
                                    }.toList()
                                    transport.finish(window)
                                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                        "AVC_PHASE_PACKED attempt=${System.identityHashCode(token)} startUs=${window.startUs} " +
                                            "nextUs=${window.nextProgrammeUs} groups=${groups.size} bytes=$bytes " +
                                            "rowBytes=${plan.detachedBytes} carryBytes=${window.carryBytes} " +
                                            "prepareUs=${(System.nanoTime() - began) / 1000}")
                                    return PreparedPhase(window, plan, groups)
                                }
                                var firstPhase: PreparedPhase? = stage(initialWindow, initialPlan)
                                fun prepareNext(startUs: Long): List<PreparedPhase> {
                                    val ready = ArrayList<PreparedPhase>()
                                    var cursor = startUs
                                    while (cursor < end) {
                                        val next = try {
                                            transport.prepare(cursor, end)
                                        } catch (_: AvcPhasedTransport.TerminalWindow) {
                                            report("PHASE_TAIL", "NO_SUCCESSOR_ANCHOR")
                                            break
                                        }
                                        val plan = requireNotNull(AvcPhasedRows.plan(0, next.programmePts,
                                            next.lanes, cost.pictures))
                                        ready.add(stage(next, plan))
                                        if (next.newGroupCount > 0) break
                                        cursor = next.nextProgrammeUs
                                    }
                                    return ready
                                }
                                maximumGroupFrames = nominalRows
                                // Start one successor before the video lease changes. It shares the
                                // bounded source window and yields to programme network demand.
                                fun prefetch(window: AvcPhasedTransport.Window) {
                                    val successor = window.nextProgrammeUs
                                    if (successor < end)
                                        lookahead.schedule(successor) { prepareNext(successor) }
                                }
                                prefetch(initialWindow)
                                val reserved = AvcPlaybackAdmission.ExpansionBudget(cost, ids.size, 0)
                                val audio = takeProgramme(initialWindow.startUs, initialWindow.nextProgrammeUs, period,
                                    lanes, sizes, reserved, phaseActive, minimumLeadUs, preRollUs)
                                val windows = sequence {
                                    val ready = ArrayDeque<PreparedPhase>()
                                    ready.addLast(requireNotNull(firstPhase))
                                    firstPhase = null
                                    while (phaseActive() && ready.isNotEmpty()) {
                                        val phase = ready.removeFirst()
                                        val window = phase.window
                                        check(window.periodsUs.indices.all { i ->
                                            AvcCadence.matches(initialWindow.periodsUs[i], window.periodsUs[i])
                                        })
                                        yield(AvcSequenceDecoder.PhasedWindow(phase.plan, window.lanes.flatten(),
                                            window.carry, window.nextProgrammeUs, phase.groups))
                                        if (ready.isEmpty() && window.newGroupCount > 0 && window.nextProgrammeUs < end) {
                                            ready.addAll(lookahead.take(window.nextProgrammeUs, phaseActive))
                                            ready.lastOrNull()?.window?.takeIf { it.newGroupCount > 0 }?.let(::prefetch)
                                        }
                                    }
                                }
                                phasedTransportActive = true
                                try {
                                    render(emptySequence(), audio, reserved, phaseActive, codec, sizes,
                                        phased = AvcSceneSink.PhasedInput(windows, period, lookahead::ready))
                                } finally {
                                    phasedTransportActive = false
                                }
                            }
                            return@withContext
                        }
                        val duration = window.endUs - window.startUs
                        val allowance = AvcPlaybackAdmission.inputAllowance(manifests.map { it.size.rate }, duration,
                            embeddedInit = window.transportStream)
                        val free = requireNotNull(NativeStitchingDeviceBudget.sample(context))
                        val inspectionBytes = if (window.transportStream) 2 * allowance else allowance
                        check(AvcPlaybackAdmission.canInspectInput(inspectionBytes, free))
                        var measured = 0L
                        var maxGroup = 0
                        val timing = { id: Int, period: Long, count: Int ->
                            val advertised = manifests.getOrNull(ids.indexOf(id))?.cadenceUs ?: 0L
                            require((advertised == 0L || AvcCadence.matches(advertised, period)) && (measured == 0L || AvcCadence.matches(measured, period)))
                            if (maximumGroupFrames > 0) require(count <= maximumGroupFrames)
                            measured = period
                            maxGroup = maxOf(maxGroup, count)
                        }
                        AvcHlsSegments(reader, allowance, ahead = true, timing = timing, switchTiming = switchTiming,
                            finiteReuse = finiteReuse, networkScope = networkScope, fragmentBudget = ::fragmentBudget,
                            ownsProgrammeVideo = { installed }, pickerFence = pickerFence,
                            allowTransportStream = window.transportStream, active = active).use { media ->
                            lateinit var lanes: List<AvcRenditions>
                            lateinit var limits: List<AvcRenditions.Size>
                            lateinit var reserved: AvcPlaybackAdmission.ExpansionBudget
                            val groups = media.groups(groupsStartUs, end,
                                allowProgrammeDrop = ::permitsProgrammeDrop,
                                laterRunway = later@{ cutUs, parentEndUs ->
                                    val sample = demandClock.get() ?: return@later false
                                    val readNs = media.recentProgrammeReadNs() ?: return@later false
                                    val request = expansion ?: return@later false
                                    !request.accepted && request.incoming != null &&
                                        request.selectionEpoch == app.avcSelectionEpoch() && codecGeneration > 0L &&
                                        active() && installed && clock?.valid == true && app.playing && app.playbackSpeed == speed &&
                                        app.avcPlaybackEpoch == epoch && !programme.recoveringProgramme &&
                                        !app.avcRetentionUnderPressure &&
                                        AvcPlaybackAdmission.canWaitForLaterCut(sample, System.nanoTime(), last.get(),
                                            cutUs, parentEndUs, readNs, speed, MediaOriginRecovery.programmeReads.get())
                                },
                                laterProof = { input, cutUs, endUs, period ->
                                    primed?.let {
                                        AvcSequenceDecoder.preflightLaterGop(input, it, cutUs, endUs, period,
                                            reserved.cost.width, reserved.cost.height, reserved.cost.pictures,
                                            active, cpuCounters)
                                    } == true
                                },
                                transition = sample@{ parentStartUs, parentEndUs, incumbent, blocked, resample ->
                                    val request = expansion ?: return@sample null
                                    if (request.accepted) return@sample null
                                    val additions = request.incoming
                                    val reason = when {
                                        blocked != null -> blocked
                                        request.selectionEpoch != app.avcSelectionEpoch() -> A4SwitchTiming.AvcReject.STALE_SELECTION
                                        additions == null -> A4SwitchTiming.AvcReject.METADATA_PENDING
                                        incumbent.map { it.camera } != request.previous.ids -> A4SwitchTiming.AvcReject.INCUMBENT_CHANGED
                                        else -> null
                                    }
                                    if (resample && reason != null) return@sample null
                                    val parent = request.trace?.AvcParent(parentStartUs, parentEndUs)
                                    if (reason != null || additions == null) {
                                        parent?.reject(reason ?: A4SwitchTiming.AvcReject.METADATA_PENDING)
                                        null
                                    } else {
                                        val choices = (incumbent + additions).associateBy { it.camera }
                                        AvcHlsSegments.Transition(request.display.ids.map(choices::getValue), parent)
                                    }
                                },
                                onTransitionRejected = { _, rejected ->
                                    val request = expansion
                                    val proposed = request?.incoming
                                    if (request != null && proposed != null &&
                                        rejected.map { it.camera } == request.display.ids && rejected.filter { it.camera !in request.previous.ids } == proposed) {
                                        scope.launch {
                                            if (expansion === request && request.selectionEpoch == app.avcSelectionEpoch() && current())
                                                app.restartAvcExpansion(request.display.cameras)
                                        }
                                    }
                                },
                                onTransitionAccepted = { _, selected ->
                                    val request = expansion
                                    val proposed = request?.incoming
                                    if (request == null || proposed == null || selected.map { it.camera } != request.display.ids ||
                                        selected.filter { it.camera !in request.previous.ids } != proposed) false
                                    else request.fence.claim({
                                        active() && app.avcPlaybackEpoch == epoch && expansion === request &&
                                            request.selectionEpoch == app.avcSelectionEpoch()
                                    }) {
                                        val nextLanes = addedLanes.filterKeys { it in request.display.ids } + request.lanes
                                        val nextLimits = laneLimits - request.assigned.values.mapNotNull { it.priorId }.toSet() +
                                            request.assigned.mapValues { it.value.limit }
                                        addedLanes = nextLanes
                                        laneLimits = nextLimits
                                    }
                                }) select@{ cursor ->
                                if (cursor == groupsStartUs) return@select manifests.mapIndexed { i, m ->
                                    AvcHlsSegments.Choice(ids[i], m.playlist, m.size.width to m.size.height)
                                }
                                // No hidden downloads during the one-camera grace.
                                // Only buffered rows can supply an instant reveal.
                                synchronized(projectionWake) {
                                    while (active() && displayState?.ids?.size == 1)
                                        projectionWake.wait(100L)
                                }
                                check(active())
                                val claimed = expansion?.takeIf { it.accepted }
                                if (claimed != null && claimed.selectionEpoch != app.avcSelectionEpoch())
                                    throw CancellationException("AVC expansion owner changed")
                                val display = claimed?.display ?: requireNotNull(displayState)
                                val snapshot = display.qualities
                                val choices = display.ids.mapIndexed { index, id ->
                                    val i = ids.indexOf(id)
                                    val lane = addedLanes[id] ?: lanes[i]
                                    val limit = laneLimits.getValue(id)
                                    val target = display.scene.windows[index]
                                    val width = target.width.toInt()
                                    val height = target.height.toInt()
                                    lane.plan(snapshot[index], limit, reader, active, width, height) {
                                        val current = displayState ?: return@plan false
                                        if (!active() || expansion != null || current.ids != display.ids ||
                                            current.qualities != snapshot) return@plan false
                                        val window = current.scene.windows[index]
                                        snapshot[index] != VideoQuality.AUTO ||
                                            (window.width.toInt() == width && window.height.toInt() == height) ||
                                            lane.sameAutoTarget(limit, width, height, window.width.toInt(), window.height.toInt())
                                    }
                                }
                                check(choices.first().playlist.startTimeUs == first.startTimeUs)
                                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                    "AVC_WINDOW positionUs=$cursor requested=${snapshot.joinToString(",") { it.name }} " +
                                        "selected=${choices.joinToString(",") { it.size?.second.toString() }}")
                                choices
                            }
                            // Prime once. The same extractors and charged bodies are
                            // consumed by Rust, without a second media download.
                            val iterator = groups.iterator()
                            check(iterator.hasNext())
                            val period = measured
                            lanes = manifests.mapIndexed { i, m ->
                                AvcRenditions(ids[i], m.master, m.playlist, m.size, initial[i], period, finiteReuse, networkScope)
                            }
                            val memory = requireNotNull(NativeStitchingDeviceBudget.sample(context))
                            val priority = requests.indices.sortedByDescending {
                                requests[it].viewportWidth.toLong() * requests[it].viewportHeight
                            }
                            val chooseCodec = AvcPlaybackAdmission.hardwareSelection()
                            val (cost, codec, sizes) = AvcRenditions.envelopes(lanes, priority).firstNotNullOfOrNull { envelope ->
                                val spans = envelope.map {
                                    AvcSampleWindow.Span(0, period * maxGroup, maxGroup, it.width, it.height, period, false)
                                }
                                val budget = AvcPlaybackAdmission.cost(spans, duration, envelope.map { it.rate },
                                    outputWidth, outputHeight, speed,
                                    usesTransportStream = window.transportStream) ?: return@firstNotNullOfOrNull null
                                if (!AvcPlaybackAdmission.fits(budget, memory)) return@firstNotNullOfOrNull null
                                chooseCodec(budget)?.let { Triple(budget, it, envelope) }
                            } ?: error("AVC capacity")
                            limits = sizes
                            reserved = if (window.transportStream) AvcPlaybackAdmission.ExpansionBudget(cost, ids.size, 0)
                            else AvcPlaybackAdmission.reserveExpansion(cost, ids.size, maxGroup, period, duration,
                                sizes.map { it.rate }, outputWidth, outputHeight, speed, memory, codec, existingSizes = sizes)
                            maximumGroupFrames = maxGroup
                            media.boundReads(reserved.cost.input, allowQualityOverlap = reserved.canReplace)
                            val firstInput = AvcSequenceDecoder.prime(iterator.next(), reserved.maxCameras,
                                reserved.cost.width, reserved.cost.height, reserved.cost.pictures, active, cpu = cpuCounters)
                            primed = firstInput
                            val audio = takeProgramme(window.startUs, window.endUs, period, lanes, limits, reserved, active)
                            media.enableLookahead()
                            render(iterator.asSequence(), audio, reserved, active, codec, limits, firstInput)

                        }
                    }
                } finally {
                    primed?.close()
                    watch.cancel()
                }
            }
        }
    }
}
