package app.grandvisor

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodecList
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Timer
import kotlin.concurrent.timerTask

/** Opt-in, process-scoped logcat capture. Android does not grant apps system-wide log access. */
object DiagnosticLogs {
    private const val PREFS = "pitwall_diagnostics"
    private const val ENABLED = "enabled"
    private const val URI = "active_uri"
    private const val MAX_BYTES = 5L * 1024 * 1024
    private val lock = Any()
    private val controls = DiagnosticControlMailbox<Context>()
    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var process: java.lang.Process? = null
    private var writer: BufferedWriter? = null
    private var bytes = 0L
    @Volatile private var generation = 0
    private var segment = 0
    private val benchmarkSegmentUris=LinkedHashSet<Uri>()
    private var benchmarkProfile:String?=null
    internal fun setBenchmarkProfile(context:Context,profile:String?):Boolean{
        var closed:List<Uri> = emptyList()
        val rotated=synchronized(lock){
            runCatching{
                require(profile==null||profile.matches(Regex("J-MOB-0[0-6]")))
                if(benchmarkProfile!=profile){
                    checkNotNull(writer);flushSummariesLocked(context,generation);writer?.close();writer=null
                    if(benchmarkProfile!=null)closed=benchmarkSegmentUris.toList()
                    benchmarkProfile=profile;benchmarkSegmentUris.clear();openFile(context,rotate=true);flushLocked()
                }
            }.isSuccess
        }
        // Outside writer lock and outside capture. Failed compression leaves raw logs.
        if(rotated&&!ShizukuDiagnostics.operationActive&&!planJWindowBusy)closed.forEach{uri->
            if(!runCatching{PlanJCompressedLogs.compress(context,uri)}.getOrDefault(false))
                append(context,"PLAN_J_LOG_COMPRESSION_FAILED uri=$uri rawRetained=true")
        }
        return rotated
    }
    internal fun benchmarkSegments():List<Uri> = synchronized(lock){benchmarkSegmentUris.toList()}
    internal fun bufferQueueTotals()=history.bufferQueueTotals()
    internal fun deadCodecMessageCount()=history.deadCodecMessageCount()
    @Volatile private var captureId = ""
    internal fun benchmarkCaptureId(): String? = captureId.takeIf { recording && it.isNotEmpty() }
    private var batteryCapture: PlanJBatteryCapture? = null
    private var batteryWindowId: String?
        get()=PlanJCaptureScope.id
        set(value){PlanJCaptureScope.id=value}
    internal val activePlanJWindowId get()=PlanJCaptureScope.id
    internal val benchmarkLogEpoch get()=generation
    private var windowDeadline=0L
    private var windowNextSample=0L
    private var windowSequence=0L
    private data class WindowRequest(val seconds:Int,val lifecycleProfile:String?=null,val automated:Boolean=false)
    private val automatedWindowGate=PlanJPreparedWindowGate()
    internal val automatedWindowReady get()=automatedWindowGate.ready()
    internal fun releaseAutomatedWindow()=automatedWindowGate.release()
    internal fun requestAutomatedWindow(seconds:Int,selection:PlanJSelection?=null):Boolean{
        if(!recording||seconds !in setOf(30,120,300)||ShizukuDiagnostics.operationActive||planJWindowBusy)return false
        automatedWindowGate.clear();planJWindowOutcome=null
        windowRequest.set(WindowRequest(seconds,selection?.canonicalized()?.id,true))
        return true
    }
    private var autoWindow=false
    private val windowRequest=java.util.concurrent.atomic.AtomicReference<WindowRequest?>(null)
    private var lifecycleProfile:String?=null
    private var windowArmAt=0L
    private var windowDuration=0
    private var pendingWindowId:String?=null
    private var shellStartPending=false
    private var shellEndPending=false
    private var shellEndId:String?=null
    private var shellDeadline=0L
    @Volatile private var windowBusy=false
    internal val planJWindowBusy get()=windowBusy||windowRequest.get()?.seconds?.let{it>0}==true
    var planJWindowStatus by mutableStateOf("Idle")
        private set
    internal data class WindowSeal(val captureId:String,val durationMs:Long,val samples:Int,val continuous:Boolean,val dropped:Int,val shellComplete:Boolean=false)
    private var latestWindowSeal:WindowSeal?=null
    private var windowShellStartComplete=false
    internal data class WindowOutcome(val saved:Boolean,val detail:String,val seal:WindowSeal?=null)
    internal var planJWindowOutcome by mutableStateOf<WindowOutcome?>(null)
        private set
    fun requestPlanJWindow(seconds:Int):Boolean {
        if(!recording||seconds !in setOf(0,30,120,300,600))return false
        if(seconds>0&&(ShizukuDiagnostics.operationActive||planJWindowBusy))return false
        if(seconds>0)planJWindowOutcome=null
        windowRequest.set(WindowRequest(seconds))
        return true
    }
    internal fun requestPlanJLifecycleWindow(selection:PlanJSelection):Boolean{
        if(!recording||ShizukuDiagnostics.operationActive||planJWindowBusy)return false
        planJWindowOutcome=null
        windowRequest.set(WindowRequest(120,selection.canonicalized().id))
        return true
    }
    private fun completeWindow(text:String,token:Int,context:Context?,saved:Boolean){
        automatedWindowGate.clear();autoWindow=false
        val seal=latestWindowSeal.takeIf{saved}
        main.post{if(token==generation)planJWindowOutcome=WindowOutcome(saved,text,seal)}
        windowStatus(text,token,context)
    }
    internal fun flushBenchmark(context:Context):Boolean=synchronized(lock){
        runCatching{checkNotNull(writer);flushSummariesLocked(context,generation);flushLocked()}.isSuccess
    }
    internal fun sealBenchmarkRecord(context:Context,record:String):Boolean=synchronized(lock){
        runCatching{
            checkNotNull(writer)
            flushSummariesLocked(context,generation)
            writeLocked(context,"$record\n")
            flushLocked()
        }.isSuccess
    }
    private fun windowStatus(text:String,token:Int,toastContext:Context?=null){main.post{
        if(token==generation){
            planJWindowStatus=text
            toastContext?.let{android.widget.Toast.makeText(it.applicationContext,text,android.widget.Toast.LENGTH_LONG).show()}
        }
    }}
    private var dirty = false
    private val history = DiagnosticHistory()
    private val appendQueue = DiagnosticAppendQueue()
    private val captureState = kotlinx.coroutines.flow.MutableStateFlow(false)
    internal val recordingState: kotlinx.coroutines.flow.StateFlow<Boolean> get() = captureState
    @Volatile var recording = false
        private set(value) {
            field = value
            captureState.value = value
        }
    var status by mutableStateOf("Logging is off")
        private set

