package app.grandvisor

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.hls.HlsManifest
import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import app.grandvisor.tiled.AvcArchiveWindow
import app.grandvisor.tiled.AvcHlsSegments
import app.grandvisor.tiled.AvcProgrammeClock
import app.grandvisor.tiled.AvcRenditions
import app.grandvisor.tiled.AvcSceneSink
import app.grandvisor.tiled.NativeStitchingDeviceBudget
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicLong

internal data class AvcCamera(val tile: Tile, val feed: FeedPlayer, val channel: Int)

@Composable
internal fun ArchiveAvcLayer(app: AppState, cameras: List<AvcCamera>, width: Float, height: Float) {
    if (width <= 0 || height <= 0) return
    val scope = rememberCoroutineScope()
    val epoch = app.hudClockEpoch
    // A→subset→A can return the same list key while the decoder is already
    // consuming fewer lanes. Key against the last visible set as well.
    val surface = app.avcHandoff.surfaceKey(cameras, epoch, app.playbackSpeed)
    val owner = androidx.compose.runtime.remember { AvcSurfaceIdentity() }
    val serial = owner.next(cameras, surface)
    androidx.compose.runtime.SideEffect { owner.commit(cameras, serial) }
    key(surface, serial, epoch, app.playbackSpeed) {
        AndroidView(
            factory = { context -> AvcOutputView(context, app, cameras, scope, epoch) },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.detach() },
            update = { view ->
                view.update(cameras, VideoScene(width, height, cameras.size, 1, cameras.size,
                    cameras.mapIndexed { index, camera ->
                        val t = camera.tile
                        VideoWindow(t.id, index, t.x, t.y, t.w, t.h, t.z)
                    }))
            }
        )
    }
}

internal class AvcSurfaceIdentity {
    private var previous = emptyList<AvcCamera>()
    private var serial = 0L

    fun next(cameras: List<AvcCamera>, surface: List<AvcCamera>): Long =
        if (surface == cameras && cameras != previous && previous.isNotEmpty()) serial + 1 else serial

    fun commit(cameras: List<AvcCamera>, value: Long) {
        previous = cameras
        serial = value
    }
}

