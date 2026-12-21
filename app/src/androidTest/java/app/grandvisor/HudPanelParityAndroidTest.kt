package app.grandvisor

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Actual clear production map/tower painters, embedded hardware surfaces
 * and window input. Screen readback exists ONLY in this synthetic offline
 * instrumentation fixture; never on an entitled or protected video surface. */
@RunWith(AndroidJUnit4::class)
class HudPanelParityAndroidTest {
    private enum class Host { CONTROL, RAW, COMBINED_RAW, HWUI, COMBINED_HWUI }
    private data class Fixture(val epoch:Int,val host:Host,val map:MapMode,val alpha:Float,
        val both:Boolean=false,val ending:Boolean=false,val overlap:Boolean=false,
        val time:Long=8_000L,val width:Int=440,val height:Int=300,val interactive:Boolean=false)

    private class Harness:AutoCloseable {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val activity=instrumentation.startActivitySync(Intent(instrumentation.targetContext,
            SingleDecoderSceneTestActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val baseline=HudRawSurfaceAdmission.count()
        val current=mutableStateOf(Fixture(0,Host.CONTROL,MapMode.TRACK,1f))
        val pulse=mutableFloatStateOf(.35f)
        // Independent clock revision: advance/seek the existing painters
        // without changing the keyed host, surface, or Activity.
        private val liveTime=mutableLongStateOf(8_000L)
        val selected=java.util.concurrent.atomic.AtomicReference<String?>()
        val held=java.util.concurrent.atomic.AtomicReference<String?>()
        val target=java.util.concurrent.atomic.AtomicReference<Pair<String,Offset>?>()
        val drawnEpoch=java.util.concurrent.atomic.AtomicInteger(-1)
        val focus=FocusRequester()
        private val inputManager=java.util.concurrent.atomic.AtomicReference<InputModeManager?>()
        val mapFocused=java.util.concurrent.atomic.AtomicBoolean(false)
        val towerIdle=java.util.concurrent.atomic.AtomicBoolean(false)
        val timing=offlineHudTiming()
        private val old=listOf(OverlayAtlasExperiment.rawSurface,OverlayAtlasExperiment.completeRawMap,
            OverlayAtlasExperiment.completeRawTower,OverlayAtlasExperiment.recording,OverlayAtlasExperiment.requested,
            OverlayAtlasExperiment.instancing,OverlayAtlasExperiment.damage)
        lateinit var view:ComposeView
        var epoch=0
        init {
            instrumentation.runOnMainSync{
                view=ComposeView(activity).apply{
                    setContent { AppTheme {
                        val manager=LocalInputModeManager.current
                        SideEffect{inputManager.set(manager)}
                        val f=current.value
                        key(f.epoch) {
                            val renderTime=liveTime.longValue
                            CompositionLocalProvider(LocalHudProofFlagAlpha provides pulse){
                                Box(Modifier.fillMaxSize().background(Color.Black).drawWithContent{drawContent(); drawnEpoch.set(f.epoch)}){
                                    val content:@Composable ()->Unit={
                                        val map:@Composable (Modifier)->Unit={modifier->
                                            BoxWithConstraints(modifier){
                                                if(f.map!=MapMode.OFF){
                                                    val d=LocalDensity.current
                                                    val w=with(d){maxWidth.toPx()};val h=with(d){maxHeight.toPx()}
                                                    val backend=if(f.host==Host.RAW||f.host==Host.COMBINED_RAW)OverlayRendererMode.GLES else OverlayRendererMode.COMPOSE
                                                    val cars=remember(renderTime){timing.tracks.entries.mapNotNull{(n,tr)->
                                                        tr.at(renderTime)?.let{(x,y)->Car(n,x,y,LapState.PUSH)}
                                                    }}
                                                    val flags=FlagPicture(if(f.ending)TrackCondition.SAFETY_CAR_ENDING else TrackCondition.CLEAR,mapOf(2 to 2))
                                                    val targets:(@Composable (List<Pair<String,Offset>>)->Unit)?=if(f.interactive)
                                                        ({points->
                                                            val point=points.firstOrNull{(n,p)->p.x>=20f&&p.x<=w-20f&&p.y>=20f&&p.y<=h-20f&&
                                                                points.none{(other,q)->other!=n&&abs(q.x-p.x)<=40f&&abs(q.y-p.y)<=40f}}
                                                            SideEffect{target.set(point)}
                                                            DriverFocusTargets(points,20f,{selected.set(it)},{held.set(it)},focus,point?.first){mapFocused.set(it)}
                                                        }) else null
                                                    // The raw candidate deliberately returns to control for independently
                                                    // drawn controls/focus. HWUI retains real interaction in its host.
                                                    val mode=hudPanelMode(backend,f.alpha,f.interactive)
                                                    when(f.map){
                                                        MapMode.TRACK->TrackDrawingContent(timing,w,h,0f,f.alpha,5f,8f,renderTime,cars,
                                                            null,flags,leader="1",rendererMode=mode,targets=targets)
                                                        MapMode.EDGE->EdgeDrawingContent(timing,w,h,if(f.interactive) 60f else 26f,8f,f.alpha,renderTime,cars,
                                                            null,flags,leader="1",dotSizeDp=5f,labelSizeSp=8f,rendererMode=mode,targets=targets)
                                                        MapMode.PIT->{
                                                            val data=PitCircleData(85_000L,cars.filter{it.number!="3"}.mapIndexed{i,c->
                                                                OnCircle(c,(i/21f+.01f).mod(1f),i.toFloat())
                                                            },mapOf("3" to .1f),cars.associate{it.number to "+0.321"},
                                                                "1",.35f,"4" to 500L,1f,.1f,.2f,listOf(1 to .2f,2 to .6f),
                                                                15,3,22_000L,2,true,false,flags.track)
                                                            PitCircleDrawing(timing,data,w,h,Offset(w/2,h/2),
                                                                (minOf(w,h)/2-40f).coerceAtLeast(5f),f.alpha,mode,renderTime){
                                                                points->targets?.invoke(points)
                                                            }
                                                        }
                                                        MapMode.OFF->Unit
                                                    }
                                                }
                                            }
                                        }
                                        val tower:@Composable (Modifier)->Unit={modifier->
                                            Box(modifier){
                                                val sample=remember(renderTime){OverlayTowerSampler(timing).sample(renderTime)}
                                                val backend=if(f.host==Host.RAW||f.host==Host.COMBINED_RAW)OverlayRendererMode.GLES else OverlayRendererMode.COMPOSE
                                                TimingTowerContents(timing.drivers,timing.isRace,sample.rows,sample.header,sample.tyres,sample.speeds,
                                                    "1","km/h",false,normalizedSectors=sample.normalizedSectors,
                                                    rendererMode=backend,sampleMediaTimeMs=renderTime,proofScrollIdle={towerIdle.set(it)}){selected.set(it)}
                                            }
                                        }
                                        if(f.both&&f.overlap){
                                            Box(Modifier.fillMaxSize()){
                                                map(Modifier.fillMaxSize())
                                                tower(Modifier.fillMaxSize().padding(start=30.dp))
                                            }
                                        }else if(f.both){
                                            Row(Modifier.fillMaxSize()){
                                                val mm=Modifier.weight(1.25f).fillMaxHeight()
                                                val tm=Modifier.weight(1f).fillMaxHeight()
                                                if(f.host==Host.HWUI){HudPanelSurface(mm,true){map(Modifier.fillMaxSize())}
                                                    HudPanelSurface(tm,true){tower(Modifier.fillMaxSize())}}
                                                else {map(mm);tower(tm)}
                                            }
                                        }else if(f.host==Host.HWUI)HudPanelSurface(Modifier.fillMaxSize(),true){map(Modifier.fillMaxSize())}
                                        else map(Modifier.fillMaxSize())
                                    }
                                    when(f.host){
                                        Host.COMBINED_RAW->HudCombinedRawSurface(Modifier.fillMaxSize(),content)
                                        Host.COMBINED_HWUI->HudPanelSurface(Modifier.fillMaxSize(),true,content)
                                        else->content()
                                    }
                                }
                            }
                        }
                    }}
                }
                activity.root.addView(view,FrameLayout.LayoutParams(current.value.width,current.value.height))
            }
        }
        private fun <T> main(block:()->T):T {
            val result=java.util.concurrent.atomic.AtomicReference<T>()
            instrumentation.runOnMainSync{result.set(block())}
            return result.get()
        }
        private fun allViews(root:View):List<View> = buildList {
            add(root)
            if(root is ViewGroup)for(i in 0 until root.childCount)addAll(allViews(root.getChildAt(i)))
        }
        fun rawCount()=main{allViews(view).filterIsInstance<OverlayRawMarkerView>().count{it.presented&&it.rawRole.endsWith("-full-raw")}}
        fun hwuiCount()=main{allViews(view).filterIsInstance<HudPanelSurfaceView>().count{it.active}}
        fun rawHosts()=main{allViews(view).filterIsInstance<OverlayRawMarkerView>().size}
        fun await(label:String,condition:()->Boolean){
            val deadline=SystemClock.uptimeMillis()+12_000
            while(SystemClock.uptimeMillis()<deadline){
                if(condition()){instrumentation.waitForIdleSync();SystemClock.sleep(200);return}
                SystemClock.sleep(35)
            }
            val hostStates=main{allViews(view).filterIsInstance<HudPanelSurfaceView>().map{it.proofState()}}
            error("Timed out: $label raw=${rawCount()} hwui=${hwuiCount()} drawnEpoch=${drawnEpoch.get()} expectedEpoch=$epoch hosts=$hostStates admission=${HudRawSurfaceAdmission.count()}")
        }
        fun set(f:Fixture,raw:Int,hwui:Int){
            main{
                OverlayAtlasExperiment.rawSurface=f.host==Host.RAW||f.host==Host.COMBINED_RAW
                OverlayAtlasExperiment.completeRawMap=OverlayAtlasExperiment.rawSurface
                OverlayAtlasExperiment.completeRawTower=OverlayAtlasExperiment.rawSurface
                OverlayAtlasExperiment.recording=true
                OverlayAtlasExperiment.requested=false
                OverlayAtlasExperiment.instancing=false
                OverlayAtlasExperiment.damage=false
                view.layoutParams=FrameLayout.LayoutParams(f.width,f.height)
                target.set(null)
                liveTime.longValue=f.time
                current.value=f.copy(epoch=++epoch)
            }
            await("panel activation ${f.host}/${f.map}/${f.alpha}"){rawCount()==raw&&hwuiCount()==hwui&&
                main{view.width==f.width&&view.height==f.height}&&drawnEpoch.get()==epoch&&
                (raw>0||rawHosts()==0)}
        }
        fun picture():IntArray {
            val bounds=main{val xy=IntArray(2);view.getLocationOnScreen(xy);intArrayOf(xy[0],xy[1],view.width,view.height)}
            val bitmap=checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try{
                check(bounds[0]>=0&&bounds[1]>=0&&bounds[0]+bounds[2]<=bitmap.width&&bounds[1]+bounds[3]<=bitmap.height)
                return IntArray(bounds[2]*bounds[3]).also{bitmap.getPixels(it,0,bounds[2],bounds[0],bounds[1],bounds[2],bounds[3])}
            }finally{bitmap.recycle()}
        }
        fun advanceAndObserve(time:Long,prior:IntArray,correct:(IntArray)->Boolean):Pair<IntArray,Long>{
            val start=SystemClock.elapsedRealtime()
            main{liveTime.longValue=time}
            val deadline=start+12_000L
            while(SystemClock.elapsedRealtime()<deadline){
                val currentPicture=picture()
                if(!prior.contentEquals(currentPicture)&&correct(currentPicture))return currentPicture to (SystemClock.elapsedRealtime()-start)
                SystemClock.sleep(35)
            }
            error("No correct changed pixels after clock revision")
        }
        fun alpha(value:Float){main{pulse.floatValue=value};SystemClock.sleep(400)}
        fun touch(x:Float,y:Float,long:Boolean=false,endY:Float=y){
            val xy=main{IntArray(2).also{view.getLocationOnScreen(it)}}
            val down=SystemClock.uptimeMillis()
            fun event(action:Int,px:Float,py:Float){
                val e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,xy[0]+px,xy[1]+py,0)
                e.source=InputDevice.SOURCE_TOUCHSCREEN
                try{assertTrue(instrumentation.uiAutomation.injectInputEvent(e,true))}finally{e.recycle()}
            }
            event(MotionEvent.ACTION_DOWN,x,y)
            if(long)SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout()+150L)
            if(endY!=y)repeat(10){i->SystemClock.sleep(16);event(MotionEvent.ACTION_MOVE,x,y+(endY-y)*(i+1)/10)}
            event(MotionEvent.ACTION_UP,x,endY)
            instrumentation.waitForIdleSync()
        }
        fun focusMap(){
            instrumentation.setInTouchMode(false)
            instrumentation.waitForIdleSync()
            main{
                checkNotNull(inputManager.get()).requestInputMode(InputMode.Keyboard)
                focus.requestFocus()
            }
            instrumentation.waitForIdleSync()
            await("actual map target focus"){mapFocused.get()}
        }
        fun key(code:Int){
            val down=SystemClock.uptimeMillis()
            for(action in listOf(KeyEvent.ACTION_DOWN,KeyEvent.ACTION_UP)){
                val event=KeyEvent(down,SystemClock.uptimeMillis(),action,code,0,0,
                    android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,0,0,InputDevice.SOURCE_DPAD)
                assertTrue("remote input injection",instrumentation.uiAutomation.injectInputEvent(event,true))
            }
            instrumentation.waitForIdleSync()
        }
        override fun close(){
            main{
                activity.root.removeView(view)
                OverlayAtlasExperiment.rawSurface=old[0];OverlayAtlasExperiment.completeRawMap=old[1]
                OverlayAtlasExperiment.completeRawTower=old[2];OverlayAtlasExperiment.recording=old[3]
                OverlayAtlasExperiment.requested=old[4];OverlayAtlasExperiment.instancing=old[5];OverlayAtlasExperiment.damage=old[6]
                activity.finish()
            }
            check(activity.awaitDestroyed()){ "HUD proof Activity did not retire" }
            instrumentation.waitForIdleSync()
            await("all raw/HWUI owners retired"){HudRawSurfaceAdmission.count()==baseline}
        }
    }
    // Compare actual composited RGB over the same black clear host. Raster
    // antialiasing differences are tolerated at a small bounded fraction;
    // no average-only test can hide a blank candidate or missing panel.
    private fun matchesOracle(a:IntArray,b:IntArray):Boolean{
        if(a.size!=b.size || a.isEmpty() || b.count{(it and 0xffffff)!=0}<=100)return false
        var different=0;var total=0L
        for(i in a.indices){
            val d=maxOf(abs((a[i] shr 16 and 255)-(b[i] shr 16 and 255)),
                abs((a[i] shr 8 and 255)-(b[i] shr 8 and 255)),abs((a[i] and 255)-(b[i] and 255)))
            total+=d;if(d>36)different++
        }
        return different<=a.size*.045 && total.toDouble()/a.size<=4.5
    }

