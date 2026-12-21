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
import app.grandvisor.tiled.AvcManifestBootstrap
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
    val epoch = app.avcPlaybackEpoch
    // A→subset→A can return the same list key while the decoder is already
    // consuming fewer lanes. Key against the last visible set as well.
    val surface = app.avcHandoff.surfaceKey(cameras, epoch, app.playbackSpeed)
    if (cameras.size == 1 && surface.size == 1) return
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
        if (surface === cameras && cameras != previous && previous.isNotEmpty()) serial + 1 else serial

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
        val qualities = next.map(app::avcQuality)
        val previous = displayState
        if (previous != null && previous.cameras == next && previous.qualities == qualities && previous.scene == scene) return
        // Keep the same scene object on quality-only updates. The EGL worker
        // rebuilds vertex buffers when the geometry object changes.
        val model = Display(next, qualities, previous?.scene?.takeIf { it == scene } ?: scene)
        if (next != cameras) {
            if (session?.project(next) == false) {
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

    private class StalePreflight : IllegalStateException()

    private inner class Attempt(val texture: SurfaceTexture) {
        private val speed = app.playbackSpeed
        private val original = cameras
        private val originalStreams = original.map { it.feed.sourceStream }
        private val authorized = app.avcAuthorization(original.first().tile.contentId)
        private val networkAtStart = DefaultNetworkEpoch.snapshot()
        @Volatile private var lastSwapNs = 0L
        private var retire: Job? = null
        fun project(next: List<AvcCamera>): Boolean {
            if (!authorized() || !job.isActive) return false
            val grace = if (next.size == 1) RetainedArchiveProjection.dispatchGraceMs(0, 1,
                programme.player.totalBufferedDuration, programme.recoveringProgramme, speed,
                app.playbackThermalStatus >= android.os.PowerManager.THERMAL_STATUS_SEVERE) else 0L
            val prior = displayState
            if (!installed || !app.avcHandoff.project(token, next, grace) {
                    authorized() && networkAtStart == DefaultNetworkEpoch.snapshot() && prior != null &&
                        prior.cameras.indices.all { app.avcQuality(prior.cameras[it]) == prior.qualities[it] }
                }) return false
            retire?.cancel()
            if (next.size == 1) {
                retire = scope.launch {
                    yield()
                    delay(grace)
                    if (session === this@Attempt && cameras.size == 1) stop()
                }
            }
            val added = next.filter { it !in cameras }
            added.forEach { it.feed.takeDirectAvcVideo(this, false) }
            app.avcProjection(added.size, next.size)
            channelIds = next.map { it.channel }
            sourceLabels = next.map { it.feed.sourceStream.profileLabel }.toSet()
            recordedMotion = false
            visibleSwaps = AvcSwapPair(next.map { it.tile.id }, lastSwapNs)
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
        private var leased = false
        private var installed = false
        private var clock: AvcProgrammeClock? = null
        private var cadence = 0L
        lateinit var job: Job

        fun current() = !released && session === this && epoch == app.avcPlaybackEpoch && speed == app.playbackSpeed &&
            authorized() && app.avcArchiveSelection() == cameras && cameras.all { camera ->
                val i = original.indexOfFirst { it.channel == camera.channel }
                i >= 0 && camera.feed.sourceStream == originalStreams[i] && !camera.feed.hasLoadedDrmKeys
            }

        fun start() {
            job = scope.launch(start = CoroutineStart.LAZY) {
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
                } catch (e: Exception) {
                    report("DECLINED", e.javaClass.simpleName)
                } catch (e: LinkageError) {
                    report("DECLINED", e.javaClass.simpleName)
                } finally {
                    retire?.cancel()
                    val fallback = cameras.size > 1 && isActive && current() && (claimed || app.avcHandoff.phase == null)
                    try { restore() } finally {
                        if (claimed) {
                            report("RETIRED")
                            app.avcHandoff.finish(token)
                        }
                        if (fallback && current() && programme.playerOrNull?.playbackState != androidx.media3.common.Player.STATE_ENDED)
                            app.declineAvc(cameras)
                    }
                }
            }
            job.invokeOnCompletion { output.release() }
            job.start()
        }

        fun stop() {
            job.cancel()
            clock?.close()
            // The worker owns decoder retirement. Its finally block restores
            // the programme after the codec is released, even on detach.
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
            if (!leased || !app.avcCodecs.singleRunning() || app.observedActiveVideoDecoders != 1) return
            installed = true
            alpha = 1f
            report("HANDOFF")
        }

        private fun restore() {
            if (claimed) app.avcHandoff.move(token, AvcHandoffEvidence.Phase.RETIRING)
            clock?.close()
            clock = null
            if (session === this || session == null) alpha = if (released) 0f else 1f / 255f
            if (!leased) return
            leased = false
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
            val switchTiming = app.avcSwitchTiming(cameras.first().tile.contentId)
            val requests = sources.mapIndexed { i, source ->
                val tile = cameras[i].tile
                AvcManifestBootstrap.Source(ids[i], source.url, initial[i], tile.w.toInt(), tile.h.toInt())
            }
            val manifests = withContext(Dispatchers.IO) {
                AvcManifestBootstrap.load(requests, reader, switchTiming, finiteReuse, networkScope) {
                    parent.isActive && DefaultNetworkEpoch.snapshot() == network
                }
            }
            // No video track is enabled on a secondary to measure its cadence.
            // Check the actual programme's timeline before using playlist offsets.
            var waitedMs = 0L
            while (current() && !cameras.all { it.feed.canTransferDirectAvc } && waitedMs < 15_000L) {
                delay(50)
                if (player.playWhenReady) waitedMs += 50
            }
            val ready = current() && cameras.all { it.feed.canTransferDirectAvc }
            if (!ready) return report("DECLINED", "NO_PROGRAMME")
            val playing = (player.currentManifest as? HlsManifest)?.mediaPlaylist
                ?: return report("DECLINED", "NO_HLS_PLAYLIST")
            val first = manifests.first().playlist
            if (!playing.hasProgramDateTime || playing.startTimeUs != first.startTimeUs ||
                !playing.hasEndTag || playing.durationUs != first.durationUs)
                return report("DECLINED", "PROGRAMME_CLOCK")
            val start = player.currentPosition * 1000
            val window = AvcArchiveWindow.locate(manifests.map { it.playlist }, start)
            if (window.status != AvcArchiveWindow.Status.ALIGNED) return report("DECLINED", window.status.name)
            val outputWidth = width
            val outputHeight = height
            val audio = AvcProgrammeClock(player)
            clock = audio
            val end = first.durationUs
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
                                if (leased) check(now - baseline < 5000) else baseline = now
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
                        audio.close()
                        throw failure
                    }
                }
                try {
                    withContext(Dispatchers.IO) {
                        val worker = currentCoroutineContext()
                        val active = { worker.isActive && audio.valid && output.isValid &&
                            DefaultNetworkEpoch.snapshot() == network }
                        val duration = window.endUs - window.startUs
                        val allowance = AvcPlaybackAdmission.inputAllowance(manifests.map { it.size.rate }, duration)
                        val free = requireNotNull(NativeStitchingDeviceBudget.sample(context))
                        check(!free.lowMemory && !free.lowRam && allowance <= free.jvmHeadroom / 4)
                        var measured = 0L
                        var maxGroup = 0
                        val timing = { id: Int, period: Long, count: Int ->
                            val advertised = manifests[ids.indexOf(id)].cadenceUs
                            require((advertised == 0L || advertised == period) && (measured == 0L || measured == period))
                            measured = period
                            maxGroup = maxOf(maxGroup, count)
                        }
                        AvcHlsSegments(reader, allowance, ahead = true, timing = timing, switchTiming = switchTiming,
                            finiteReuse = finiteReuse, networkScope = networkScope, active = active).use { media ->
                            lateinit var lanes: List<AvcRenditions>
                            lateinit var limits: List<AvcRenditions.Size>
                            val groups = media.groups(start, end) select@{ cursor ->
                                if (cursor == start) return@select manifests.mapIndexed { i, m ->
                                    AvcHlsSegments.Choice(ids[i], m.playlist, m.size.width to m.size.height)
                                }
                                // No hidden downloads during the one-camera grace.
                                // Only buffered rows can supply an instant reveal.
                                while (active() && displayState?.ids?.size == 1) Thread.sleep(5)
                                check(active())
                                val display = requireNotNull(displayState)
                                val snapshot = display.qualities
                                val choices = display.ids.mapIndexed { index, id ->
                                    val i = ids.indexOf(id)
                                    lanes[i].resolve(snapshot[index], limits[i], reader, active)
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
                                AvcRenditions(ids[i], m.master, m.playlist, m.size, initial[i], period)
                            }
                            val memory = requireNotNull(NativeStitchingDeviceBudget.sample(context))
                            val (cost, codec, sizes) = AvcRenditions.envelopes(lanes).firstNotNullOfOrNull { envelope ->
                                val spans = envelope.map {
                                    AvcSampleWindow.Span(0, period * maxGroup, maxGroup, it.width, it.height, period, false)
                                }
                                val budget = AvcPlaybackAdmission.cost(spans, duration, envelope.map { it.rate },
                                    outputWidth, outputHeight, speed) ?: return@firstNotNullOfOrNull null
                                if (!AvcPlaybackAdmission.fits(budget, memory)) return@firstNotNullOfOrNull null
                                AvcPlaybackAdmission.hardware(budget)?.let { Triple(budget, it, envelope) }
                            } ?: error("AVC capacity")
                            limits = sizes
                            media.boundReads(cost.input)
                            withContext(Dispatchers.Main.immediate) {
                                while (current() && active() && !player.playWhenReady) delay(50)
                                check(current() && active() && cameras.all { it.feed.canTransferDirectAvc })
                                if (player.currentPosition * 1000L >= window.endUs) {
                                    report("PREFLIGHT_STALE", "PROGRAMME_ADVANCED_PAST_WINDOW")
                                    throw StalePreflight()
                                }
                                check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.OVERLAP))
                                // HWUI can skip a fully transparent warm surface.
                                alpha = 1f / 255f
                                app.avcHandoff.offers(token, labels, lanes.map { it.sizes().map { size -> size.width to size.height }.distinct() })
                                cadence = period
                                check(app.avcHandoff.move(token, AvcHandoffEvidence.Phase.HANDOFF))
                                leased = true
                                cameras.forEachIndexed { i, camera -> camera.feed.takeDirectAvcVideo(this@Attempt, i == 0) }
                                check(withTimeoutOrNull(3000L) {
                                    while (app.observedActiveVideoDecoders != 0 || cameras.indices.any {
                                            !cameras[it].feed.avcVideoRetired(this@Attempt, it == 0)
                                        }) {
                                        check(current() && active())
                                        delay(16)
                                    }
                                    true
                                } == true)
                            }
                            media.enableLookahead()
                            AvcSceneSink.play(iterator.asSequence(), ids, output, { requireNotNull(displayState).scene },
                                audio, cost.width, cost.height, cost.pictures, active, { late.incrementAndGet() }, codec,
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
                                    val selectedLabels = selectedIds.map { labels[ids.indexOf(it)] }
                                    scope.launch {
                                        if (selectedIds == channelIds) app.avcHandoff.swapped(token, selectedLabels, sizes)
                                    }
                                    if (DiagnosticLogs.recording) android.util.Log.i("GrandVisorSingleDecoder",
                                        "AVC_SWAP positionUs=$time heights=${sizes.joinToString(",") { it.second.toString() }}")
                                }, codecRate = cost.codecRate) {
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