// Created exclusively by the Compose factory with a live session. XML inflation is unsupported.
@android.annotation.SuppressLint("ViewConstructor")
private class AvcOutputView(context: Context, private val app: AppState,
                            private var cameras: List<AvcCamera>, private val scope: CoroutineScope,
                            private val epoch: Long) : TextureView(context), TextureView.SurfaceTextureListener {
    private class Display(val cameras: List<AvcCamera>, val qualities: List<VideoQuality>, val scene: VideoScene) {
        val ids = cameras.map { it.channel }
        val projection = ids to scene
    }
    @Volatile private var displayState: Display? = null
    fun update(next: List<AvcCamera>, scene: VideoScene) {
        val model = Display(next, next.map(app::avcQuality), scene)
        if (next != cameras) {
            if (session?.shrink(next) == false) {
                session?.stop()
                return
            }
            cameras = next
        }
        displayState = model
    }
    private var session: Attempt? = null
    private var released = false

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

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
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

    private inner class Attempt(val texture: SurfaceTexture) {
        private val speed = app.playbackSpeed
        private val original = cameras
        private val originalStreams = original.map { it.feed.sourceStream }
        fun shrink(next: List<AvcCamera>): Boolean {
            if (!installed || !app.avcHandoff.shrink(token, next)) return false
            channelIds = next.map { it.channel }
            sourceLabels = next.map { it.feed.sourceStream.profileLabel }.toSet()
            recordedMotion = false
            visibleSwaps = AvcSwapPair(next.map { it.tile.id })
            report("PROJECTED")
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
        private val submitted = AtomicLong()
        private val token = Any()
        private var claimed = false
        private var observedAt = -1L
        private var installed = false
        private var clock: AvcProgrammeClock? = null
        private var cadence = 0L
        lateinit var job: Job

        fun current() = !released && session === this && epoch == app.hudClockEpoch && speed == app.playbackSpeed &&
            app.avcArchiveSelection() == cameras && cameras.all { camera ->
                camera.feed.sourceStream === originalStreams[original.indexOf(camera)] && !camera.feed.hasLoadedDrmKeys
            }

        fun start() {
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val available = withTimeoutOrNull(5000) {
                        while (app.avcHandoff.phase != null) delay(50)
                        true
                    } == true
                    claimed = available && current() && app.avcHandoff.begin(token, channelIds)
                    if (claimed) runPlayback()
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (e: Exception) {
                    report("DECLINED", e.javaClass.simpleName)
                } catch (e: LinkageError) {
                    report("DECLINED", e.javaClass.simpleName)
                } finally {
                    try { restore() } finally {
                        if (claimed) {
                            report("RETIRED")
                            app.avcHandoff.finish(token)
                        }
                    }
                }
            }
            job.invokeOnCompletion { output.release() }
            job.start()
        }

        fun stop() {
            job.cancel()
            restore()
        }

        fun observed() {
            if (!job.isActive) return
            if (installed) {
                val now = System.nanoTime()
                app.avcHandoff.updated(token, texture.timestamp, last.get(), now, cadence)
                val proof = visibleSwaps?.proof
                if (!recordedMotion && proof != null && app.avcHandoff.phase == AvcHandoffEvidence.Phase.SINGLE_ACTIVE &&
                    app.avcHandoff.moving(channelIds, Long.MIN_VALUE, now) &&
                    current() && sourceLabels.size == cameras.size && app.planRScenarioLayoutReady) {
                    recordedMotion = app.recordAvcMotion(cameras.first().tile.contentId, sourceLabels, proof)
                }
                return
            }
            if (!current()) return
            val time = last.get()
            if (time < 0 || time <= observedAt) return
            val position = programme.player.currentPosition * 1000
            val moving = observedAt >= 0 && time - observedAt <= 2 * cadence
            observedAt = time
            if (!moving || position - time !in 0..(2 * cadence) || !programme.player.isPlaying) return
            if (cameras.any { !it.feed.canTransferAvc }) return stop()
            if (!app.avcHandoff.move(token, AvcHandoffEvidence.Phase.HANDOFF)) return stop()
            installed = true
            try {
                cameras.forEachIndexed { i, camera -> camera.feed.takeAvcVideo(this, i == 0) }
                alpha = 1f
                report("HANDOFF")
            } catch (e: Exception) {
                report("ROLLBACK", e.javaClass.simpleName)
                stop()
            }
        }

        private fun restore() {
            if (claimed) app.avcHandoff.move(token, AvcHandoffEvidence.Phase.RETIRING)
            clock?.close()
            clock = null
            if (session === this || session == null) alpha = if (released) 0f else 1f / 255f
            if (!installed) return
            installed = false
            val position = programme.playerOrNull?.takeUnless { it.isReleased }?.currentPosition ?: app.positionMs
            cameras.forEach { camera ->
                try {
                    camera.feed.returnAvcVideo(this, position, app.playing)
                } catch (e: Exception) {
                    report("RESTORE_FAILED", e.javaClass.simpleName)
                }
            }
            app.applyVideoBudget()
        }

        private fun report(state: String, reason: String = "NONE") {
            android.util.Log.i("GrandVisorSingleDecoder",
                "AVC_OWNER state=$state feeds=${cameras.size} reason=$reason submitted=${submitted.get()} late=${late.get()} ${app.avcCodecs.report()} ${app.avcHandoff.motionReport()}")
        }

        private suspend fun runPlayback() {
            cameras.forEach { it.feed.observeArchiveAvc(true) }
            val spans = try {
                withTimeoutOrNull(15_000L) {
                    var result: List<AvcSampleWindow.Span>? = null
                    while (result == null && current()) {
                        val all = cameras.map { it.feed.avcSyncWindows }
                        val common = all.first().asReversed().firstOrNull { sample ->
                            all.all { lane -> lane.any { it.start == sample.start && it.end == sample.end } }
                        }
                        if (common != null && cameras.all { it.feed.canTransferAvc && it.feed.player.isPlaying })
                            result = all.map { lane -> lane.first { it.start == common.start && it.end == common.end } }
                        else delay(250)
                    }
                    result
                }
            } finally {
                cameras.forEach { it.feed.observeArchiveAvc(false) }
            } ?: return report("DECLINED", "NO_COMMON_SYNC")
            val player = programme.player
            if (player.audioFormat == null || player.isCurrentMediaItemLive) return report("DECLINED", "NO_REPLAY_AUDIO")
            val initial = requireNotNull(displayState).qualities
            val manifests = cameras.map { camera ->
                camera.feed.player.currentManifest as? HlsManifest ?: return report("DECLINED", "NO_HLS_PLAYLIST")
            }
            val formats = cameras.mapIndexed { i, camera ->
                val format = camera.feed.player.videoFormat ?: return report("DECLINED", "NO_FORMAT")
                if (format.sampleMimeType != MimeTypes.VIDEO_H264 || format.drmInitData != null ||
                    format.cryptoType != C.CRYPTO_TYPE_NONE || format.width != spans[i].width ||
                    format.height != spans[i].height || format.height > initial[i].maxHeight ||
                    format.width > initial[i].maxWidth) return report("DECLINED", "INCOMPATIBLE_FORMAT")
                format
            }
            val start = player.currentPosition * 1000
            val window = AvcArchiveWindow.locate(manifests.map { it.mediaPlaylist }, start)
            if (window.status != AvcArchiveWindow.Status.ALIGNED) return report("DECLINED", window.status.name)
            cadence = spans.first().cadenceUs ?: return report("DECLINED", "CADENCE")
            val outputWidth = width
            val outputHeight = height
            val lanes = manifests.mapIndexed { i, m ->
                val f = formats[i]
                AvcRenditions(cameras[i].channel, m.multivariantPlaylist, m.mediaPlaylist,
                    AvcRenditions.Size(f.width, f.height, maxOf(f.peakBitrate, f.averageBitrate)), initial[i], cadence)
            }
            val (cost, codec, limits) = withContext(Dispatchers.Default) {
                val memory = NativeStitchingDeviceBudget.sample(context) ?: return@withContext null
                AvcRenditions.envelopes(lanes).firstNotNullOfOrNull { sizes ->
                    val maximum = spans.mapIndexed { i, span ->
                        span.copy(width = sizes[i].width, height = sizes[i].height)
                    }
                    val budget = AvcPlaybackAdmission.cost(maximum, window.endUs - window.startUs,
                        sizes.map { it.rate }, outputWidth, outputHeight, speed) ?: return@firstNotNullOfOrNull null
                    if (!AvcPlaybackAdmission.fits(budget, memory)) return@firstNotNullOfOrNull null
                    AvcPlaybackAdmission.hardware(budget)?.let { Triple(budget, it, sizes) }
                }
            } ?: return report("DECLINED", "CAPACITY")
            if (!current() || cameras.indices.any { cameras[it].feed.player.videoFormat != formats[it] }) return report("DECLINED", "STALE_SELECTION")
            val audio = AvcProgrammeClock(player)
            clock = audio
            val reader = app.avcArchiveReader()
            val end = manifests.first().mediaPlaylist.durationUs
            val ids = cameras.map { it.channel }
            val labels = sources.map { it.profileLabel }
            val network = DefaultNetworkEpoch.snapshot()
            if (!network.known) return report("DECLINED", "NO_NETWORK_OWNER")
            check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.OVERLAP))
            // A zero-alpha TextureView can be skipped by HWUI, preventing the
            // first latch notification. Use one 8-bit color step while warming.
            alpha = 1f / 255f
            report("OVERLAP")
            coroutineScope {
                val watch = launch {
                    var confirmed = false
                    var baseline = player.currentPosition
                    try {
                        while (isActive) {
                            delay(100)
                            check(current() && audio.valid)
                            if (!player.isPlaying) continue
                            val now = player.currentPosition
                            val time = last.get()
                            if (!installed) {
                                check(now - baseline < 5000)
                                continue
                            }
                            check(time >= 0 && now - time / 1000 <= 250)
                            if (app.avcCodecs.singleRunning() && app.observedActiveVideoDecoders == 1 &&
                                cameras.indices.all { cameras[it].feed.avcVideoRetired(this@Attempt, it == 0) }) {
                                if (!confirmed) {
                                    check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.SINGLE_ACTIVE))
                                    app.avcHandoff.bind(token, cameras, epoch, speed)
                                    app.avcHandoff.observeDrops(token, late)
                                    visibleSwaps = AvcSwapPair(cameras.map { it.tile.id })
                                    report("SINGLE_ACTIVE")
                                }
                                confirmed = true
                                baseline = now
                            } else check(!confirmed && now - baseline < 5000)
                        }
                    } catch (failure: IllegalStateException) {
                        // Release the UI immediately even if a segment read has not returned.
                        restore()
                        throw failure
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                        val worker = currentCoroutineContext()
                        val active = { worker.isActive && audio.valid && output.isValid &&
                            DefaultNetworkEpoch.snapshot() == network }
                        AvcHlsSegments(reader, cost.input, ahead = true, active = active).use { media ->
                            val groups = media.groups(start, end) { cursor ->
                                val display = requireNotNull(displayState)
                                val snapshot = display.qualities
                                val choices = display.ids.mapIndexed { index, id ->
                                    val i = ids.indexOf(id)
                                    lanes[i].resolve(snapshot[index], limits[i], reader, active)
                                }
                                check(choices.first().playlist.startTimeUs == manifests.first().mediaPlaylist.startTimeUs)
                                if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                    "AVC_WINDOW positionUs=$cursor requested=${snapshot.joinToString(",") { it.name }} " +
                                        "selected=${choices.joinToString(",") { it.size?.second.toString() }}")
                                choices
                            }
                            AvcSceneSink.play(groups, ids, output, { requireNotNull(displayState).scene },
                                audio, cost.width, cost.height, cost.pictures, active, { late.incrementAndGet() }, codec,
                                limits.map { it.width to it.height }, owners = app.avcCodecs,
                                swapped = { model, time, ns -> visibleSwaps?.submitted(model, time, ns) },
                                projection = {
                                    val display = requireNotNull(displayState)
                                    display.projection
                                },
                                onProjectedSize = { time, selectedIds, sizes ->
                                    val selectedLabels = selectedIds.map { labels[ids.indexOf(it)] }
                                    scope.launch {
                                        if (selectedIds == channelIds) app.avcHandoff.swapped(token, selectedLabels, sizes)
                                    }
                                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                        "AVC_SWAP positionUs=$time heights=${sizes.joinToString(",") { it.second.toString() }}")
                                }) {
                                submitted.incrementAndGet()
                                last.set(it)
                            }
                        }
                    }
                } finally { watch.cancel() }
            }
        }
    }
}
