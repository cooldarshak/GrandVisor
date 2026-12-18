package app.grandvisor.scene

import android.content.Intent
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.cast.BakedCastTransportStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Clear offline source -> actual GPU capture -> actual AVC encoder ->
 * production TS mux -> actual MediaExtractor timestamps, with real AAC.
 * Does not read protected video or claim physical presentation. */
@RunWith(AndroidJUnit4::class)
class BakedCastEncodedAvAndroidTest {
    @Test fun actualFreshFramesAndAudioReachTransport() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val activity = instrument.startActivitySync(Intent(instrument.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val overlay = BakedCastOverlay({ BakedCastVideoPlacement(0f, 0f, 1f) }, Color.BLACK, exactRevisionReuse = true)
        val drawn = CountDownLatch(1)
        val thread = HandlerThread("PitwallEncodedAvProof").apply { start() }
        val gl = Handler(thread.looper)
        val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var context = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE
        var capture: BakedCastGpuCapture? = null
        var encoder: ReplayClipEncoder? = null
        val samples = mutableListOf<BakedCastTransportStream.Sample>()
        val color = AtomicInteger()
        val clock = BakedCastMediaClock()
        val pacing = BakedCastCapturePacing.Controller()
        val failure = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val frameCount = 100
        val start = longArrayOf(0L)
        val finish = longArrayOf(0L)
        var fresh = 0L
        var reuse = 0L
        try {
            instrument.runOnMainSync {
                activity.root.addView(ComposeView(activity).apply {
                    setContent {
                        Canvas(Modifier.fillMaxSize().recordBakedCastOverlay(overlay, showOnSender = false)) {
                            drawRect(androidx.compose.ui.graphics.Color.Green.copy(alpha=.5f))
                            drawn.countDown()
                        }
                    }
                }, FrameLayout.LayoutParams(128, 128))
            }
            assertTrue(drawn.await(10, TimeUnit.SECONDS))
            gl.post {
                fun fail(error: Throwable) { failure.set(error); done.countDown() }
                try {
                    val major = IntArray(1); val minor = IntArray(1)
                    check(EGL14.eglInitialize(display, major, 0, minor, 0))
                    val configs = arrayOfNulls<EGLConfig>(1)
                    val count = IntArray(1)
                    val attributes = intArrayOf(EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_RED_SIZE, 8,
                        EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, 0x3142, 1, EGL14.EGL_NONE)
                    check(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0)
                    val config = checkNotNull(configs[0])
                    context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                        intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                    surface = EGL14.eglCreatePbufferSurface(display, config,
                        intArrayOf(EGL14.EGL_WIDTH, 128, EGL14.EGL_HEIGHT, 128, EGL14.EGL_NONE), 0)
                    check(EGL14.eglMakeCurrent(display, surface, surface, context))
                    encoder = ReplayClipEncoder(instrument.targetContext, display, context, config, 128, 128,
                        castSample = { samples.add(it) })
                    val owner = BakedCastGpuCapture(gl, 128, 128, overlay, { target ->
                        val n = color.incrementAndGet()
                        val canvas = target.surface.lockCanvas(null)
                        try { canvas.drawColor(Color.rgb((n*17)%256, (n*31)%256, (n*43)%256)) }
                        finally { target.surface.unlockCanvasAndPost(canvas) }
                    }, {})
                    capture = owner
                    fun next(n: Int) {
                        if (n == frameCount) {
                            fresh = owner.videoLatchCount; reuse = owner.overlayReuseCount
                            finish[0] = System.nanoTime(); done.countDown(); return
                        }
                        try {
                            check(EGL14.eglMakeCurrent(display, surface, surface, context))
                            val requestNs = System.nanoTime()
                            val position = 4000L + n * 40L
                            check(clock.canCapture(position))
                            owner.requestFrame({ placement ->
                                try {
                                    check(runCatching { owner.requestFrame({ error("overlap") }, {}) }.isFailure)
                                    checkNotNull(encoder).frame(clock.timestampNs(position)) { owner.draw(placement) }
                                    check(!clock.canCapture(position))
                                    check(runCatching { owner.draw(placement) }.isFailure)
                                    val delay = pacing.nextDelayMs(requestNs, System.nanoTime(), true)
                                    gl.postDelayed({ next(n+1) }, delay)
                                } catch (error: Throwable) { fail(error) }
                            }, ::fail)
                        } catch (error: Throwable) { fail(error) }
                    }
                    start[0] = System.nanoTime()
                    next(0)
                } catch (error: Throwable) { fail(error) }
            }
            assertTrue("Actual AVC capture did not finish", done.await(45, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Capture failed", it) }
            assertEquals(frameCount.toLong(), fresh)
            assertTrue(reuse > 0)
            assertTrue("Actual output frames, not submissions", samples.size >= 80)
            assertTrue(samples.first().keyFrame)
            assertTrue(samples.zipWithNext().all { (a,b) -> b.ptsUs > a.ptsUs })
            val audio = commentary()
            val payload = BakedCastTransportStream().segment(samples.toList() + audio)
            val file = File.createTempFile("pitwall-encoded-av", ".ts", instrument.targetContext.cacheDir)
            try {
                file.writeBytes(payload)
                val (v,a) = extract(file)
                assertTrue(v.size >= 80 && a.size >= 100)
                assertTrue(v.zipWithNext().all { (x,y) -> y>x })
                assertTrue(a.zipWithNext().all { (x,y) -> y>x })
                val errors = v.map { t -> a.minOf { kotlin.math.abs(it-t) } }.sorted()
                val p95 = errors[kotlin.math.ceil(errors.size*.95).toInt()-1]
                val fps = v.size*1_000_000_000.0/(finish[0]-start[0])
                assertTrue("Actual transport p95 A/V error $p95 us", p95 <= 80000L)
                android.util.Log.i("PitwallCastProof", "BAKED_REAL_AV_PROOF fresh=$fresh encoded=${v.size} audio=${a.size} actualFps=$fps p95AvUs=$p95 maxInFlight=1 physicalPresentation=NOT_MEASURED")
                // 24 fresh fps is a later qualified device performance gate,
                // not a fabricated nominal-frame-rate or emulator assertion.
            } finally { file.delete(); payload.fill(0); audio.forEach { it.bytes.fill(0) } }
        } finally {
            val closed = CountDownLatch(1)
            gl.post {
                try {
                    if (surface != EGL14.EGL_NO_SURFACE && context != EGL14.EGL_NO_CONTEXT)
                        EGL14.eglMakeCurrent(display, surface, surface, context)
                    try { capture?.close() } finally { encoder?.stopCast() }
                    samples.forEach { it.bytes.fill(0) }
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                } finally { closed.countDown(); thread.quitSafely() }
            }
            assertTrue("Capture/encoder retirement timed out", closed.await(10, TimeUnit.SECONDS))
            thread.join(5000)
            instrument.runOnMainSync { activity.finish() }
        }
    }

    /** Actual platform AAC-LC access units, framed as complete ADTS samples. */
    private fun commentary(): List<BakedCastTransportStream.Sample> {
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val rate = 48000
        val total = rate*4
        var submitted = 0
        var eos = false
        val result = mutableListOf<BakedCastTransportStream.Sample>()
        val info = MediaCodec.BufferInfo()
        try {
            codec.configure(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC,rate,1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE,64000)
            }, null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val deadline = SystemClock.elapsedRealtime()+20000L
            while (true) {
                check(SystemClock.elapsedRealtime()<deadline) { "AAC drain timed out" }
                if (!eos) {
                    val i=codec.dequeueInputBuffer(1000L)
                    if (i>=0) {
                        val input=checkNotNull(codec.getInputBuffer(i)); input.clear()
                        val count=minOf(1024,total-submitted,input.remaining()/2)
                        repeat(count){input.putShort(0.toShort())}
                        eos=count==0
                        codec.queueInputBuffer(i,0,count*2,submitted*1_000_000L/rate,
                            if(eos)MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        submitted+=count
                    }
                }
                val i=codec.dequeueOutputBuffer(info,1000L)
                if(i<0)continue
                val end=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0
                try {
                    if(info.size>0 && info.presentationTimeUs>=0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0){
                        val len=info.size+7; require(len<=8191)
                        val data=ByteArray(len)
                        data[0]=0xff.toByte();data[1]=0xf1.toByte();data[2]=0x4c
                        data[3]=(0x40 or (len ushr 11)).toByte();data[4]=(len ushr 3).toByte()
                        data[5]=(((len and 7) shl 5) or 31).toByte();data[6]=0xfc.toByte()
                        val buffer=checkNotNull(codec.getOutputBuffer(i)).duplicate()
                        buffer.position(info.offset);buffer.limit(info.offset+info.size)
                        buffer.get(data,7,info.size)
                        result+=BakedCastTransportStream.Sample(info.presentationTimeUs,data,false)
                    }
                }finally{codec.releaseOutputBuffer(i,false)}
                if(end)break
            }
            return result
        }finally{codec.release()}
    }

    private fun extract(file:File):Pair<List<Long>,List<Long>>{
        val extractor=MediaExtractor()
        try{
            extractor.setDataSource(file.absolutePath)
            var video=-1;var audio=-1
            repeat(extractor.trackCount){i->
                when(extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)){
                    MediaFormat.MIMETYPE_VIDEO_AVC->video=i
                    MediaFormat.MIMETYPE_AUDIO_AAC->audio=i
                }
            }
            check(video>=0&&audio>=0)
            extractor.selectTrack(video);extractor.selectTrack(audio)
            val v=mutableListOf<Long>();val a=mutableListOf<Long>()
            while(extractor.sampleTrackIndex>=0){
                when(extractor.sampleTrackIndex){video->v.add(extractor.sampleTime);audio->a.add(extractor.sampleTime)}
                if(!extractor.advance())break
            }
            return v to a
        }finally{extractor.release()}
    }
}