    fun isEnabled(context: Context): Boolean = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED, false)

    fun startIfEnabled(context: Context) {
        if (isEnabled(context)) requestControl(context.applicationContext, true)
    }

    // A diagnostic run must never persist an opt-in after it exits or dies.
    internal fun scopedRecording(context: Context, enabled: Boolean) =
        requestControl(context.applicationContext, enabled || isEnabled(context))

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED, enabled).apply()
        requestControl(context.applicationContext, enabled)
    }

    // UI never waits for the writer/MediaStore lock when logging is toggled.
    // Coalesce superseded requests; at most one worker and one pending intent.
    private fun requestControl(context: Context, enabled: Boolean) {
        if (!controls.offer(context, enabled)) return
        Thread({
            while (true) {
                val request = controls.next() ?: break
                try {
                    if (request.enabled) start(request.owner) else stop(request.owner)
                } catch (error: Exception) {
                    Log.e("PitwallDiagnostics", "Logging control failed", error)
                }
            }
        }, "PitwallDiagnosticControl").apply { isDaemon = true; start() }
    }

    private fun publishStatus(value: String, token: Int) {
        main.post { if (token == generation) status = value }
    }

    private fun start(context: Context) {
        val token: Int
        synchronized(lock) {
            if (worker?.isAlive == true) return
            token = ++generation
            publishStatus("Starting logging…", token)
            worker = Thread({ capture(context, token) }, "PitwallDiagnostics").apply { isDaemon = true; start() }
        }
    }

    private fun capture(context: Context, token: Int) {
        val timer = Timer("PitwallLogFlush", true)
        val memoryTimer = Timer("PitwallMemorySample", true)
        val heartbeat = Timer("PitwallMainHeartbeat", true)
        try {
            val child = ProcessBuilder("logcat", "-b", "main", "-b", "system", "-b", "crash",
                "-v", "threadtime", "--pid=${Process.myPid()}", "-T", "2000").redirectErrorStream(true).start()
            synchronized(lock) {
                if (token != generation) { child.destroy(); return }
                process = child
                segment = 0
                benchmarkSegmentUris.clear()
                benchmarkProfile=null
                captureId = "${Process.myPid()}-${SystemClock.elapsedRealtime()}"
                history.clear()
                openFile(context, rotate = true)
                flushLocked()
                appendQueue.start(token)
                recording = true
                windowRequest.set(null);windowArmAt=0L;windowDuration=0;windowSequence=0L;lifecycleProfile=null
                pendingWindowId=null;shellStartPending=false;shellEndPending=false;shellEndId=null;windowBusy=false
                windowStatus("Idle",token)
            }
            timer.scheduleAtFixedRate(timerTask {
                synchronized(lock) {
                    if (token != generation) return@synchronized
                    try {
                        tickPlanJWindow(context,token)
                        flushSummariesLocked(context, token)
                    } catch (e: Exception) {
                        Log.e("PitwallDiagnostics", "Periodic write failed", e)
                        child.destroy()
                    }
                }
            }, 1_000, 1_000)
            // PSS is an Android process estimate, not an addition to RSS or
            // allocator counters. Sample off the UI thread only while recording.
            memoryTimer.schedule(timerTask {
                if (token != generation) return@timerTask
                val windowId=activePlanJWindowId
                val line = runCatching { ProcessMemoryDiagnostic.sample(context) }
                    .getOrElse { "GC_PROCESS_MEMORY unavailable=${it.javaClass.simpleName}" }
                synchronized(lock) {
                    if (token == generation) runCatching { writeLocked(context, "$line"+(windowId?.let{" planJCaptureId=$it"}?:"")+"\n") }
                }
            }, 0L, 10_000L)
            publishStatus("Recording to Download/Pitwall", token)
            // API31 minimum: ApplicationExitInfo is available on every supported OS.
            val stallWatch = MainThreadStallMonitor(main)
            heartbeat.schedule(timerTask {
                if (token == generation) stallWatch.poll()
            }, 250L, 250L)
            run {
                runCatching {
                    val manager = context.getSystemService(android.app.ActivityManager::class.java)
                    manager?.getHistoricalProcessExitReasons(null, 0, 3).orEmpty().forEach { exit ->
                        append(context, "PREVIOUS_PROCESS_EXIT pid=${exit.pid} time=${Instant.ofEpochMilli(exit.timestamp)} " +
                            "reason=${exit.reason} status=${exit.status} pssKiB=${exit.pss} rssKiB=${exit.rss}")
                        if (exit.reason == android.app.ApplicationExitInfo.REASON_ANR) {
                            // This is the existing opt-in background diagnostics worker.
                            // Limit the total characters even when a trace contains an enormous line.
                            runCatching {
                                exit.traceInputStream?.bufferedReader()?.use { trace ->
                                    val bounded = readBoundedAnrTrace(trace)
                                    append(context, "ANR_TRACE pid=${exit.pid}\n" + DiagnosticRedaction.redact(bounded))
                                    append(context, "ANR_TRACE_END pid=${exit.pid} chars=${bounded.length}")
                                } ?: append(context, "ANR_TRACE_UNAVAILABLE pid=${exit.pid}")
                            }.onFailure { append(context, "ANR_TRACE_FAILED " + it.javaClass.simpleName) }
                        }
                    }
                }.onFailure { append(context, "PROCESS_EXIT_QUERY_FAILED ${it.javaClass.simpleName}") }
            }
            // Capabilities describe what the device advertises; actual decoder use is logged by playback.
            runCatching {
                MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder }
                    .filter { info -> info.supportedTypes.any { it.equals("video/hevc", true) || it.equals("video/avc", true) } }
                    .forEach { info -> append(context, "CODEC_AVAILABLE name=${info.name} types=${info.supportedTypes.joinToString()}") }
            }.onFailure { append(context, "CODEC_ENUMERATION_FAILED ${it.javaClass.simpleName}: ${it.message}") }
            child.inputStream.bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    synchronized(lock) {
                        if (token != generation) return
                        val captured = history.accept(line) ?: return@synchronized
                        writeLocked(context, "$captured\n")
                        if (" F " in captured || "FATAL EXCEPTION" in captured) flushLocked()
                    }
                }
            }
            synchronized(lock) {
                if (token == generation) {
                    sealBatteryLocked(context, false)
                    writeLocked(context, "CAPTURE_ENDED utc=${Instant.now()}\n")
                    flushSummariesLocked(context, token, closeQueue = true)
                    publishStatus("Log capture stopped. Turn off and on to retry.", token)
                }
            }
        } catch (e: Exception) {
            synchronized(lock) { if (token == generation) publishStatus("Logging error: ${e.javaClass.simpleName}. Turn off and on to retry.", token) }
            Log.e("PitwallDiagnostics", "Log capture failed", e)
        } finally {
            heartbeat.cancel()
            memoryTimer.cancel()
            timer.cancel()
            synchronized(lock) {
                if (token == generation) {
                    recording = false
                    pendingWindowId=null;shellStartPending=false;shellEndPending=false;shellEndId=null;windowBusy=false
                    runCatching { if (writer != null) sealBatteryLocked(context, false) }
                    batteryCapture = null
                    runCatching { if (writer != null) flushSummariesLocked(context, token, closeQueue = true) }
                    appendQueue.drain(token, close = true)
                    runCatching { writer?.close() }; writer = null
                    process?.destroy(); process = null
                    worker = null
                }
            }
        }
    }

    private fun openFile(context: Context, rotate: Boolean = false) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val resolver = context.contentResolver
        var uri = if (rotate) null else prefs.getString(URI, null)?.let(Uri::parse)
        var size = uri?.let { existing ->
            runCatching { resolver.query(existing, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) it.getLong(0) else null
            } }.getOrNull()
        }
        if (uri == null || size == null || size > MAX_BYTES - 2_048L) {
            val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC).format(Instant.now())
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "pitwall-${benchmarkProfile?.let{it+"-"}?:""}$stamp.log")
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, benchmarkProfile?.let{"Download/Pitwall/Benchmark/$it/"}?:"Download/Pitwall/")
            }
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create a log in Download/Pitwall")
            size = 0L
            prefs.edit().putString(URI, uri.toString()).apply()
        }
        benchmarkSegmentUris.add(uri)
        val output = resolver.openOutputStream(uri, "wa") ?: error("Could not open diagnostic log")
        writer = BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8))
        bytes = size
        segment++
        writeSafe("\n=== PITWALL_CAPTURE id=$captureId segment=$segment utc=${Instant.now()} uptimeMs=${SystemClock.elapsedRealtime()} ===\n")
        writeSafe("PITWALL_SOURCE sha=${BuildConfig.SOURCE_SHA}\n")
        writeSafe("${CrashReports.about()} · build=${BuildConfig.BUILT_AT} · device=${Build.DEVICE}\n")
        writeSafe("Scope: app process logcat, buffers main/system/crash. Surface timeout repeats are counted.\n")
        if (rotate) {
            writeSafe("=== CONTEXT FROM PRIOR SEGMENTS ===\n")
            history.context().forEach { writeSafe("$it\n") }
            writeSafe("=== END CONTEXT ===\n")
        }
    }

    private fun writeSafe(text: String, size: Int = diagnosticUtf8Size(text)) {
        writer?.write(text)
        bytes += size
        dirty = true
    }

    private fun flushLocked() {
        if (dirty) writer?.flush()
        dirty = false
    }

    private fun flushSummariesLocked(context: Context, token: Int, closeQueue: Boolean = false) {
        val started = System.nanoTime()
        val pending = appendQueue.drain(token, close = closeQueue)
        val encoded = System.nanoTime()
        pending.lines.forEach { writeLocked(context, "$it\n") }
        if (pending.rejected > 0)
            writeLocked(context, "DIAGNOSTIC_DIRECT_QUEUE_OVERFLOW rejected=${pending.rejected}\n")
        val written = System.nanoTime()
        if (written-started >= 16_000_000L)
            writeLocked(context, "A11_LOG_BATCH count=${pending.lines.size} encodeUs=${(encoded-started)/1000} writeUs=${(written-encoded)/1000}\n")
        history.drain().forEach { writeLocked(context, "$it\n") }
        flushLocked()
    }

    private fun writeLocked(context: Context, text: String) {
        val safe = DiagnosticRedaction.redact(text.take(64 * 1024))
        val encodedSize = diagnosticUtf8Size(safe)
        if (bytes > 0 && bytes + encodedSize > MAX_BYTES) {
            writer?.close(); writer = null
            openFile(context, rotate = true)
        }
        writeSafe(safe, encodedSize)
        history.retain(safe.trimEnd())
    }

    /** A completed snapshot has no subsequent writers. Keep serialization
     * off the UI/GL path, with the ordinary bounded queue as a burst fallback. */
    internal fun appendTrial(snapshot: CameraTrial) {
        if (!appendQueue.offerFinished { snapshot.checkpoint() })
            appendQueue.offer(snapshot.checkpoint())
    }

    internal fun appendSelection(snapshot: org.json.JSONObject) {
        if (!appendQueue.offerFinished { "SELECTION_RESULT $snapshot" })
            appendQueue.offer("SELECTION_RESULT $snapshot")
    }

    internal fun appendMediaEvidence(epoch: Int, record: String) {
        if (recording) appendQueue.offerCurrent(epoch, record)
    }

    /** Normal producers never take the disk writer lock. Fatal crash capture is durable best effort. */
    fun append(context: Context, text: String) {
        if (!text.startsWith("FATAL EXCEPTION")) {
            appendQueue.offer(text)
            return
        }
        synchronized(lock) {
            if (writer == null) return
            runCatching {
                flushSummariesLocked(context.applicationContext, generation)
                writeLocked(context.applicationContext, "$text\n")
                flushLocked()
            }
        }
    }

    /** Each command is saved independently; no shell output is interpreted as
     * zero usage when missing, truncated, timed out, or denied. */
    private fun writeShellSnapshotLocked(context:Context,id:String,phase:String,result:Result<org.json.JSONObject>){
        val payload=result.getOrNull()
        if(payload==null){
            writeLocked(context,"PLAN_J_SHELL_SNAPSHOT captureId=$id phase=$phase status=UNAVAILABLE reason=${DiagnosticRedaction.redact(result.exceptionOrNull()?.let{it.javaClass.simpleName+": "+it.message.orEmpty()}.orEmpty()).replace('\n',' ').take(1000)}\n")
            return
        }
        val own=runCatching{java.io.File("/proc/self/smaps_rollup").bufferedReader().use{it.readText().take(16000)}}
        writeLocked(context,"PLAN_J_SELF_SMAPS "+org.json.JSONObject().put("captureId",id).put("phase",phase).put("status",if(own.isSuccess)"OK" else "UNAVAILABLE").put("text",own.getOrNull()?:own.exceptionOrNull()?.javaClass?.simpleName)+"\n")
        val commands=payload.getJSONArray("commands")
        for(i in 0 until commands.length()){
            val command=commands.getJSONObject(i)
            command.put("captureId",id).put("phase",phase).put("pid",payload.getInt("pid"))
                .put("shellUid",payload.getInt("shellUid")).put("elapsedMs",payload.getLong("elapsedMs"))
                .put("servicePid",payload.optInt("servicePid",-1))
            // Preserve original redaction and avoid an unbounded raw line.
            command.put("text",DiagnosticRedaction.redact(command.optString("text")))
            writeLocked(context,"PLAN_J_SHELL_SNAPSHOT $command\n")
        }
    }
    private fun snapshotIdentityComplete(result:Result<org.json.JSONObject>):Boolean=runCatching{
        val payload=result.getOrThrow()
        check(payload.getInt("pid")==Process.myPid()&&payload.getInt("shellUid")==2000)
        val commands=payload.getJSONArray("commands")
        val required=setOf("meminfo","model","fingerprint","sdk","abi","qemu","apk_sha256")
        val valid=mutableSetOf<String>()
        for(i in 0 until commands.length()){
            val command=commands.getJSONObject(i)
            val name=command.getString("name");val text=command.getString("text").trim()
            // ro.kernel.qemu may legitimately be absent on a physical phone.
            val contentOk=when(name){
                "qemu"->text.isEmpty()||text=="0"
                "apk_sha256"->text.substringBefore(' ').matches(Regex("[0-9a-f]{64}"))
                "fingerprint"->text==Build.FINGERPRINT
                "sdk"->text==Build.VERSION.SDK_INT.toString()
                else->text.isNotBlank()
            }
            if(command.getInt("exit")==0&&!command.getBoolean("timeout")&&!command.getBoolean("truncated")&&contentOk)valid.add(name)
        }
        valid.containsAll(required)
    }.getOrDefault(false)
    private fun tickPlanJWindow(context:Context,token:Int){
        val now=SystemClock.elapsedRealtime()
        if(shellStartPending&&now>=shellDeadline){
            shellStartPending=false
            if(autoWindow){
                windowShellStartComplete=false
                windowArmAt=now
                writeLocked(context,"PLAN_J_SHELL_SNAPSHOT captureId=$pendingWindowId phase=START status=TIMEOUT\n")
            }else{
                pendingWindowId=null;windowArmAt=0L;windowDuration=0;windowBusy=false
                completeWindow("Recording not started: system snapshot timed out; disable enhanced diagnostics to retry",token,context,false)
            }
        }
        if(shellEndPending&&now>=shellDeadline){
            shellEndPending=false;shellEndId=null;windowBusy=false
            completeWindow("App recording saved. System snapshot timed out.",token,context,true)
        }
        windowRequest.getAndSet(null)?.let{request->
            val seconds=request.seconds
            if(seconds==0){
                autoWindow=false;automatedWindowGate.clear()
                if(shellEndPending){shellEndPending=false;shellEndId=null;windowBusy=false;completeWindow("Cancelled; incomplete system evidence",token,null,false)}else{
                    sealBatteryLocked(context,false);windowArmAt=0L;windowDuration=0
                    pendingWindowId=null;shellStartPending=false;windowBusy=false
                    completeWindow("Cancelled; incomplete evidence",token,null,false)
                }
            }else if(batteryCapture==null&&windowArmAt==0L&&!shellEndPending&&ShizukuDiagnostics.operationActive){
                completeWindow("System diagnostics busy; finish or disable enhanced diagnostics before recording",token,context,false)
            }else if(batteryCapture==null && windowArmAt==0L && !shellEndPending && !ShizukuDiagnostics.traceActive){
                latestWindowSeal=null;windowShellStartComplete=false
                lifecycleProfile=request.lifecycleProfile
                autoWindow=request.automated;automatedWindowGate.clear()
                windowDuration=seconds;windowArmAt=if(autoWindow||lifecycleProfile!=null)now else now+20_000L
                windowBusy=true
                val id="$captureId-J${++windowSequence}"
                pendingWindowId=id
                // Run before the settle interval, not during the measured battery window.
                // Startup/seek is announced only when its action window opens.
                shellDeadline=now+90_000L
                shellStartPending=ShizukuDiagnostics.snapshot{result->
                    synchronized(lock){
                        if(token==generation&&pendingWindowId==id&&writer!=null&&shellStartPending){
                            windowShellStartComplete=runCatching{writeShellSnapshotLocked(context,id,"START",result);flushLocked();snapshotIdentityComplete(result)}.getOrDefault(false)
                            runCatching{check(windowShellStartComplete)}
                                .onFailure{Log.w("PitwallDiagnostics","Shell snapshot write failed",it)}
                            shellStartPending=false
                            windowArmAt=maxOf(windowArmAt,SystemClock.elapsedRealtime()+if(!autoWindow&&lifecycleProfile==null)5_000L else 0L)
                        }
                    }
                }
                if(!shellStartPending)writeLocked(context,"PLAN_J_SHELL_SNAPSHOT captureId=$id phase=START status=NOT_REQUESTED_OR_UNAVAILABLE\n")
                windowStatus(if(shellStartPending)"Armed: gathering system evidence; close controls" else if(lifecycleProfile!=null)"Armed: startup/seek action window" else if(autoWindow)"Armed: waiting for benchmark seek and release" else "Armed: close controls and allow 20 seconds to settle",token)
            }
        }
        if(windowArmAt!=0L && now>=windowArmAt && !shellStartPending){
            if(autoWindow&&!automatedWindowGate.released()){
                automatedWindowGate.arm()
                // The controller seeks and settles only after the snapshot is complete.
                // No timed window starts until the controller releases it.
                return
            }
            val snapshot=PlanJRuntimeSnapshot.line
            val ready=listOf("status=ACTIVATED ","status=ORIGINAL ","status=NO_ACTIVE_HUD ").any{snapshot.contains(it)}
            if(lifecycleProfile==null && (!ready || snapshot.contains(" playing=false") || snapshot.contains(" chrome=true"))){
                if(now-windowArmAt>=40_000L){windowArmAt=0L;windowDuration=0;pendingWindowId=null;windowBusy=false;completeWindow("Recording not started: renderer/workload not ready",token,context,false)}
            }else{
                windowArmAt=0L;automatedWindowGate.clear()
                val id=checkNotNull(pendingWindowId);pendingWindowId=null
                batteryWindowId=id;batteryCapture=PlanJBatteryCapture(context,id)
                windowDeadline=now+windowDuration*1_000L;windowNextSample=now
                writeLocked(context,"PLAN_J_WINDOW_BEGIN captureId=$id uptimeMs=$now durationSeconds=$windowDuration\n")
                lifecycleProfile?.let{profile->
                    writeLocked(context,"PLAN_J_LIFECYCLE_BEGIN captureId=$id uptimeMs=$now profile=$profile sourceSha=${BuildConfig.SOURCE_SHA} pid=${Process.myPid()}\n")
                }
                windowStatus(if(lifecycleProfile!=null)"Recording startup/seek: open replay or seek now; 120 seconds" else "Recording $windowDuration seconds",token,if(lifecycleProfile!=null)context else null)
            }
        }
        val id=batteryWindowId?:return
        writeLocked(context,PlanJRuntimeSnapshot.line+" captureId="+id+" uptimeMs="+now+"\n")
        val first=batteryCapture?.firstElapsedMs
        if(first!=null && now>=first+windowDuration*1_000L){
            val seconds=windowDuration
            val saved=sealBatteryLocked(context,true)
            // Timer owns the writer lock; no storage operation is posted to main.
            val flushed=saved && runCatching{checkNotNull(writer);flushSummariesLocked(context,token)}.isSuccess
            val length=if(seconds<60)"$seconds-second" else "${seconds/60}-minute"
            if(flushed){
                shellDeadline=now+90_000L
                shellEndId=id
                shellEndPending=ShizukuDiagnostics.snapshot{result->
                    synchronized(lock){
                        if(token==generation&&writer!=null&&shellEndPending&&shellEndId==id){
                            val enhancedSaved=runCatching{writeShellSnapshotLocked(context,id,"END",result);flushLocked()}.isSuccess
                            shellEndPending=false;shellEndId=null;windowBusy=false
                            latestWindowSeal=latestWindowSeal?.copy(shellComplete=windowShellStartComplete&&enhancedSaved&&snapshotIdentityComplete(result))
                            val extra=if(enhancedSaved&&result.isSuccess)" System snapshot saved; unavailable probes are marked in logs." else " System evidence unavailable or incomplete."
                            completeWindow("$length recording complete. Saved in Download/Pitwall.$extra",token,context,true)
                        }
                    }
                }
                if(shellEndPending)windowStatus("Recording complete; saving system evidence",token)
                else{
                    runCatching{writeLocked(context,"PLAN_J_SHELL_SNAPSHOT captureId=$id phase=END status=NOT_REQUESTED_OR_UNAVAILABLE\n");flushLocked()}
                    windowBusy=false
                    completeWindow("$length recording complete. Saved in Download/Pitwall.",token,context,true)
                }
            }else{windowBusy=false;completeWindow("Recording could not be saved completely.",token,context,false)}
            return
        }
        if(first==null && now>=windowDeadline){
            sealBatteryLocked(context,false);windowBusy=false;completeWindow("Capture failed: no battery samples",token,context,false);return
        }
        if(now>=windowNextSample){
            windowNextSample=now+PlanJBatteryEvidence.CADENCE_MS
            runCatching{batteryCapture?.sample{writeLocked(context,"$it\n")}}.onFailure{
                batteryCapture?.missed();writeLocked(context,"PLAN_J_BATTERY_ERROR stage=sample type=${it.javaClass.simpleName}\n")
            }
        }
    }

    private fun sealBatteryLocked(context: Context, sealed: Boolean):Boolean {
        val capture = batteryCapture.also { batteryCapture = null }
        val requested=windowDuration
        val id=batteryWindowId
        latestWindowSeal=null
        val lifecycle=lifecycleProfile
        batteryWindowId=null;windowArmAt=0L;windowDuration=0;lifecycleProfile=null;autoWindow=false;automatedWindowGate.clear()
        if(capture==null)return false
        val result=runCatching {
            checkNotNull(writer)
            val evidence=capture.finish(sealed) { writeLocked(context, "$it\n") }
            if(sealed&&id!=null&&evidence.durationMs>=requested*1000L&&evidence.sampleCount>=2){
                latestWindowSeal=WindowSeal(id,evidence.durationMs,evidence.sampleCount,evidence.continuous,evidence.dropped)
                writeLocked(context,"PLAN_J_WINDOW_END captureId=$id durationMs=${evidence.durationMs} samples=${evidence.sampleCount} continuous=${evidence.continuous} dropped=${evidence.dropped} sealed=true\n")
            }
            if(lifecycle!=null&&id!=null)writeLocked(context,"PLAN_J_LIFECYCLE_END captureId=$id uptimeMs=${SystemClock.elapsedRealtime()} sealed=$sealed\n")
        }.onFailure { runCatching{writeLocked(context, "PLAN_J_BATTERY_ERROR stage=seal type=${it.javaClass.simpleName}\n")} }
        return result.isSuccess && sealed && latestWindowSeal!=null
    }

    private fun stop(context: Context) {
        ShizukuDiagnostics.cancelTrace()
        val stoppedToken: Int
        synchronized(lock) {
            val oldToken = generation
            stoppedToken = ++generation
            recording = false
            windowRequest.set(null);windowArmAt=0L;windowDuration=0;autoWindow=false;automatedWindowGate.clear()
            pendingWindowId=null;shellStartPending=false;shellEndPending=false;shellEndId=null;windowBusy=false
            runCatching {
                if (writer != null) {
                    sealBatteryLocked(context, false)
                    flushSummariesLocked(context, oldToken, closeQueue = true)
                    writeLocked(context, "=== Logging stopped ${Instant.now()} ===\n")
                    flushLocked()
                }
            }
            appendQueue.drain(oldToken, close = true)
            runCatching { writer?.close() }
            writer = null
            process?.destroy(); process = null
            worker = null
        }
        windowStatus("Idle",stoppedToken)
        publishStatus("Logging is off", stoppedToken)
    }

}

