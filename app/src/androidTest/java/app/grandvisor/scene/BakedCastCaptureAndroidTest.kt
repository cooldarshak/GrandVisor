package app.grandvisor.scene

import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.RenderNode
import android.graphics.Paint
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import app.grandvisor.cast.local.BakedCastPresentationOwner
import app.grandvisor.AppState
import app.grandvisor.FeedPlayer
import app.grandvisor.PlayInfo
import app.grandvisor.Channel
import app.grandvisor.DecoderMode
import app.grandvisor.Tile
import app.grandvisor.SpeedLog
import app.grandvisor.OnboardMetric
import app.grandvisor.AppTheme
import app.grandvisor.ViewerLayers
import app.grandvisor.offlineHudTiming
import app.grandvisor.MapMode
import app.grandvisor.CaptionAppearance
import app.grandvisor.TrackFlags
import app.grandvisor.LocalHudProofFlagAlpha
import app.grandvisor.HudProofTileFocus
import app.grandvisor.LocalHudProofTileFocus
import app.grandvisor.LocalHudProofTilePainter
import app.grandvisor.HudProofTilePainter
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.media3.common.Player
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BakedCastCaptureAndroidTest {
    @Test fun privatePresentationUsesLogicalSizeAndRecordsRealOverlay() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext.applicationContext
        val activity = instrumentation.startActivitySync(
            Intent(context, SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as SingleDecoderSceneTestActivity
        val drain = HandlerThread("PitwallPrivatePresentationTest").apply { start() }
        var sink: ImageReader? = null
        var display: VirtualDisplay? = null
        var presentation: BakedCastPresentationOwner.ProducerPresentation? = null
        val overlay = BakedCastOverlay({ BakedCastVideoPlacement(0f, 0f, 1f) }, Color.BLACK)
        val logical = AtomicReference<Pair<Int, Int>?>()
        val composed = CountDownLatch(1)
        val drawn = CountDownLatch(1)
        try {
            instrumentation.runOnMainSync {
                assertFalse(overlay.hasRecordedFrame())
                val reader = ImageReader.newInstance(16, 16, PixelFormat.RGBA_8888, 2)
                sink = reader
                reader.setOnImageAvailableListener({ source ->
                    runCatching { source.acquireLatestImage()?.close() }
                }, Handler(drain.looper))
                val virtual = checkNotNull(context.getSystemService(DisplayManager::class.java)
                    .createVirtualDisplay("Pitwall private logical-size test", 320, 180, 160, reader.surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION))
                display = virtual
                val owner = BakedCastPresentationOwner.ProducerPresentation(context, virtual.display, 320, 180) { _, w, h ->
                    SideEffect { logical.set(w to h); composed.countDown() }
                    Canvas(Modifier.fillMaxSize().recordBakedCastOverlay(overlay, showOnSender = false)) {
                        drawRect(androidx.compose.ui.graphics.Color.Green)
                        drawn.countDown()
                    }
                }
                presentation = owner
                owner.show()
            }
            assertTrue("Private composition was not created", composed.await(10, TimeUnit.SECONDS))
            assertEquals(320 to 180, logical.get())
            assertTrue("Private display did not record an overlay", drawn.await(10, TimeUnit.SECONDS))
            instrumentation.runOnMainSync { assertTrue(overlay.hasRecordedFrame()) }
        } finally {
            instrumentation.runOnMainSync {
                try { presentation?.dismiss() }
                finally {
                    display?.release()
                    sink?.setOnImageAvailableListener(null, null)
                    activity.finish()
                }
            }
            drain.quitSafely()
            drain.join(5000L)
            sink?.close()
        }
    }

    @Test fun directEglKeepsViewerLayerAlphaAndPositionAfterAnUpdate() = verifyCapture(false, discardFirst = true)

    @Test fun nestedLayerRevisionPreventsStaleReuseWithoutRootRecording() = verifyCapture(true)

    @Test fun productionViewerLayersReuseMatchesFreshClearCapture() = verifyCapture(false,production=true)

    private fun verifyCapture(nested:Boolean,production:Boolean=false,discardFirst:Boolean=false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val slowEmulator=InstrumentationRegistry.getArguments().getString("slowEmulator")=="true"
        val activity = instrumentation.startActivitySync(
            Intent(instrumentation.targetContext, SingleDecoderSceneTestActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ) as SingleDecoderSceneTestActivity
        val ownership=if(production)BakedViewerRevisions()else null
        val appScope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
        var app:AppState?=null
        // Capture the exact prior values, including unset preferences.
        val restorePreferences = if (production) {
            val prefs = activity.getSharedPreferences("f1mv", android.content.Context.MODE_PRIVATE)
            prefs.edit().apply {
                putString("decoderMode", prefs.getString("decoderMode", null))
                putStringSet("onboardMetrics", prefs.getStringSet("onboardMetrics", null)?.toSet())
                if (prefs.contains("showStats")) putBoolean("showStats", prefs.getBoolean("showStats", false))
                else remove("showStats")
            }
        } else null
        var offlineFeed:FeedPlayer?=null
        var productionView:ComposeView?=null
        val tileFocus=FocusRequester()
        val tileFocused=java.util.concurrent.atomic.AtomicBoolean(false)
        val awayFocus=FocusRequester()
        val awayFocused=java.util.concurrent.atomic.AtomicBoolean(false)
        val focusProof=HudProofTileFocus(991,tileFocus){tileFocused.set(it)}
        val painterTrace=ArrayDeque<String>()
        val headerLayouts=mutableMapOf<Int,String>()
        val headerDraws=mutableMapOf<Int,String>()
        val painterProof=HudProofTilePainter(trace={ message ->
            if(painterTrace.size>=240)painterTrace.removeFirst()
            painterTrace.addLast(message)
            if(message.startsWith("HEADER_LAYOUT id=")||message.startsWith("HEADER_DRAW id=")){
                val id=message.substringAfter("id=").substringBefore(' ').toIntOrNull()
                if(id!=null){
                    if(message.startsWith("HEADER_LAYOUT"))headerLayouts[id]=message
                    else headerDraws[id]=message
                }
            }
        },markHeaders=true)
        val timing=if(production)offlineHudTiming()else null
        val cueFixture=if(production)OfflineHudCuePlayer()else null
        val videoColor=java.util.concurrent.atomic.AtomicInteger(Color.RED)
        val flagAlpha=mutableFloatStateOf(.35f)
        var childRevision=0L
        var childKnown=true
        var child:RenderNode?=null
        val overlay = BakedCastOverlay({ BakedCastVideoPlacement(0.25f, 0.25f, 0.5f) }, Color.rgb(20, 30, 40),
            exactRevisionReuse = !production,transitiveRevision=if(nested) ({ if(childKnown) listOf(childRevision) else null }) else null,
            viewerRevisions=ownership)
        fun recordChild(moved:Boolean) {
            val node=checkNotNull(child)
            val canvas=node.beginRecording(64,64)
            try {
                canvas.drawRect(if(moved)32f else 16f,if(moved)36f else 8f,
                    if(moved)48f else 32f,if(moved)52f else 24f,
                    Paint().apply{color=Color.GREEN;alpha=128})
            } finally { node.endRecording();childRevision++ }
        }
        val moved = mutableStateOf(false)
        val firstOverlay = CountDownLatch(1)
        val nextOverlay = CountDownLatch(1)
        val thread = HandlerThread("PitwallCastParityTest").apply { start() }
        val gl = Handler(thread.looper)
        val egl = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var context = EGL14.EGL_NO_CONTEXT
        var surface = EGL14.EGL_NO_SURFACE
        var capture: BakedCastGpuCapture? = null

        fun read(forceFresh:Boolean=false,discard:Boolean=false): ByteBuffer {
            val pixels = ByteBuffer.allocateDirect(64 * 64 * 4)
            val done = CountDownLatch(1)
            val error = AtomicReference<Throwable?>()
            fun failed(failure: Throwable) { error.set(failure); done.countDown() }
            gl.post {
                try {
                    if(forceFresh){capture?.close();capture=null}
                    if (capture == null) {
                        if(context==EGL14.EGL_NO_CONTEXT){
                        val config = arrayOfNulls<EGLConfig>(1)
                        val count = IntArray(1)
                        val attributes = intArrayOf(EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                            EGL14.EGL_NONE)
                        check(EGL14.eglInitialize(egl, count, 0, IntArray(1), 0))
                        check(EGL14.eglChooseConfig(egl, attributes, 0, config, 0, 1, count, 0) && count[0] > 0)
                        context = EGL14.eglCreateContext(egl, config[0], EGL14.EGL_NO_CONTEXT,
                            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
                        surface = EGL14.eglCreatePbufferSurface(egl, config[0],
                            intArrayOf(EGL14.EGL_WIDTH, 64, EGL14.EGL_HEIGHT, 64, EGL14.EGL_NONE), 0)
                        check(EGL14.eglMakeCurrent(egl, surface, surface, context))
                        }
                        capture = BakedCastGpuCapture(gl, 64, 64, overlay, { target ->
                            val canvas = target.surface.lockCanvas(null)
                            try {
                                canvas.drawColor(videoColor.get())
                                canvas.drawRect(0f, 0f, 64f, 8f, android.graphics.Paint().apply { color = Color.BLUE })
                            } finally { target.surface.unlockCanvasAndPost(canvas) }
                        }, {}, offlineProofDeadlineMs=if(slowEmulator)5_000L else null)
                    }
                    capture!!.requestFrame({ placement ->
                        try {
                            // The ready pair belongs to this callback until
                            // draw consumes it. A premature request cannot
                            // attach another producer or steal its callback.
                            assertTrue(runCatching {
                                capture!!.requestFrame({ error("Unexpected overlapping capture") },
                                    { error("Unexpected overlapping callback") })
                            }.exceptionOrNull() is IllegalStateException)
                            if (discard) capture!!.discard() else capture!!.draw(placement)
                            assertTrue(runCatching { capture!!.draw(placement) }
                                .exceptionOrNull() is IllegalStateException)
                            if (!discard)
                                GLES20.glReadPixels(0, 0, 64, 64, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                            check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
                            done.countDown()
                        } catch (failure: Exception) { failed(failure) }
                    }, ::failed)
                } catch (failure: Exception) { failed(failure) }
            }
            assertTrue("No GPU Cast test frame", done.await(if(slowEmulator)25L else 10L, TimeUnit.SECONDS))
            error.get()?.let { throw AssertionError("GPU Cast capture failed", it) }
            return pixels
        }

        fun assertPixel(pixels: ByteBuffer, x: Int, y: Int, vararg expected: Int) {
            val start = ((63 - y) * 64 + x) * 4
            val actual = expected.indices.map { pixels.get(start + it).toInt() and 255 }
            if (expected.indices.any { kotlin.math.abs(expected[it] - actual[it]) > 4 }) {
                // Field diagnostics keep the pixel requirement exact and reveal a displaced layer.
                val points = (0 until 64 * 64).filter { (pixels.get(it * 4 + 1).toInt() and 255) > 40 }
                val bounds = if (points.isEmpty()) "absent" else {
                    val xs = points.minOf { it % 64 }..points.maxOf { it % 64 }
                    val ys = points.minOf { 63 - it / 64 }..points.maxOf { 63 - it / 64 }
                    "x=$xs y=$ys"
                }
                throw AssertionError("At ($x,$y) expected ${expected.toList()}, got $actual. Overlay $bounds")
            }
        }

        try {
            instrumentation.runOnMainSync {
                if(nested) {child=RenderNode("PitwallNestedRevisionProof").apply{setPosition(0,0,64,64)};recordChild(false)}
                if(production){app=AppState(activity,appScope,"PitwallOfflineProof","0"){}.apply{
                    settings.updateDecoderMode(DecoderMode.SINGLE)
                    installOfflineHudProof(checkNotNull(timing),8_000L,640f,400f)
                    installOfflineHudProofCaptions(checkNotNull(cueFixture).player)
                }}
                val view = ComposeView(activity).apply {
                    setContent {
                        if(production){AppTheme { CompositionLocalProvider(LocalHudProofFlagAlpha provides flagAlpha,LocalHudProofTileFocus provides focusProof,LocalHudProofTilePainter provides painterProof){
                            Box(Modifier.fillMaxSize()){
                                ViewerLayers(checkNotNull(app),640f,400f,Modifier,0f,0f,0,0,
                                    emptyList(),false,true,overlay,true,ownership)
                                // A focus sink outside the captured scene avoids
                                // root clearFocus automatically refocusing a child.
                                Box(Modifier.size(1.dp).focusRequester(awayFocus)
                                    .onFocusChanged{awayFocused.set(it.isFocused)}.focusable())
                            }
                            SideEffect{firstOverlay.countDown()}
                        }}}else Canvas(Modifier.fillMaxSize().recordBakedCastOverlay(overlay, showOnSender = !moved.value)) {
                            val isMoved = moved.value
                            if(nested) drawContext.canvas.nativeCanvas.drawRenderNode(checkNotNull(child))
                            else drawRect(androidx.compose.ui.graphics.Color.Green.copy(alpha = 0.5f),
                                topLeft = Offset(size.width * if (isMoved) 0.5f else 0.25f,
                                    size.height * if (isMoved) 0.5625f else 0.125f),
                                size = Size(size.width * 0.25f, size.height * 0.25f))
                            if (isMoved) nextOverlay.countDown() else firstOverlay.countDown()
                        }
                    }
                }
                if(production)productionView=view
                activity.root.addView(view, FrameLayout.LayoutParams(if(production)640 else 64,if(production)400 else 64))
            }
            assertTrue(firstOverlay.await(10, TimeUnit.SECONDS))
            if (discardFirst) read(discard = true)
            if(production){
                // Await actual complete production descendants, not a synthetic
                // registry or a timer that assumes the surface has drawn.
                fun awaitRevision(previous:BakedOverlayRevision?=null,label:String="initial or recovery"):BakedOverlayRevision {
                    val deadline=android.os.SystemClock.uptimeMillis()+15_000L
                    var candidate:BakedOverlayRevision?=null
                    var stable=0
                    while(android.os.SystemClock.uptimeMillis()<deadline){
                        var value:BakedOverlayRevision?=null
                        instrumentation.runOnMainSync{value=overlay.reusableRevision()}
                        if(value!=null&&value!=previous){
                            stable=if(value==candidate)stable+1 else 1
                            candidate=value
                            if(stable>=4)return checkNotNull(value)
                        }else{candidate=null;stable=0}
                        android.os.SystemClock.sleep(40)
                    }
                    var diagnostic=""
                    instrumentation.runOnMainSync{diagnostic=overlay.captureReadiness()}
                    error("Actual ViewerLayers never sealed a stable required map/tower revision after $label: $diagnostic")
                }
                fun same(a:ByteBuffer,b:ByteBuffer):Boolean=(0 until a.capacity()).all{
                    kotlin.math.abs((a.get(it).toInt() and 255)-(b.get(it).toInt() and 255))<=2
                }
                val initialRevision=awaitRevision()
                val initial=read()
                val firstCapture=checkNotNull(capture)
                val firstSubmit=firstCapture.overlaySubmitCount
                val firstLatch=firstCapture.overlayLatchCount
                val firstVideo=firstCapture.videoLatchCount
                repeat(3){assertTrue("Unchanged HUD pixel drift",same(initial,read()))}
                assertTrue("No actual ViewerLayers reuse",firstCapture.overlayReuseCount>0)
                assertEquals(firstSubmit,firstCapture.overlaySubmitCount)
                assertEquals(firstLatch,firstCapture.overlayLatchCount)
                assertEquals(firstVideo+3,firstCapture.videoLatchCount)
                videoColor.set(Color.MAGENTA)
                assertFalse("Fresh video was not latched during unchanged HUD reuse",same(initial,read()))
                assertEquals(firstSubmit,firstCapture.overlaySubmitCount)
                videoColor.set(Color.RED)
                assertTrue("Reused vs new capture differ",same(initial,read(forceFresh=true)))
                instrumentation.runOnMainSync{app!!.installOfflineHudProof(checkNotNull(timing),8_000L,640f,400f,opacity=0.25f)}
                val changedRevision=awaitRevision(initialRevision)
                val changed=read()
                assertFalse("Same-clock opacity change did not change pixels",same(initial,changed))
                assertTrue("Changed capture vs fresh differ",same(changed,read(forceFresh=true)))
                instrumentation.runOnMainSync{
                    app!!.updateOfflineHudProofClock(25_000L)
                    // A seek invalidates the sampled tower/clock immediately,
                    // even before the next Compose or asynchronous worker tick.
                    assertNull("Old overlay epoch remains reusable after seek",overlay.reusableRevision())
                }
                awaitRevision(changedRevision)
                val movedPixels=read()
                assertFalse("Actual timing seek did not change pixels",same(changed,movedPixels))
                val freshSeek=read(forceFresh=true)
                val mismatched=(0 until movedPixels.capacity()).count{
                    kotlin.math.abs((movedPixels.get(it).toInt() and 255)-(freshSeek.get(it).toInt() and 255))>2
                }
                assertEquals("Seek capture vs fresh differ: mismatched channels",0,mismatched)
                var revision=awaitRevision()
                var prior=movedPixels
                fun diff(a:ByteBuffer,b:ByteBuffer):String {
                    var count=0;var maxDelta=0;var left=64;var top=64;var right=-1;var bottom=-1
                    for(pixel in 0 until 64*64){
                        val delta=(0..3).maxOf{c->kotlin.math.abs((a.get(pixel*4+c).toInt() and 255)-(b.get(pixel*4+c).toInt() and 255))}
                        maxDelta=maxOf(maxDelta,delta)
                        if(delta>2){count++;left=minOf(left,pixel%64);right=maxOf(right,pixel%64);top=minOf(top,63-pixel/64);bottom=maxOf(bottom,63-pixel/64)}
                    }
                    return "pixels=$count maxDelta=$maxDelta bounds=$left,$top-$right,$bottom"
                }
                fun markers(b:ByteBuffer):String {
                    fun marker(cyan:Boolean):String {
                        val hits=(0 until 64*64).filter { pixel ->
                            val r=b.get(pixel*4).toInt() and 255;val g=b.get(pixel*4+1).toInt() and 255;val bl=b.get(pixel*4+2).toInt() and 255
                            if(cyan) r<100&&g>130&&bl>130 else r>130&&g>130&&bl<100
                        }
                        return "${hits.size}:${hits.take(40).joinToString(";"){"${it%64},${63-it/64}"}}"
                    }
                    return "cyan=${marker(true)} yellow=${marker(false)}"
                }
                fun changed(label:String,requirePixels:Boolean=true,update:()->Unit){
                    instrumentation.runOnMainSync{painterTrace.clear();update()}
                    val previousRevision=revision
                    revision=awaitRevision(revision,label)
                    val actual=read()
                    val retainedSubmits=checkNotNull(capture).overlaySubmitCount
                    val retainedReuses=checkNotNull(capture).overlayReuseCount
                    val fresh=read(forceFresh=true)
                    if(requirePixels&&same(prior,actual)||!same(actual,fresh)){
                        var initialTrace=""
                        var oldRecordings=0L
                        instrumentation.runOnMainSync{
                            initialTrace=painterTrace.joinToString("|")
                            painterTrace.clear()
                            oldRecordings=overlay.recordingCountForProof()
                            overlay.requestRecording()
                        }
                        val deadline=android.os.SystemClock.uptimeMillis()+3_000L
                        var observedRecordings=oldRecordings
                        while(android.os.SystemClock.uptimeMillis()<deadline&&observedRecordings==oldRecordings){
                            instrumentation.runOnMainSync{observedRecordings=overlay.recordingCountForProof()}
                            if(observedRecordings==oldRecordings)android.os.SystemClock.sleep(40)
                        }
                        val rootFresh=read(forceFresh=true)
                        var newTrace=""
                        instrumentation.runOnMainSync{newTrace=painterTrace.joinToString("|")+
                            "|readiness="+overlay.captureReadiness()}
                        val message="$label retainedDiff=${diff(prior,actual)} forcedDiff=${diff(prior,fresh)} retainedVsForced=${diff(actual,fresh)} rootFreshDiff=${diff(prior,rootFresh)} "+
                            "submits=$retainedSubmits reuses=$retainedReuses rootRecordings=$oldRecordings->$observedRecordings revisions=$previousRevision->$revision "+
                            "markersBefore=${markers(prior)} retained=${markers(actual)} forced=${markers(fresh)} rootFresh=${markers(rootFresh)}"
                        android.util.Log.e("PitwallPainterProof",message)
                        android.util.Log.e("PitwallPainterProof","initialTrace=$initialTrace")
                        android.util.Log.e("PitwallPainterProof","rootRefreshTrace=$newTrace")
                        throw AssertionError(message+" initialTrace=$initialTrace rootRefreshTrace=$newTrace")
                    }
                    prior=actual
                }
                val current=checkNotNull(timing)
                changed("same-clock caption cue") {checkNotNull(cueFixture).publish("Offline caption one")}
                changed("same-clock caption appearance") {app!!.installOfflineHudProofCaptions(cueFixture!!.player,CaptionAppearance(180,90))}
                changed("caption clear") {cueFixture!!.publish("")}
                changed("tower font and opacity") {app!!.installOfflineHudProof(current,25_000L,640f,400f,opacity=.25f,towerAlpha=.5f,towerScale=1.3f)}
                changed("panel resize/rotation") {app!!.installOfflineHudProof(current,25_000L,640f,400f,opacity=.25f,mapFraction=.45f,rotation=18f)}
                changed("edge map") {app!!.installOfflineHudProof(current,25_000L,640f,400f,mode=MapMode.EDGE)}
                changed("pit map") {app!!.installOfflineHudProof(current,25_000L,640f,400f,mode=MapMode.PIT)}
                changed("pit travel direction") {app!!.pitCircleFlipped=!app!!.pitCircleFlipped}
                changed("pit gap selection") {app!!.pitGapsToLeader=!app!!.pitGapsToLeader}
                changed("visibility") {app!!.installOfflineHudProof(current,25_000L,640f,400f,mode=MapMode.OFF,withTower=true)}
                val ending=offlineHudTiming(fixtureFlags=TrackFlags(emptyList(),listOf(0L to 4),safetyCarIn=listOf(1L)))
                changed("flag publication") {app!!.installOfflineHudProof(ending,25_000L,640f,400f)}
                changed("same-clock ending pulse") {flagAlpha.floatValue=.9f}
                changed("source replacement",requirePixels=false) {app!!.installOfflineHudProof(offlineHudTiming(),25_000L,640f,400f)}
                // Unknown cue ownership must allow a real fresh draw, never reuse.
                val unknownBitmap=android.graphics.Bitmap.createBitmap(16,16,android.graphics.Bitmap.Config.ARGB_8888).apply{eraseColor(Color.GREEN)}
                instrumentation.runOnMainSync{cueFixture!!.publishCue(Cue.Builder().setBitmap(unknownBitmap).setPosition(.5f).setLine(.5f,Cue.LINE_TYPE_FRACTION).setSize(.2f).build())}
                val unknownDeadline=android.os.SystemClock.uptimeMillis()+5_000
                var unknown=false
                while(android.os.SystemClock.uptimeMillis()<unknownDeadline&&!unknown){
                    instrumentation.runOnMainSync{unknown=overlay.reusableRevision()==null}
                    if(!unknown)android.os.SystemClock.sleep(40)
                }
                assertTrue("Mutable bitmap cue was certified",unknown)
                val unsupported=read();assertTrue("Unowned cue fresh parity",same(unsupported,read(forceFresh=true)))
                instrumentation.runOnMainSync{cueFixture!!.publish("")}
                revision=awaitRevision()
                unknownBitmap.recycle()
                prior=read(forceFresh=true)
                // Change a real tower field without advancing the media clock.
                changed("same-clock actual tower speed and gear") {
                    val session=checkNotNull(app!!.timing)
                    session.speeds=session.speeds.toMutableMap().apply{
                        put("1",SpeedLog(longArrayOf(0L,26_000L),shortArrayOf(119,119),2,shortArrayOf(3,3)))
                    }
                }
                // Stop unrelated AppState work before installing the offline feed.
                // It owns a real, unprepared FeedPlayer; the video texture in this
                // test remains the clear synthetic surface above.
                val tile=instrumentation.runOnMainSync {
                    appScope.cancel()
                }.let {
                    val result=AtomicReference<Tile>()
                    instrumentation.runOnMainSync {
                        val feed=FeedPlayer(activity,PlayInfo("https://offline.invalid/hud.mpd",null,"DASH"),
                            "","","PitwallOfflineProof",false,false,"en",startWithVideo=false,offlineHudProof=true)
                        offlineFeed=feed
                        result.set(Tile(991,0L,Channel("Offline driver one",1,racingNumber=1,driverName="Driver One"),feed).apply{
                            x=40f;y=120f;w=560f;h=280f;z=1f
                        })
                    }
                    checkNotNull(result.get())
                }
                changed("actual onboard badge and tile") {
                    OnboardMetric.entries.forEach{app!!.settings.updateOnboardMetric(it,true)}
                    app!!.tiles.add(tile)
                }
                changed("same-clock onboard driver change") {
                    tile.channel=tile.channel.copy(title="Offline driver two",racingNumber=2,driverName="Driver Two")
                }
                changed("tile header and chrome") {app!!.showChrome()}
                changed("tile pin indication") {tile.pinned=true}
                // The actual header's keyboard focus and state layer must
                // participate in the same complete vector, not root-only reuse.
                instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_TAB)
                revision=awaitRevision(label="keyboard TAB")
                prior=read(forceFresh=true)
                // TAB may already land on the header, depending on device focus
                // traversal. Do not mistake a repeated focus request for a change.
                if(tileFocused.get()){
                    changed("clear actual tile header focus",requirePixels=false){check(awayFocus.requestFocus())}
                    assertTrue("Alternate target never gained focus",awayFocused.get())
                    assertFalse("Header focus was not cleared",tileFocused.get())
                }
                changed("actual tile header focus",requirePixels=false){tileFocus.requestFocus()}
                assertTrue("Header never acquired actual keyboard focus",tileFocused.get())
                // Check the reverse retained-layer transform as well.
                changed("actual tile header focus release",requirePixels=false){check(awayFocus.requestFocus())}
                assertTrue("Alternate target never gained focus",awayFocused.get())
                assertFalse("Header retained focus",tileFocused.get())
                // Use coincident, distinguishable real header and badge painters.
                // At 64x64, loosely overlapping transparent header edges can
                // legitimately collapse to identical quantized output pixels.
                changed("first marked header") {
                    tile.channel=tile.channel.copy(teamColor=Color.CYAN)
                    tile.hasLayoutSlot=true
                    app!!.showChrome()
                }
                fun requireMarker(pixels:ByteBuffer,cyan:Boolean,label:String){
                    // Center of the actual Row's 40x40-pixel marker, mapped
                    // into 64x64 output (GL readback is bottom-up).
                    val x=((tile.x+20f)*64f/640f).toInt()
                    val y=((tile.y+20f)*64f/400f).toInt()
                    val colors=mutableListOf<List<Int>>()
                    for(dy in -1..1)for(dx in -1..1){
                        val index=((63-y-dy)*64+x+dx)*4
                        colors.add((0..2).map{pixels.get(index+it).toInt() and 255})
                    }
                    var trace=emptyList<String>()
                    instrumentation.runOnMainSync{trace=painterTrace.toList()}
                    assertTrue("$label must show the actual solid ${if(cyan)"cyan" else "yellow"} header marker at $x,$y, got $colors; trace=$trace",
                        colors.any{(r,g,b)->if(cyan)r<60&&g>190&&b>190 else r>190&&g>190&&b<60})
                }
                requireMarker(prior,true,"First header")
                val second=Tile(992,0L,Channel("Offline driver three",3,racingNumber=3,
                    driverName="Driver Three",teamColor=Color.YELLOW),checkNotNull(offlineFeed)).apply{
                    x=tile.x;y=tile.y;w=tile.w;h=tile.h;z=2f
                    hasLayoutSlot=true
                }
                changed("second overlapping tile"){
                    assertTrue("Chrome must remain visible during the painter-order oracle",app!!.chromeVisible)
                    assertTrue("Header fixtures must genuinely overlap",tile.x==second.x&&tile.y==second.y&&tile.w==second.w)
                    app!!.tiles.add(second)
                }
                instrumentation.runOnMainSync{
                    assertTrue("Fixture must exercise both actual header layouts and draws, not invisible placeholders; layout=$headerLayouts draw=$headerDraws",
                        setOf(991,992).all{it in headerLayouts&&it in headerDraws})
                    // The synthetic clear video source is owned by the
                    // capture fixture, even when local playback would be
                    // classified as pending without a local decoder.
                    assertTrue("Fixture must exercise local-pending/capture distinction", app!!.awaitingLocalMultiview)
                }
                val secondOnTop=prior
                requireMarker(secondOnTop,false,"Second header on top")
                changed("tile painter order"){
                    assertTrue("Both actual headers must be visible",app!!.chromeVisible)
                    tile.z=3f
                }
                requireMarker(prior,true,"First header on top")
                // Restore the original painter order and require the exact
                // same output, with the usual fresh-capture parity check.
                changed("reverse tile painter order"){tile.z=1f}
                requireMarker(prior,false,"Restored second header")
                assertTrue("Restored painter order must restore marked pixels",same(secondOnTop,prior))
                changed("remove overlapping tile"){app!!.tiles.remove(second)}
                changed("thermal hold message") {tile.coolingOff=true}
                changed("decoder hold message") {tile.coolingOff=false;tile.heldForDecoder=true}
                changed("speed hold message") {tile.heldForDecoder=false;tile.heldForSpeed=true}
                changed("feed problem") {tile.heldForSpeed=false;offlineFeed!!.publishOfflineHudProofVisual("Offline","Synthetic clear proof error")}
                changed("statistics text") {app!!.settings.updateShowStats(true);offlineFeed!!.publishOfflineHudProofVisual("Updated proof status")}
                changed("tile movement and clipping") {tile.x=80f;tile.y=155f;tile.w=460f}
                instrumentation.runOnMainSync{offlineFeed!!.publishOfflineHudProofVisual("Waiting",waiting=true)}
                val waitingDeadline=android.os.SystemClock.uptimeMillis()+6_000L
                var freshOnly=false
                while(android.os.SystemClock.uptimeMillis()<waitingDeadline){
                    instrumentation.runOnMainSync{freshOnly=overlay.reusableRevision()==null}
                    if(freshOnly)break
                    android.os.SystemClock.sleep(60)
                }
                assertTrue("Live buffer indication must submit fresh",freshOnly)
                read(forceFresh=true);read()
                instrumentation.runOnMainSync{offlineFeed!!.publishOfflineHudProofVisual("Ready")}
                revision=awaitRevision()
                assertEquals(0L,checkNotNull(capture).captureFailureCount)
                read(forceFresh=true)
                instrumentation.runOnMainSync{overlay.rejectRecordingForProof(true)}
                val rejectionDeadline=android.os.SystemClock.uptimeMillis()+5_000L
                var rejected=false
                while(android.os.SystemClock.uptimeMillis()<rejectionDeadline){
                    instrumentation.runOnMainSync{rejected=!overlay.hasRecordedFrame()&&overlay.reusableRevision()==null}
                    if(rejected)break
                    android.os.SystemClock.sleep(40)
                }
                assertTrue("Interrupted actual recording cannot remain reusable",rejected)
                instrumentation.runOnMainSync{overlay.rejectRecordingForProof(false)}
                revision=awaitRevision(revision)
                assertTrue("Recovered recording differs from fresh",same(read(),read(forceFresh=true)))
                val view=checkNotNull(productionView)
                instrumentation.runOnMainSync{
                    activity.root.removeView(view);view.disposeComposition()
                    assertFalse(overlay.hasRecordedFrame());assertTrue(overlay.reusableRevision()==null)
                    activity.root.addView(view,FrameLayout.LayoutParams(640,400))
                }
                awaitRevision(revision)
                assertTrue("Detached/recreated scene differs from fresh",same(read(),read(forceFresh=true)))
                assertEquals(0L,checkNotNull(capture).captureFailureCount)
                return
            }
            val first = read()
            assertPixel(first, 5, 5, 20, 30, 40)
            assertPixel(first, 36, 18, 0, 0, 255)
            assertPixel(first, 36, 30, 255, 0, 0)
            assertPixel(first, 20, 20, 127, 128, 0)
            assertPixel(first, 20, 10, 10, 143, 20)
            repeat(3) {
                instrumentation.waitForIdleSync()
                val reused = read()
                assertPixel(reused, 20, 20, 127, 128, 0)
                assertPixel(reused, 20, 10, 10, 143, 20)
            }
            assertTrue("Completed unchanged overlay was not reused", capture!!.overlayReuseCount >= 1L)
            if(nested) {
                instrumentation.runOnMainSync {
                    val before=checkNotNull(overlay.reusableRevision())
                    recordChild(true)
                    val after=checkNotNull(overlay.reusableRevision())
                    assertEquals(before.root,after.root)
                    assertTrue(before!=after)
                    childKnown=false
                    assertTrue(overlay.reusableRevision()==null)
                    childKnown=true
                }
            } else {
                instrumentation.runOnMainSync { moved.value = true }
                assertTrue(nextOverlay.await(10, TimeUnit.SECONDS))
            }
            val next = read()
            assertPixel(next, 20, 20, 255, 0, 0)
            assertPixel(next, 40, 42, 127, 128, 0)
        } finally {
            val closed = CountDownLatch(1)
            gl.post {
                try {
                    capture?.close()
                    EGL14.eglMakeCurrent(egl, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(egl, surface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(egl, context)
                    EGL14.eglTerminate(egl)
                } finally { closed.countDown(); thread.quitSafely() }
            }
            closed.await(5, TimeUnit.SECONDS)
            instrumentation.runOnMainSync {
                try {
                    appScope.cancel();app?.tiles?.clear();offlineFeed?.release()
                    app?.close()
                } finally {
                    restorePreferences?.apply()
                    activity.finish()
                }
            }
        }
    }
}

/** In-process synthetic Player cue publication; no media/network/DRM access.
 * The real ComposedCaptionOverlay installs and removes its real listener. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class OfflineHudCuePlayer {
    private val listeners=LinkedHashSet<Player.Listener>()
    private var group=CueGroup(emptyList(),0L)
    val player:Player=java.lang.reflect.Proxy.newProxyInstance(Player::class.java.classLoader,
        arrayOf(Player::class.java)){self,method,args->
        when(method.name){
            "getCurrentCues"->group
            "addListener"->{listeners.add(args!![0] as Player.Listener);null}
            "removeListener"->{listeners.remove(args!![0] as Player.Listener);null}
            "equals"->self===args?.get(0)
            "hashCode"->System.identityHashCode(self)
            "toString"->"OfflineHudCuePlayer"
            else->error("Unexpected offline cue Player call: "+method.name)
        }
    } as Player
    fun publish(text:String){group=CueGroup(if(text.isEmpty())emptyList()else listOf(Cue.Builder().setText(text).build()),0L);notifyCues()}
    fun publishCue(cue:Cue){group=CueGroup(listOf(cue),0L);notifyCues()}
    private fun notifyCues(){listeners.toList().forEach{it.onCues(group)}}
}
