package app.grandvisor

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.grandvisor.scene.SingleDecoderSceneTestActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlanJProductionAndroidTest {
    @Test fun diagnosticFailureBoundarySurvivesSuspendAndCleanupFailure(){
        kotlinx.coroutines.runBlocking(Dispatchers.Main){
            var restored=false
            var reported=false
            PlanJBenchmarkSafety.run(body={
                kotlinx.coroutines.delay(10)
                throw IllegalStateException("simulated advanced diagnostic failure")
            },onFailure={
                assertEquals("simulated advanced diagnostic failure",it.message)
                reported=true
                kotlinx.coroutines.delay(10)
                throw IllegalStateException("simulated export failure")
            },onFinish={restored=true})
            assertTrue(reported)
            assertTrue(restored)
            var cancelled=false
            try{
                PlanJBenchmarkSafety.run(body={throw kotlinx.coroutines.CancellationException("viewer closed")},
                    onFailure={fail("Cancellation must propagate")},onFinish={cancelled=true})
                fail("Cancellation must propagate")
            }catch(_:kotlinx.coroutines.CancellationException){}
            assertTrue(cancelled)
        }
        val data="sealed log".toByteArray()
        val hash=PlanJBenchmarkSafety.prefixHash(data.inputStream(),data.size.toLong())
        assertEquals(hash,PlanJBenchmarkSafety.prefixHash((data+" appended".toByteArray()).inputStream(),data.size.toLong()))
        assertNotEquals(hash,PlanJBenchmarkSafety.prefixHash("other text".toByteArray().inputStream(),data.size.toLong()))
        assertTrue(runCatching{PlanJBenchmarkSafety.prefixHash(byteArrayOf(1).inputStream(),2L)}.isFailure)
    }

    @Test fun compressedRendererLogSurvivesCheckpointUri(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val resolver=context.contentResolver
        val collection=android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val name="pitwall-J-MOB-00-test-${System.nanoTime()}.log"
        val path="Download/Pitwall/Benchmark/J-MOB-00/"
        val original=checkNotNull(resolver.insert(collection,android.content.ContentValues().apply{
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,name)
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,path)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"text/plain")
        }))
        val raw="sealed diagnostic line\n".repeat(1024).toByteArray()
        val prefs=context.getSharedPreferences("plan_j_compressed_logs_v1",Context.MODE_PRIVATE)
        val actualName=checkNotNull(resolver.query(original,arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)).use{
            assertTrue(it.moveToFirst());it.getString(0)
        }
        var archive:android.net.Uri?=null
        var archiveName:String?=null
        try{
            assertTrue(PlanJCompressedLogs.eligible(name,path))
            assertTrue(PlanJCompressedLogs.eligible(name+".txt",path))
            assertFalse(PlanJCompressedLogs.eligible(name,"Download/Pitwall/"))
            assertFalse(PlanJCompressedLogs.eligible(name+".gz",path))
            assertTrue("MediaStore normalized name: $actualName",PlanJCompressedLogs.eligible(actualName,path))
            checkNotNull(resolver.openOutputStream(original,"w")).use{it.write(raw)}
            assertTrue("Archive creation and raw removal failed for $actualName",PlanJCompressedLogs.compress(context,original))
            val entry=org.json.JSONObject(checkNotNull(prefs.getString(original.toString(),null)){"Missing durable archive mapping"})
            val archiveUri=android.net.Uri.parse(entry.getString("uri"))
            archive=archiveUri
            archiveName=entry.getString("file")
            assertEquals(actualName,entry.getString("originalFile"))
            assertEquals(raw.size.toLong(),entry.getJSONObject("raw").getLong("bytes"))
            assertTrue("Raw MediaStore row still present",checkNotNull(resolver.query(collection,arrayOf(android.provider.MediaStore.MediaColumns._ID),"${android.provider.MediaStore.MediaColumns._ID}=?",arrayOf(checkNotNull(original.lastPathSegment)),null)).use{!it.moveToFirst()})
            assertArrayEquals(raw,java.util.zip.GZIPInputStream(checkNotNull(resolver.openInputStream(archiveUri))).use{it.readBytes()})
            assertArrayEquals(raw,PlanJCompressedLogs.open(context,original).use{it.readBytes()})
            assertTrue("Repeated archive request must reuse verified archive",PlanJCompressedLogs.compress(context,original))
            // Tamper with the actual archived file: checkpoint must reject it.
            checkNotNull(resolver.openOutputStream(archiveUri,"wt")).use{it.write(byteArrayOf(1,2,3))}
            assertTrue(runCatching{PlanJCompressedLogs.open(context,original).use{it.readBytes()}}.isFailure)
        }finally{
            archive?.let{runCatching{resolver.delete(it,null,null)}}
            for(file in listOfNotNull(actualName,archiveName,archiveName?.let{"$it.integrity.json"})){
                runCatching{resolver.delete(collection,
                    "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=?",
                    arrayOf(file,path))}
            }
            runCatching{resolver.delete(original,null,null)}
            prefs.edit().remove(original.toString()).commit()
        }
    }

    @Test fun recoverCompletedStageAfterCheckpointLossAndApkChange(){
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val resolver=context.contentResolver
        val collection=android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val path="Download/Pitwall/Benchmark/J-MOB-00/"
        val stamp=System.nanoTime().toString()
        val token="test-$stamp"
        val layout="FEATURED|TRACK|true|1.0|1.0|false|audio=en|captions=false|softwareDrm=false|quality=P1080|map=10,0,10,10|tower=20,0,10,10|1:2:P1080:0,0,10,10:5.0:true|1:3:P540:10,0,10,10:2.0:false"
        val target=PlanJAutoBenchmark.ResumeIdentity("b".repeat(40),"c".repeat(64),
            android.os.Build.FINGERPRINT,android.os.Process.myPid(),2,layout.replace(":5.0:true",":1.0:true"),
            "display=0:2316x1080 brightness=82",token)
        val origin=org.json.JSONObject().put("kind","BEGIN").put("runId",token).put("sourceSha","a".repeat(40))
            .put("apkSha256","d".repeat(64)).put("deviceFingerprint",target.fingerprint).put("pid",123)
            .put("logEpoch",1).put("layout",layout).put("environment",target.environment).put("workloadKey",token)
        val created=mutableListOf<android.net.Uri>()
        val archivePrefs=context.getSharedPreferences("plan_j_compressed_logs_v1",Context.MODE_PRIVATE)
        var logUri:android.net.Uri?=null
        fun put(name:String,mime:String,bytes:ByteArray):android.net.Uri{
            val uri=checkNotNull(resolver.insert(collection,android.content.ContentValues().apply{
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,name)
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,path)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE,mime)
                put(android.provider.MediaStore.MediaColumns.IS_PENDING,1)
            }))
            created.add(uri)
            checkNotNull(resolver.openOutputStream(uri,"w")).use{it.write(bytes)}
            assertTrue(resolver.update(uri,android.content.ContentValues().apply{
                put(android.provider.MediaStore.MediaColumns.IS_PENDING,0)
            },null,null)>0)
            return uri
        }
        fun fileName(uri:android.net.Uri)=checkNotNull(resolver.query(uri,arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME),null,null,null)).use{
            assertTrue(it.moveToFirst());it.getString(0)
        }
        try{
            // Synthetic bytes test archive identity/recovery only, not Perfetto producer qualification.
            val raw="fixture trace $token".repeat(128).toByteArray()
            val output=java.io.ByteArrayOutputStream()
            PlanJDiagnosticCompression.gzip(output).use{it.write(raw)}
            val compressed=output.toByteArray()
            val trace=put("pitwall-J-MOB-00-$token.pftrace.gz","application/gzip",compressed)
            val rawDigest=PlanJDiagnosticCompression.digest(raw.inputStream(),raw.size.toLong())
            val gzDigest=PlanJDiagnosticCompression.digest(compressed.inputStream(),compressed.size.toLong())
            val record=org.json.JSONObject().put("kind","STEP_END").put("runId",token).put("sourceSha",origin.getString("sourceSha"))
                .put("profile","J-MOB-00").put("step","NATIVE").put("saved",true).put("qualification","SAVED_NOT_RANKED")
                .put("durationSeconds",90).put("actualDurationMs",90000).put("startPositionMs",3613000)
                .put("measurementKey",BuildConfig.PLAN_J_NATIVE_KEY).put("route","J-MOB-00 original fixture")
                .put("traceFile",fileName(trace)).put("traceBytes",rawDigest.bytes).put("traceSha256",rawDigest.sha256)
                .put("traceCompressedBytes",gzDigest.bytes).put("traceCompressedSha256",gzDigest.sha256)
            val logBytes=("PLAN_J_AUTO_STEP_END "+record.toString()+"\n").toByteArray()
            val log=put("pitwall-J-MOB-00-$token.log","text/plain",logBytes)
            logUri=log
            val digest=PlanJDiagnosticCompression.digest(logBytes.inputStream(),logBytes.size.toLong())
            val proof=org.json.JSONObject().put("uri",log.toString()).put("bytes",digest.bytes).put("sha256",digest.sha256)
            val stage=org.json.JSONObject().put("record",record).put("origin",origin)
                .put("logProofs",org.json.JSONArray().put(proof))
            val manifest=org.json.JSONObject().put("profile","J-MOB-00").put("expected",7).put("completed",1)
                .put("state","PARTIAL").put("workloadKey",token).put("stages",org.json.JSONArray().put(stage))
            put("pitwall-auto-J-MOB-00-PARTIAL-1of7-$token.json","application/json",manifest.toString().toByteArray())
            assertTrue(PlanJCompressedLogs.compress(context,log))
            val entry=org.json.JSONObject(checkNotNull(archivePrefs.getString(log.toString(),null)))
            val archive=android.net.Uri.parse(entry.getString("uri"))
            created.add(archive)
            resolver.query(collection,arrayOf(android.provider.BaseColumns._ID),
                "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${android.provider.MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(entry.getString("file")+".integrity.json",path),null)?.use{
                while(it.moveToNext())created.add(android.content.ContentUris.withAppendedId(collection,it.getLong(0)))
            }
            val recovered=PlanJAutoBenchmark.recoverManifests(context,target)
            assertEquals(setOf("J-MOB-00|NATIVE"),recovered.keys)
            assertEquals(origin.toString(),recovered.values.single().origin.toString())
            assertEquals(record.toString(),recovered.values.single().record.toString())
            assertTrue(PlanJAutoBenchmark.recoverManifests(context,target.copy(layout=target.layout.replace(":P540:",":P720:"))).isEmpty())
            checkNotNull(resolver.openOutputStream(trace,"wt")).use{it.write(byteArrayOf(0,1,2))}
            assertTrue(PlanJAutoBenchmark.recoverManifests(context,target).isEmpty())
        }finally{
            created.asReversed().forEach{runCatching{resolver.delete(it,null,null)}}
            logUri?.let{archivePrefs.edit().remove(it.toString()).commit()}
        }
    }

    @Test fun automatedWindowRequiresExplicitReleaseAndSealsRecord(){
        val gate=PlanJPreparedWindowGate()
        gate.arm()
        assertTrue(gate.ready())
        assertFalse(gate.released())
        assertTrue(gate.release())
        gate.clear()
        assertFalse(gate.release())
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        // Mains-powered TV must also execute timed diagnostic windows.
        kotlinx.coroutines.runBlocking(Dispatchers.Main){
            suspend fun waitFor(predicate:()->Boolean){
                kotlinx.coroutines.withTimeout(20_000L){while(!predicate())kotlinx.coroutines.delay(100)}
            }
            val enabled=DiagnosticLogs.isEnabled(context)
            try{
                DiagnosticLogs.setEnabled(context,true)
                waitFor{DiagnosticLogs.recording}
                val text="PLAN_J_AUTO_TEST_SEAL ${SystemClock.elapsedRealtime()}"
                kotlinx.coroutines.withContext(Dispatchers.IO){
                    assertTrue(DiagnosticLogs.setBenchmarkProfile(context,"J-MOB-00"))
                    assertTrue(DiagnosticLogs.sealBenchmarkRecord(context,text))
                    val logs=DiagnosticLogs.benchmarkSegments()
                    assertTrue(logs.any{uri->context.contentResolver.openInputStream(uri)?.bufferedReader()?.useLines{lines->lines.any{it==text}}==true})
                }
                assertTrue(DiagnosticLogs.requestAutomatedWindow(120,PlanJSelection("J-MOB-00")))
                waitFor{DiagnosticLogs.automatedWindowReady}
                kotlinx.coroutines.delay(1500)
                assertNull(DiagnosticLogs.activePlanJWindowId)
                assertTrue(DiagnosticLogs.releaseAutomatedWindow())
                waitFor{DiagnosticLogs.activePlanJWindowId!=null}
                DiagnosticLogs.requestPlanJWindow(0)
                waitFor{!DiagnosticLogs.planJWindowBusy}
                assertNull(DiagnosticLogs.activePlanJWindowId)
                assertFalse(DiagnosticLogs.releaseAutomatedWindow())
            }finally{
                DiagnosticLogs.requestPlanJWindow(0)
                kotlinx.coroutines.withContext(Dispatchers.IO){
                    runCatching{DiagnosticLogs.setBenchmarkProfile(context,null)}
                }
                DiagnosticLogs.setEnabled(context,enabled)
            }
        }
    }

    @Test fun productionDeviceDefaultsAndLegacyMigration(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val context=inst.targetContext
        val prefs=context.getSharedPreferences("f1mv",Context.MODE_PRIVATE)
        val bases=listOf("planJSelection","planJCustom","planJLastWorking","overlayRendererMode",
            "overlayPerformanceHints","clearSceneSurfaceExperiment","independentTextureLatch")
        val keys=bases.flatMap{base->listOf(base,base+"V1",base+"MobileV2",base+"TvV2")}+"nativeRustStitching"
        val before=prefs.all.filterKeys{it in keys}
        val tv=isTvDevice(context)
        val prior=PlanJSelection("J-TV-03").canonicalized()
        val other=PlanJSelection("J-MOB-04").canonicalized()
        val opposite=PlanJDevicePolicy.key("planJSelection",!tv)
        try{
            inst.runOnMainSync{
                val edit=prefs.edit()
                keys.forEach{edit.remove(it)}
                edit.putString("planJSelectionV1",PlanJSelectionCodec.encode(prior))
                    .putString("planJLastWorkingV1",PlanJSelectionCodec.encode(prior))
                    .putString(opposite,PlanJSelectionCodec.encode(other))
                    .putString("overlayRendererMode",OverlayRendererMode.NATIVE.name)
                    .putBoolean("overlayPerformanceHints",true)
                    .putBoolean("nativeRustStitching",false)
                    .putBoolean("clearSceneSurfaceExperiment",true)
                    .putBoolean("independentTextureLatch",false).commit()
                val s=Settings(context)
                assertEquals(if(tv)prior.id else PlanJDevicePolicy.MOBILE_DEFAULT,s.planJSelection.id)
                assertEquals(if(tv)OverlayRendererMode.NATIVE else OverlayRendererMode.COMPOSE,s.overlayRendererMode)
                assertEquals(tv,s.overlayPerformanceHints)
                assertTrue(s.nativeRustStitching)
                assertFalse(prefs.contains("nativeRustStitching"))
                assertTrue(s.clearSceneSurfaceExperiment)
                assertFalse(s.independentTextureLatch)
                assertFalse(s.mobileRendererExperiments)
                assertEquals(prior.id,PlanJSelectionCodec.decode(prefs.getString("planJSelectionV1",null)).id)
                assertEquals(other.id,PlanJSelectionCodec.decode(prefs.getString(opposite,null)).id)
                if(!tv){
                    s.updateMobileRendererExperiments(true)
                    assertTrue(s.mobileRendererExperiments)
                    assertTrue(s.applyPlanJSelection(other))
                    s.updateOverlayRendererMode(OverlayRendererMode.NATIVE)
                    s.updateOverlayPerformanceHints(true)
                    s.updateMobileRendererExperiments(false)
                    assertFalse(s.mobileRendererExperiments)
                    assertEquals(PlanJDevicePolicy.MOBILE_DEFAULT,s.planJSelection.id)
                    assertEquals(OverlayRendererMode.COMPOSE,s.overlayRendererMode)
                    assertFalse(s.overlayPerformanceHints)
                    s.updateMobileRendererExperiments(true)
                    assertTrue(s.applyPlanJSelection(other))
                    val restarted=Settings(context)
                    assertEquals(PlanJDevicePolicy.MOBILE_DEFAULT,restarted.planJSelection.id)
                    assertFalse(restarted.mobileRendererExperiments)
                }else{
                    s.updateMobileRendererExperiments(true)
                    assertFalse(s.mobileRendererExperiments)
                    assertTrue(s.applyPlanJSelection(other))
                    assertEquals(other.id,Settings(context).planJSelection.id)
                }
                assertEquals(other.id,PlanJSelectionCodec.decode(prefs.getString(opposite,null)).id)
                assertEquals(prior.id,PlanJSelectionCodec.decode(prefs.getString("planJSelectionV1",null)).id)
                val clear=prefs.edit()
                keys.forEach{clear.remove(it)}
                clear.commit()
                val fresh=Settings(context)
                assertEquals(if(tv)"J-MOB-00" else PlanJDevicePolicy.MOBILE_DEFAULT,fresh.planJSelection.id)
                assertTrue(fresh.nativeRustStitching)
            }
        }finally{
            val edit=prefs.edit()
            keys.forEach{edit.remove(it)}
            before.forEach{(key,value)->when(value){
                is String->edit.putString(key,value)
                is Boolean->edit.putBoolean(key,value)
                else->error("Unexpected preference type for $key")
            }}
            edit.commit()
        }
    }

    @Test fun persistedProfilesRoundTripAndRejectUnsupportedCombinations(){
        for(entry in PlanJProfileRegistry.mobile+PlanJProfileRegistry.tv){
            val selection=PlanJSelection(entry.id)
            assertEquals(selection.canonicalized(),PlanJSelectionCodec.decode(PlanJSelectionCodec.encode(selection)))
        }
        val custom=PlanJSelection("J-MOB-07",PlanJProfileRegistry.Vector(
            map=PlanJProfileRegistry.MapBackend.GLES,atlas=true,instancing=true,coordinated=true))
        assertEquals(custom,PlanJSelectionCodec.decode(PlanJSelectionCodec.encode(custom)))
        val invalid=custom.copy(custom=custom.custom.copy(atlas=false))
        assertTrue(invalid.errors().isNotEmpty())
        assertEquals(PlanJSelection(),PlanJSelectionCodec.decode(PlanJSelectionCodec.encode(invalid)))
        assertEquals(PlanJSelection(),PlanJSelectionCodec.decode("invalid"))
    }

    // Clear timing fixture only. Mount the actual normal viewer, rather than a
    // separate experimental renderer. This is not video/physical performance evidence.
    @Test fun normalViewerSwitchesAndRestoresWithoutDiagnostics(){
        val inst=InstrumentationRegistry.getInstrumentation()
        val activity=inst.startActivitySync(Intent(inst.targetContext,SingleDecoderSceneTestActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as SingleDecoderSceneTestActivity
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main)
        val prefs=activity.getSharedPreferences("f1mv",Context.MODE_PRIVATE)
        val keys=listOf("planJSelectionV1","planJLastWorkingV1","planJCustomV1","planJSelectionMobileV2","planJLastWorkingMobileV2","planJCustomMobileV2","planJSelectionTvV2","planJLastWorkingTvV2","planJCustomTvV2")
        val saved=keys.associateWith{prefs.getString(it,null)}
        val savedRadio=prefs.all["radioOpen"] as? Boolean
        var state:AppState?=null
        var view:ComposeView?=null
        var previousLogging=false
        var previousMapSelection=true
        try{
            inst.runOnMainSync{
                val a=AppState(activity,scope,"PitwallOfflineProof","0"){}
                state=a
                previousLogging=a.settings.diagnosticLogging
                if(previousLogging)a.settings.updateDiagnosticLogging(false)
                previousMapSelection=a.settings.mapDriverSelection
                // Production driver hit targets must remain on while the
                // selected map host or raw marker route is exercised.
                a.settings.updateMapDriverSelection(true)
                if(a.radioOpen)a.toggleRadio()
                assertTrue(a.settings.applyPlanJSelection(PlanJSelection("J-MOB-02")))
                a.installOfflineHudProof(offlineHudTiming(),8_000L,640f,400f,withTower=false)
                val v=ComposeView(activity).apply{setContent{AppTheme{
                    Box(Modifier.fillMaxSize()){
                        ViewerLayers(a,640f,400f,Modifier,0f,0f,0f,0f,0,0,emptyList(),false,false,null,false)
                    }
                }}}
                view=v
                activity.root.addView(v,FrameLayout.LayoutParams(640,400))
            }
            val a=checkNotNull(state)
             fun await(label:String,predicate:(String)->Boolean):String{
                val until=SystemClock.elapsedRealtime()+20_000L
                var status=""
                while(SystemClock.elapsedRealtime()<until){
                    inst.runOnMainSync{status=a.settings.planJRuntimeStatus}
                    if(predicate(status))return status
                    SystemClock.sleep(50)
                }
                throw AssertionError("$label: $status")
            }
            await("retained Compose actual draw"){it.startsWith("ACTIVATED") || it.contains("RETAINED_COMPOSE_SOFTWARE_CANVAS")}
            val registry=PlanJProfileRegistry
            val selections=(registry.mobile+registry.tv)
                .filter{it.kind==PlanJProfileRegistry.Kind.FIXED}.distinctBy{it.canonical}
                .map{PlanJSelection(it.id)}+
                registry.representativeCustom.map{(_,vector)->PlanJSelection("J-MOB-07",vector)}
            // TV runs the production viewer and all fixed vectors, not a separate
            // fixture renderer. Keep phone's exhaustive custom/input coverage below.
            if(a.isTv){
                val fixture=offlineHudTiming(sessionName="Race")
                val fallback=listOf("GL_FLAG_NOT_OBSERVED","RAW_GL_FLAGS_NOT_OBSERVED",
                    "RETAINED_COMPOSE_SOFTWARE_CANVAS","NATIVE_RENDER_NODE_UNAVAILABLE")
                for(profile in PlanJAutoSchedule.profilesFor(true)){
                    val selection=PlanJSelection(profile.id)
                    for((map,tower) in listOf(false to false,true to false,false to true,true to true)){
                        val scopeName=when{map&&tower->"map+tower";map->"map";tower->"tower";else->"OFF"}
                        inst.runOnMainSync{
                            a.installOfflineHudProof(fixture,8_000L,640f,400f,opacity=1f,towerAlpha=1f,
                                withTower=tower,mode=if(map)MapMode.TRACK else MapMode.OFF,mapFraction=.5f)
                            assertTrue(a.settings.applyPlanJSelection(selection))
                            a.settings.reopenPlanJHud()
                        }
                        val status=await("TV "+profile.id+" "+scopeName){
                            if(selection.vector==null)it.startsWith("ORIGINAL") else {
                                val line=PlanJRuntimeSnapshot.line
                                line.contains(" requested="+profile.id+" ")&&line.contains(" scope="+scopeName+" ")&&
                                    (if(scopeName=="OFF")it.startsWith("NO_ACTIVE_HUD") else it.startsWith("ACTIVATED")||
                                        it.startsWith("FALLBACK_OR_INCONCLUSIVE")&&fallback.any{reason->it.contains(reason)})
                            }
                        }
                        android.util.Log.i("PitwallPlanJ","PLAN_T_TV_VIEWER profile="+profile.id+" scope="+scopeName+
                            " outcome="+status+" qualification=CLEAR_TIMING_EMULATOR_NOT_PHYSICAL")
                    }
                }
                inst.runOnMainSync{assertTrue(a.settings.applyPlanJSelection(PlanJSelection()))}
                await("TV original restored"){it.startsWith("ORIGINAL")}
                return
            }
            // Countdown chrome and an undocked radio are not part of the disjoint HUD workload.
            // Preserve the real admission guard; exercise it separately on API 36+.
            inst.runOnMainSync{
                a.installOfflineHudProof(offlineHudTiming(),8_000L,640f,400f,opacity=1f,towerAlpha=1f,withTower=true,mode=MapMode.OFF)
                assertTrue(a.countdownOverScreen)
                val expected=if(android.os.Build.VERSION.SDK_INT<34)"LEGACY_SURFACE_REQUIRES_OPAQUE_DOCKED_TOWER"
                    else "INTERACTIVE_OR_OVERLAPPING_UI"
                assertEquals(expected,planJTowerHostReason(a))
            }
            val fixture=offlineHudTiming(sessionName="Race")
            assertTrue(fixture.isRace)
            val stableFallbacks=listOf("GL_FLAG_NOT_OBSERVED","RAW_GL_FLAGS_NOT_OBSERVED",
                "RETAINED_COMPOSE_SOFTWARE_CANVAS","NATIVE_RENDER_NODE_UNAVAILABLE")
            for((index,selection) in selections.withIndex()){
                for((map,tower) in listOf(false to false,true to false,false to true,true to true)){
                    val scopeName=when{map&&tower->"map+tower";map->"map";tower->"tower";else->"OFF"}
                    inst.runOnMainSync{
                        // Reuse the same actual viewer and timing owner. Only
                        // the saved profile and HUD scope change.
                        a.installOfflineHudProof(fixture,8_000L,640f,400f,opacity=1f,towerAlpha=1f,
                            withTower=tower,mode=if(map)MapMode.TRACK else MapMode.OFF,mapFraction=.5f)
                        assertTrue("Invalid approved candidate "+selection.id,a.settings.applyPlanJSelection(selection))
                    }
                    val status=await("profile ${selection.id} vector $index scope $scopeName"){
                        val current=PlanJRuntimeSnapshot.line
                        val matches=current.contains("requested=${selection.canonicalized().id} ")&&
                            current.contains(" scope=$scopeName ")&&
                            current.contains("requestedVector=${selection.vector} ")
                        val effective=if(scopeName=="OFF")it.startsWith("NO_ACTIVE_HUD") else
                            it.startsWith("ACTIVATED") ||
                                (it.startsWith("FALLBACK_OR_INCONCLUSIVE") && stableFallbacks.any{reason->it.contains(reason)} &&
                                    !it.contains("VIEWER_TRANSITION")&&!it.contains("SURFACE_RETIRED"))
                        matches&&effective
                    }
                    android.util.Log.i("PitwallPlanJ","PLAN_J_VIEWER_SCOPE index=$index profile=${selection.id} scope=$scopeName "+
                        "outcome=${if(status.startsWith("ACTIVATED")||status.startsWith("NO_ACTIVE_HUD"))"ACTIVE_OR_OFF" else "CAPABILITY_FALLBACK"} qualification=CLEAR_TIMING_NO_VIDEO")
                    if(scopeName=="OFF"){
                        val deadline=SystemClock.elapsedRealtime()+3000L
                        while((HudWorkerAdmission.count()!=0||HudRawSurfaceAdmission.count()!=0)&&SystemClock.elapsedRealtime()<deadline)SystemClock.sleep(25L)
                        assertEquals("OFF retains HUD worker",0,HudWorkerAdmission.count())
                        assertEquals("OFF retains hosted surface",0,HudRawSurfaceAdmission.count())
                    }
                }
            }
            // Exercise actual Android input against the normal viewer, not
            // only the isolated proof composable. A locked Track map must
            // still process the original long press to toggle a pit marker.
            // Test real HWUI and mixed raw profiles where platform-admitted;
            // if a capability fallback is reported, the same input must work.
            for(case in listOf("map-host","raw-markers","raw-map-hwui-tower","hwui-map-raw-tower","combined-hwui","combined-raw")){
                val vector=registry.representativeCustom.single{it.first==case}.second
                var point=androidx.compose.ui.geometry.Offset.Zero
                var car=""
                inst.runOnMainSync{
                    a.installOfflineHudProof(fixture,8_000L,640f,400f,opacity=1f,towerAlpha=1f,withTower=false,mapFraction=.5f)
                    a.pitDriver=null
                    a.settings.updateMapDriverSelection(true)
                    assertTrue(a.settings.applyPlanJSelection(PlanJSelection("J-MOB-07",vector)))
                    val panel=a.activeMapPanel
                    val d=activity.resources.displayMetrics.density
                    val density=androidx.compose.ui.unit.Density(d,activity.resources.configuration.fontScale)
                    val fit=checkNotNull(MapFit.of(fixture.outline,panel.w,panel.h,
                        exteriorMapMargin(density,panel.w,panel.h,a.mapLabelSizeSp),panel.rotation))
                    val cars=OverlayPositionSampler(fixture).sample(8_000L)
                    val targets=cars.map{it.number to fit.map(it.x,it.y)}
                    val target=targets.first{(_,pos)->pos.x>24f*d&&pos.x<panel.w-24f*d&&pos.y>24f*d&&pos.y<panel.h-24f*d}
                    point=target.second+androidx.compose.ui.geometry.Offset(panel.x,panel.y)
                    car=checkNotNull(carTargetAt(targets,target.second,22f*d))
                }
                await("$case input route"){
                    val current=PlanJRuntimeSnapshot.line
                    current.contains("requestedVector=$vector ")&&current.contains(" scope=map ")&&
                        (it.startsWith("ACTIVATED")||it.startsWith("FALLBACK_OR_INCONCLUSIVE")&&stableFallbacks.any{reason->it.contains(reason)})
                }
                // Allow the temporary locked-map control and its bounded
                // transition to settle; input is sent to the actual window.
                SystemClock.sleep(MAP_LOCK_CONTROL_AUTO_HIDE_MS+200L)
                fun hold(){
                    val origin=IntArray(2)
                    inst.runOnMainSync{checkNotNull(view).getLocationOnScreen(origin)}
                    val down=SystemClock.uptimeMillis()
                    fun send(action:Int){
                        val event=android.view.MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,
                            origin[0]+point.x,origin[1]+point.y,0)
                        event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                        try{assertTrue(inst.uiAutomation.injectInputEvent(event,true))}finally{event.recycle()}
                    }
                    send(android.view.MotionEvent.ACTION_DOWN)
                    SystemClock.sleep(android.view.ViewConfiguration.getLongPressTimeout()+150L)
                    send(android.view.MotionEvent.ACTION_UP)
                    inst.waitForIdleSync()
                }
                hold()
                val deadline=SystemClock.elapsedRealtime()+2500L
                var held:String?=null
                while(SystemClock.elapsedRealtime()<deadline){
                    inst.runOnMainSync{held=a.pitDriver}
                    if(held==car)break
                    SystemClock.sleep(50L)
                }
                assertEquals("$case lost original driver long press",car,held)
                // The renderer must not disable the user's feature to pass.
                inst.runOnMainSync{assertTrue(a.settings.mapDriverSelection);a.pitDriver=null}
            }
            inst.runOnMainSync{assertFalse(a.settings.diagnosticLogging)}
            inst.runOnMainSync{assertTrue(a.settings.applyPlanJSelection(PlanJSelection("J-MOB-02")))}
            await("before reopen"){it.startsWith("ACTIVATED") || it.contains("RETAINED_COMPOSE_SOFTWARE_CANVAS")}
            var previousEpoch=0L;var previousSelection=PlanJSelection();var previousGeneration=""
            inst.runOnMainSync{
                previousEpoch=a.settings.planJRequestEpoch;previousSelection=a.settings.planJSelection
                previousGeneration=PlanJRuntimeSnapshot.line.substringAfter("generation=").substringBefore(" ")
                a.settings.reopenPlanJHud()
                // A callback from the superseded attempt may not qualify the new mount.
                a.settings.recordPlanJRuntime(previousSelection,previousEpoch,"STALE_TEST_CALLBACK",true)
                assertNotEquals("STALE_TEST_CALLBACK",a.settings.planJRuntimeStatus)
            }
            await("new HUD generation after reopen"){
                PlanJRuntimeSnapshot.line.substringAfter("generation=").substringBefore(" ")!=previousGeneration &&
                    (it.startsWith("ACTIVATED") || it.contains("RETAINED_COMPOSE_SOFTWARE_CANVAS"))
            }
            var lastWorking=PlanJSelection()
            inst.runOnMainSync{lastWorking=a.settings.planJLastWorking;assertTrue(a.settings.applyPlanJSelection(PlanJSelection()))}
            await("legacy restored"){it.startsWith("ORIGINAL")}
            inst.runOnMainSync{
                assertFalse(a.settings.diagnosticLogging)
                assertEquals(lastWorking,a.settings.planJLastWorking)
                assertEquals(0,HudWorkerAdmission.count())
                assertEquals(0,HudRawSurfaceAdmission.count())
            }
        }finally{
            inst.runOnMainSync{
                view?.let{activity.root.removeView(it);it.disposeComposition()}
                state?.settings?.updateMapDriverSelection(previousMapSelection)
                if(previousLogging)state?.settings?.updateDiagnosticLogging(true)
                state?.close()
                scope.cancel()
                val editor=prefs.edit()
                for((k,v) in saved)if(v==null)editor.remove(k)else editor.putString(k,v)
                if(savedRadio==null)editor.remove("radioOpen")else editor.putBoolean("radioOpen",savedRadio)
                editor.commit()
                activity.finish()
            }
        }
    }
}