/** Match String.toByteArray(UTF_8).size without allocating a second full
 * encoded copy before the existing UTF-8 writer encodes the same string.
 * The Java UTF-8 encoder replaces malformed UTF-16 code units with one byte.
 * Diagnostic callers cap each input at 64 Ki UTF-16 units.
 */
internal fun diagnosticUtf8Size(text: String): Int {
    var bytes = 0
    var index = 0
    while (index < text.length) {
        val c = text[index++]
        bytes += when {
            c.code <= 0x7f -> 1
            c.code <= 0x7ff -> 2
            Character.isHighSurrogate(c) -> {
                if (index < text.length && Character.isLowSurrogate(text[index])) {
                    index++
                    4
                } else 1
            }
            Character.isLowSurrogate(c) -> 1
            else -> 3
        }
    }
    return bytes
}

/** Remove common credentials and signed addresses before writing public Downloads files. */
internal object DiagnosticRedaction {
    private val patterns = listOf(
        Regex("""(?i)https?://[^\s"'<>]+""") to "[URL]",
        Regex("(?i)\\b(bearer)\\s+[^\\s,;]+") to "$1 [redacted]",
        Regex("(?i)\\b(cookie|set-cookie|authorization)\\s*[:=][^\\r\\n]*") to "$1=[redacted]",
        Regex("(?i)([\"']?(?:ascendontoken|subscription[_-]?token|entitlementtoken|access[_-]?token|refresh[_-]?token|password|session[_-]?token)[\"']?\\s*[:=]\\s*[\"']?)[^\\s,;\"'}]+") to "$1[redacted]",
        Regex("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b") to "[token]",
    )

    fun redact(text: String): String = patterns.fold(text) { value, (pattern, replacement) ->
        pattern.replace(value, replacement)
    }
}

/** One serial control drain; superseded toggles do not accumulate or race disk ownership. */
internal class DiagnosticControlMailbox<T> {
    data class Request<T>(val owner: T, val enabled: Boolean)
    private var pending: Request<T>? = null
    private var draining = false
    @Synchronized fun offer(owner: T, enabled: Boolean): Boolean {
        pending = Request(owner, enabled)
        if (draining) return false
        draining = true
        return true
    }
    @Synchronized fun next(): Request<T>? {
        val result = pending
        pending = null
        if (result == null) draining = false
        return result
    }
}