    private fun parity(label:String,a:IntArray,b:IntArray,allowInvisible:Boolean=false){
        assertEquals(a.size,b.size)
        val visible=a.count{(it and 0xffffff)!=0}
        if(!allowInvisible)assertTrue("$label control is blank",visible>100)
        var different=0;var total=0L
        for(i in a.indices){
            val d=maxOf(abs((a[i] shr 16 and 255)-(b[i] shr 16 and 255)),
                abs((a[i] shr 8 and 255)-(b[i] shr 8 and 255)),abs((a[i] and 255)-(b[i] and 255)))
            total+=d;if(d>36)different++
        }
        assertTrue("$label widespread pixel difference $different/${a.size}",different<=a.size*.045)
        assertTrue("$label mean channel difference ${total.toDouble()/a.size}",total.toDouble()/a.size<=4.5)
        if(!allowInvisible)assertTrue("$label candidate blank",b.count{(it and 0xffffff)!=0}>100)
    }

    @Test fun actualTrackEdgePitFullRawAndHwuiAlphaAndEndingParity(){
        Harness().use{h->
            for(map in listOf(MapMode.TRACK,MapMode.EDGE,MapMode.PIT))for(alpha in listOf(0f,.55f,1f)){
                val f=Fixture(0,Host.CONTROL,map,alpha,ending=map!=MapMode.PIT)
                h.set(f,0,0)
                if(alpha!=0f||map==MapMode.PIT)h.await("presented nonblank $map control"){h.picture().any{it and 0xffffff!=0}}
                val expected=h.picture()
                h.set(f.copy(host=Host.RAW),1,0)
                parity("$map raw alpha $alpha",expected,h.picture(),alpha==0f&&map!=MapMode.PIT)
                h.set(f.copy(host=Host.HWUI),0,1)
                parity("$map HWUI alpha $alpha",expected,h.picture(),alpha==0f&&map!=MapMode.PIT)
            }
            val f=Fixture(0,Host.CONTROL,MapMode.TRACK,.65f,both=true,ending=true)
            h.set(f,0,0);val control=h.picture()
            h.set(f.copy(host=Host.RAW),2,0);parity("two independent",control,h.picture())
            h.set(f.copy(host=Host.COMBINED_RAW),1,0);parity("one combined raw",control,h.picture())
            val before=h.picture();h.alpha(.85f)
            assertFalse("Paused ending pulse did not redraw",before.contentEquals(h.picture()))
            h.set(f.copy(host=Host.COMBINED_HWUI),0,1)
            h.set(f,0,0);val pulseControl=h.picture()
            h.set(f.copy(host=Host.COMBINED_HWUI),0,1);parity("combined HWUI",pulseControl,h.picture())
            h.set(f.copy(overlap=true),0,0);val overlapControl=h.picture()
            h.set(f.copy(host=Host.COMBINED_RAW,overlap=true),0,0)
            parity("overlapping combined fallback",overlapControl,h.picture())
        }
    }

