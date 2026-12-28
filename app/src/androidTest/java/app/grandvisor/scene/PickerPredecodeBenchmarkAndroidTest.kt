package app.grandvisor.scene

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import android.widget.FrameLayout
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.PickerPredecode
import app.grandvisor.tiled.ArchiveVideoSplice
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real HEVC and AAC through one uninterrupted Media3 graph. The two local
 * readers share a programme and clock. Only the second has an onboard.
 * Replaces network/Rust preparation with pre-encoded, indexed fragments.
 * Measures matched EGL latches, not scanout, acoustic continuity or CDN cost.
 */
@OptIn(UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PickerPredecodeBenchmarkAndroidTest {
    private class Track(val bytes: ByteArray) {
        val offsets = buildList {
            val boxes = ByteBuffer.wrap(bytes)
            while (boxes.remaining() >= 8) {
                val pos = boxes.position()
                val size = boxes.int
                require(size >= 8)
                if (boxes.int == 0x6d6f6f66) add(pos) // moof
                boxes.position(pos + size)
            }
            add(bytes.size)
        }
    }

    // The loader cannot access an incoming sample until the choice arms
    // this specific independently encoded fragment. Never block the UI.
    private class Fragments(val tracks: List<Track>, val splice: ArchiveVideoSplice<InstalledAtlasDescriptor>) : DataSource {
        val gates = ArrayBlockingQueue<Int>(1)
        private var group = 0
        private var track = tracks.first()
        private var pos = 0
        private var uri: Uri? = null
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun getUri() = uri
        override fun open(dataSpec: DataSpec): Long {
            check(dataSpec.position == 0L && uri == null)
            uri = dataSpec.uri
            return C.LENGTH_UNSET.toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            if (pos == track.offsets[group + 1]) {
                if (group + 2 == track.offsets.size) return C.RESULT_END_OF_INPUT
                group++
                val allowed = try { gates.poll(25, TimeUnit.SECONDS) }
                catch (_: InterruptedException) { throw java.io.InterruptedIOException() }
                if (allowed != group) throw IOException("Unarmed fixture group $group")
                val source = splice.claimBoundary(group) ?: throw IOException("Reader already claimed")
                track = tracks[source.sourceLabels.size - 1]
                pos = track.offsets[group]
                splice.opened(source, group, System.nanoTime())
            }
            val n = minOf(length, track.offsets[group + 1] - pos)
            track.bytes.copyInto(buffer, offset, pos, pos + n)
            pos += n
            return n
        }
        override fun close() { uri = null }
    }

    @Test fun freshCameraThroughOneContinuouslyPlayingDecoder() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val activity = inst.startActivitySync(Intent(inst.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val correlation = SceneCodecTimestampCorrelation()
        val fence = correlation.atlasFence
        val splice = ArchiveVideoSplice<InstalledAtlasDescriptor>()
        val loader = Fragments(listOf("programme", "onboard").map { name ->
            Track(inst.context.assets.open("picker-$name.mp4").use { it.readBytes() })
        }, splice)
        val owner = Any()
        val programme = VideoWindow(1,0,0f,0f,160f,96f,0f)
        val camera = VideoWindow(2,1,160f,0f,160f,96f,1f)
        fun descriptor(group: Int, generation: Long?) = InstalledAtlasDescriptor(owner,
            if (group % 2 == 0) listOf("programme") else listOf("programme","onboard"),
            320,96,320,96,2,160,96,160,96,emptyList(),25.0,"fragment-$group",generation,2)
        fun model(atlas: InstalledAtlasDescriptor, show: Boolean) = atlas.scene(320f,96f,
            if (show) listOf(programme,camera) else listOf(programme))
        val submitted = AtomicReference<VideoScene?>()
        val error = AtomicReference<String?>()
        val decoders = AtomicInteger()
        val releases = AtomicInteger()
        val audio = AtomicInteger()
        val underruns = AtomicInteger()
        val rebuffers = AtomicInteger()
        val timelineChanges = AtomicInteger()
        val late = mutableListOf<Double>()
        val early = mutableListOf<Double>()
        val cold = mutableListOf<Double>()
        val previewMs = mutableListOf<Double>()
        var current = descriptor(0,null)
        val initial = model(current,false)
        fence.install(current,initial)
        val periodUs = 1_920_000L // generated 48-frame fragments at 25 fps
        val groups = loader.tracks.first().offsets.size - 1
        check(groups == 49 && loader.tracks.last().offsets.size == groups + 1)
        var player: ExoPlayer? = null
        var view: SingleDecoderSceneView? = null
        fun waitFor(stage: String, check: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            while (!check()) {
                error.get()?.let { throw AssertionError(it) }
                check(SystemClock.elapsedRealtime() < deadline) { "No $stage, decoded=${decoders.get()} group=${current.codecFormatId} audio=${audio.get()}" }
                SystemClock.sleep(3)
            }
        }
        fun bind(scene: VideoScene) = inst.runOnMainSync { view!!.bind(player!!,scene,correlation=correlation) }
        fun pixels(visible: Boolean) {
            var matches = false
            inst.runOnMainSync {
                view!!.getBitmap(320,96)?.let {
                    val p = it.getPixel(40,12)
                    val c = it.getPixel(200,12)
                    matches = Color.red(p) > 160 && Color.green(p) < 90 &&
                        (if (visible) Color.green(c) > 160 && Color.red(c) < 90
                         else Color.green(c) < 35 && Color.red(c) < 35)
                    it.recycle()
                }
            }
            assertTrue("Unexpected programme/onboard pixels visible=$visible", matches)
        }
        try {
            inst.runOnMainSync {
                player = ExoPlayer.Builder(activity).setLoadControl(DefaultLoadControl.Builder()
                    .setBufferDurationsMs(500,4000,100,250).build()).build().apply {
                    addListener(object : Player.Listener {
                        override fun onPlayerError(failure: PlaybackException) { error.set(failure.toString()) }
                        override fun onPlaybackStateChanged(state: Int) {
                            if (state == Player.STATE_BUFFERING && audio.get() > 0) rebuffers.incrementAndGet()
                        }
                        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo, reason: Int) { timelineChanges.incrementAndGet() }
                    })
                    addAnalyticsListener(object : AnalyticsListener {
                        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any,
                            renderTimeMs: Long) { fence.acknowledgeOutput(output) }
                        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, name: String,
                            initializedTimestampMs: Long, initializationDurationMs: Long) { decoders.incrementAndGet() }
                        override fun onVideoDecoderReleased(eventTime: AnalyticsListener.EventTime, name: String) { releases.incrementAndGet() }
                        override fun onAudioPositionAdvancing(eventTime: AnalyticsListener.EventTime,
                            playoutStartSystemTimeMs: Long) { audio.incrementAndGet() }
                        override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int,
                            bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) { underruns.incrementAndGet() }
                    })
                    // The fragmented fixture has a single sample entry. Its aligned
                    // PTS index supplies the source revision as DASH does in the app.
                    setVideoFrameMetadataListener { pts, release, format, _ ->
                        val now = System.nanoTime()
                        val id = "fragment-${pts / periodUs}"
                        fence.codecFrame(id,format.width,format.height,pts,release,now)
                        correlation.onCodecFrame(pts,release,now,id)
                    }
                    setMediaSource(ProgressiveMediaSource.Factory(DataSource.Factory { loader })
                        .createMediaSource(MediaItem.fromUri("grandvisor-fixture:///picker.mp4")))
                }
                view = SingleDecoderSceneView(activity).apply {
                    onFailure = { error.set(it) }
                    onSceneSubmitted = { submitted.set(it) }
                }
                activity.root.addView(view, FrameLayout.LayoutParams(-1,-1))
                view!!.bind(player!!,initial,correlation=correlation)
                player!!.prepare()
                player!!.play()
            }
            waitFor("moving programme") { submitted.get() == initial && (fence.installedSubmissionUs(current) ?: -1) > 120_000L }
            pixels(false)
            for (group in 1 until groups) {
                val add = group % 2 == 1
                val tapImmediately = add && group % 12 == 1
                val start = group * periodUs
                val next = descriptor(group,current.generation)
                val lane = if (add) PickerPredecode(System.nanoTime(),camera.id) else null
                val visible = model(next,add)
                val hidden = model(next,false)
                check(fence.stageAdaptive(current,next,visible,start,if (add) setOf(camera.id) else emptySet(),next))
                fence.observeSplice({ splice.invalidateSubmission(next) }, splice::submitted)
                check(splice.arm(ArchiveVideoSplice.Spec(next,group,start,start + periodUs,setOf(0),true)))
                lane?.arm(start,System.nanoTime())
                if (tapImmediately) check(lane!!.accept(System.nanoTime(),true))
                check(loader.gates.offer(group))
                waitFor("masked submission $group") { splice.firstSubmission(next) != null }
                val pts = checkNotNull(splice.firstSubmission(next))
                current = checkNotNull(fence.publishAdaptive(checkNotNull(next.codecFormatId),pts))
                checkNotNull(splice.publish(next))
                if (lane == null) {
                    bind(hidden)
                    waitFor("programme return") { submitted.get() == hidden && (fence.installedSubmissionUs(next) ?: -1) > pts }
                    continue
                }
                lane.installed(pts,System.nanoTime())
                // Keep the early Apply timestamp above the loader gate. Its
                // measured latency includes waiting for the second masked PTS.
                check(!lane.mayReveal(System.nanoTime()))
                bind(hidden)
                waitFor("advancing masked camera") {
                    fence.installedSubmissionUs(next)?.let(lane::observe)
                    submitted.get() == hidden && lane.phase == PickerPredecode.Phase.ADVANCING
                }
                if (!tapImmediately) {
                    if (late.isEmpty()) pixels(false)
                    if (late.size < 3) {
                        // The picker and programme share the *current* decoded
                        // image. Check the optional surface before applying,
                        // including detach/recreate across new source revisions.
                        val began = System.nanoTime()
                        lateinit var preview: PickerPreviewView
                        inst.runOnMainSync {
                            preview = PickerPreviewView(activity,correlation,next,listOf(camera.source))
                            activity.root.addView(preview,FrameLayout.LayoutParams(160,90))
                        }
                        try {
                            var firstStamp = -1L
                            var firstSource = -1L
                            waitFor("onboard preview pixels $group") {
                                var advanced = false
                                inst.runOnMainSync {
                                    val stamp = preview.surfaceTexture?.timestamp ?: return@runOnMainSync
                                    val source = fence.installedSubmissionUs(next) ?: return@runOnMainSync
                                    if (stamp <= 0 || stamp == firstStamp || source <= firstSource) return@runOnMainSync
                                    val bitmap = preview.getBitmap(160,90) ?: return@runOnMainSync
                                    val pixel = bitmap.getPixel(40,12)
                                    bitmap.recycle()
                                    if (Color.green(pixel) > 160 && Color.red(pixel) < 90) {
                                        advanced = firstStamp > 0 && stamp > firstStamp
                                        if (firstStamp < 0) {
                                            firstStamp = stamp
                                            firstSource = source
                                        }
                                    }
                                }
                                advanced
                            }
                            previewMs.add((System.nanoTime() - began) / 1e6)
                            pixels(false)
                            assertEquals(1, decoders.get())
                            assertEquals(0, releases.get())
                        } finally {
                            inst.runOnMainSync {
                                preview.detachOutput()
                                activity.root.removeView(preview)
                                assertNull(correlation.pickerPreview)
                            }
                        }
                    }
                    check(lane.accept(System.nanoTime(),true))
                }
                check(lane.mayReveal(System.nanoTime()))
                bind(visible)
                waitFor("visible camera") { submitted.get() == visible }
                val first = checkNotNull(fence.installedSubmissionUs(next))
                waitFor("new moving picture") { (fence.installedSubmissionUs(next) ?: -1) > first }
                val now = System.nanoTime()
                val ms = (now - checkNotNull(lane.appliedNs)) / 1e6
                (if (tapImmediately) early else late).add(ms)
                cold.add((now - lane.choiceNs) / 1e6)
                pixels(true)
                Log.i("GrandVisorPickerBench","PICKER_SAMPLE group=$group early=$tapImmediately applyMs=$ms choiceMs=${cold.last()}")
            }
            fun stats(times: List<Double>): String {
                val sorted = times.sorted()
                return "n=${sorted.size} p50=${(sorted[(sorted.size-1)/2]+sorted[sorted.size/2])/2} " +
                    "p95=${sorted[kotlin.math.ceil(sorted.size*.95).toInt()-1]} max=${sorted.last()} within100=${sorted.count { it <= 100.0 }}"
            }
            assertEquals(3,previewMs.size)
            Log.i("GrandVisorPickerBench","PICKER_STRIP twoGreenFramesMs=$previewMs programmeMasked=true")
            Log.i("GrandVisorPickerBench","PICKER_RESULT ready=[${stats(late)}] early=[${stats(early)}] " +
                "choice=[${stats(cold)}] decoders=${decoders.get()} releases=${releases.get()} audioStarts=${audio.get()} " +
                "underruns=${underruns.get()} rebuffer=${rebuffers.get()} discontinuities=${timelineChanges.get()} scope=LOCAL_FRAGMENT_EGL")
            assertEquals(20,late.size)
            assertEquals(4,early.size)
            assertEquals(1,decoders.get())
            assertEquals(0,releases.get())
            assertTrue(audio.get() > 0)
            assertNull(error.get())
        } finally {
            loader.gates.offer(-1)
            inst.runOnMainSync { view?.release(); player?.release(); activity.finish() }
        }
    }
}