    @Test fun splitTowerHwuiCommandsMatchUnsplitAtTheSameMediaTime() {
        val original = OverlayAtlasExperiment.splitTowerCommands
        try {
            Harness().use { h ->
                val f = Fixture(0, Host.HWUI, MapMode.TRACK, .65f, both = true, width = 720, height = 440)
                OverlayAtlasExperiment.splitTowerCommands = false
                h.set(f, 0, 2)
                val expected = h.picture()
                OverlayAtlasExperiment.splitTowerCommands = true
                h.set(f, 0, 2)
                parity("split HWUI tower translucent", expected, h.picture())
            }
        } finally { OverlayAtlasExperiment.splitTowerCommands = original }
    }

    @Test fun actualTowerScrollMapTapHoldDpadAndPanelRecreation(){
        Harness().use{h->
            // One real Edge target at a known perimeter: verify actual tap
            // and hold using the existing driver target composable.
            val f=Fixture(0,Host.CONTROL,MapMode.EDGE,.7f,both=true,interactive=true,width=720,height=440)
            h.set(f,0,0)
            h.await("real unobstructed map target"){h.target.get()!=null}
            val target=checkNotNull(h.target.get())
            h.selected.set(null);h.touch(target.second.x,target.second.y)
            h.await("map tap"){h.selected.get()==target.first}
            h.held.set(null);h.touch(target.second.x,target.second.y,long=true)
            h.await("map hold"){h.held.get()==target.first}
            h.focusMap();h.selected.set(null);h.key(KeyEvent.KEYCODE_DPAD_CENTER)
            h.await("map D-pad select"){h.selected.get()==target.first}
            val before=h.picture()
            h.selected.set(null)
            // Tower occupies the right half. A row tap must still reach its
            // original LazyColumn through the raw-to-control handoff.
            h.touch(580f,70f)
            h.await("driver selection"){h.selected.get()!=null}
            h.selected.set(null)
            h.touch(580f,235f,endY=75f)
            h.await("tower fling retired"){h.towerIdle.get()}
            assertFalse("Tower scroll did not change visible rows",before.contentEquals(h.picture()))
            h.touch(580f,70f);h.await("scrolled driver selection"){h.selected.get()!=null}
            // The exact same production targets remain focusable by a D-pad.
            h.selected.set(null);h.key(KeyEvent.KEYCODE_DPAD_DOWN);h.key(KeyEvent.KEYCODE_DPAD_CENTER)
            h.await("D-pad driver selection"){h.selected.get()!=null}
            h.set(f.copy(host=Host.HWUI),0,2)
            h.selected.set(null);h.touch(580f,70f)
            h.await("embedded tower tap"){h.selected.get()!=null}
            // Recreate geometry while the media time is unchanged.
            h.set(f.copy(host=Host.HWUI,width=400,height=280),0,2)
            assertTrue(h.picture().any{it and 0xffffff!=0})
            // Interactive raw map does not install a topmost raw map plane;
            // tower raw owner retires on the first real touch.
            h.set(f.copy(host=Host.RAW),1,0)
            h.selected.set(null);h.touch(580f,70f)
            h.await("raw tower interaction returned to Compose"){h.rawHosts()==0}
            h.await("first raw tower tap preserved"){h.selected.get()!=null}
            h.set(f.copy(host=Host.CONTROL,time=25_000),0,0)
            assertTrue(h.picture().any{it and 0xffffff!=0})
            val clockFixture=Fixture(0,Host.CONTROL,MapMode.TRACK,1f,both=true,width=440,height=300,time=8_000L)
            // First obtain deterministic paused reference pictures at the
            // target times; then drive each same live host without re-keying.
            h.set(clockFixture.copy(time=25_000L),0,0)
            val expectedForward=h.picture()
            h.set(clockFixture,0,0)
            val expectedBack=h.picture()
            for(host in listOf(Host.CONTROL,Host.RAW,Host.COMBINED_RAW,Host.HWUI,Host.COMBINED_HWUI)){
                val raw=when(host){Host.RAW->2;Host.COMBINED_RAW->1;else->0}
                val hwui=when(host){Host.HWUI->2;Host.COMBINED_HWUI->1;else->0}
                h.set(clockFixture.copy(host=host),raw,hwui)
                val initial=h.picture()
                val (_,upperMs)=h.advanceAndObserve(25_000L,initial){matchesOracle(expectedForward,it)}
                // First changed image is not necessarily complete (map and
                // tower have independent stages). Wait for stable draw and
                // assert both panels against a fully settled control.
                SystemClock.sleep(400)
                val forward=h.picture()
                parity("$host forward revision",expectedForward,forward)
                val (_,backUpperMs)=h.advanceAndObserve(8_000L,forward){matchesOracle(expectedBack,it)}
                SystemClock.sleep(400)
                parity("$host backward revision",expectedBack,h.picture())
                android.util.Log.i("PitwallPlanI","PLAN_I_CLEAR_ORACLE host=$host forwardCorrectUpperMs=$upperMs backwardCorrectUpperMs=$backUpperMs settledParity=PASS qualification=CLEAR_SCREENSHOT_PROXY_NOT_SCANOUT")
            }
        }
    }
}
