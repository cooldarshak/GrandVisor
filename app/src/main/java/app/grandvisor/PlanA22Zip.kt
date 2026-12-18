package app.grandvisor

import android.content.Context
import android.os.SystemClock
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.FileNotFoundException
import android.net.Uri
import android.util.AtomicFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeoutOrNull

/** Stream local, already redacted diagnostic segments without allocating the
 * whole log archive. Missing segments stay visible in the inventory. */
internal object PlanA22Zip {
    private val terminalWorker = AtomicBoolean()
    val terminalWorkerBusy: Boolean get() = terminalWorker.get()

    /** A stalled MediaStore call may finish late. Keep its one worker owned
     * until it returns and never let the viewer wait beyond its budget. */
    internal suspend fun <T : Any> awaitTerminalIo(limitMs: Long, work: () -> T): T? {
        if (limitMs <= 0L || !terminalWorker.compareAndSet(false, true)) return null
        val reply = CompletableDeferred<Result<T>>()
        try {
            Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
                val result = runCatching(work)
                terminalWorker.set(false)
                reply.complete(result)
            })
        } catch (error: Exception) {
            terminalWorker.set(false)
            throw error
        }
        return withTimeoutOrNull(limitMs) { reply.await().getOrThrow() }
    }

    internal fun verifyArchive(input:java.io.InputStream, expected:ByteArray):Boolean {
        val actual = java.security.MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) return false
            actual.update(buffer,0,read)
        }
        return java.security.MessageDigest.isEqual(expected,actual.digest())
    }
    private fun slot(short: Boolean) = if (short) "plan-a31" else "plan-a22"
    private fun archivePrefix(short: Boolean) = if (short) "GrandVisor-A31" else "GrandVisor-A22"
    private fun qualification(report: JSONObject) =
        report.optString("campaignMode") == PlanA22CampaignMode.QUALIFICATION.name
    private fun journal(context: Context, short: Boolean) = AtomicFile(File(context.filesDir, "${slot(short)}-last.json"))
    private fun terminalFile(context: Context, short: Boolean) = AtomicFile(File(context.filesDir, "${slot(short)}-terminal.json"))
    private fun launchFile(context: Context) = AtomicFile(File(context.filesDir,"plan-a22-admission.json"))
    private val launchLock = Any()

    private fun launchEvents(file: AtomicFile): JSONArray = runCatching {
        file.openRead().use { input ->
            check(input.channel.size() in 1..32_768)
            JSONObject(input.bufferedReader().readText()).getJSONArray("events")
        }
    }.getOrDefault(JSONArray())

    /** Called by the serial admission writer. Keep this separate from campaign and export IO. */
    fun recordLaunch(context: Context, event: JSONObject) = synchronized(launchLock) {
        val file = launchFile(context)
        val previous = launchEvents(file)
        val events = JSONArray()
        for (index in maxOf(0, previous.length() - 31) until previous.length())
            previous.optJSONObject(index)?.let { events.put(it) }
        write(file, JSONObject().put("events", events.put(event)))
    }

    fun lastLaunchMessage(context: Context): String? = synchronized(launchLock) {
        val events = launchEvents(launchFile(context))
        val last = events.optJSONObject(events.length() - 1) ?: return@synchronized null
        if (last.optString("phase") in setOf("CHECKING","STARTING","RUNNING") &&
            last.optString("processSession") != PlanA22Launch.processSession)
            return@synchronized "Previous benchmark interrupted during ${last.optString("phase").lowercase()}. Check saved progress before resuming."
        last.optString("reason").takeIf { it.isNotBlank() }
    }

    private fun stageFile(context: Context, short: Boolean) = AtomicFile(File(context.filesDir, "${slot(short)}-stage.json"))

    /** A small durable marker independent of the large whole-arm checkpoint. */
    @Synchronized fun recordStage(context: Context, run: Long, session: String, action: String, index: Int,
                                  short: Boolean = false): Boolean {
        val elapsed = SystemClock.elapsedRealtime() - run
        if (elapsed < 0L || action.isBlank() || action.length > 200 || index < 0) return false
        return runCatching {
            write(stageFile(context, short),JSONObject().put("run",run).put("session",session)
                .put("action",action).put("actionIndex",index).put("elapsedMs",elapsed))
        }.isSuccess
    }

    private fun recoverStage(context: Context, report: JSONObject) {
        if (report.optString("result") != "IN_PROGRESS") return
        val session = report.optString("stageSession").takeIf { it.isNotBlank() } ?: return
        val event = runCatching {
            stageFile(context, qualification(report)).openRead().use { stream ->
                check(stream.channel.size() in 1L..2_048L)
                JSONObject(stream.bufferedReader().readText())
            }
        }.getOrNull() ?: return
        val action = event.optString("action").takeIf { it.isNotBlank() && it.length <= 200 } ?: return
        val elapsed = event.optLong("elapsedMs",-1)
        val checkpointMs = report.optLong("checkpointElapsedMs",-1)
        if (event.optString("session") != session ||
            event.optLong("run",-1) != report.optLong("run",-2) ||
            event.optInt("actionIndex",-1) < (report.optJSONArray("actions")?.length() ?: 0) ||
            checkpointMs < 0 || elapsed < checkpointMs) return
        report.put("lastStage",action)
            .put("interruptedStage",JSONObject().put("action",action)
                .put("actionIndex",event.getInt("actionIndex")).put("elapsedMs",elapsed)
                .put("scope","START_RECORDED_COMPLETION_UNKNOWN"))
    }

    private fun write(file:AtomicFile, value:JSONObject) {
        val output=file.startWrite()
        try{output.write(value.toString().toByteArray(Charsets.UTF_8));file.finishWrite(output)}
        catch(error:Exception){file.failWrite(output);throw error}
    }

    internal fun terminalReceipt(run:Long,budgetMs:Long,elapsedMs:Long,exported:Boolean,result:String):JSONObject {
        val withinBudget=elapsedMs in 0..budgetMs
        return JSONObject().put("run",run).put("elapsedThroughZipPublicationMs",elapsedMs)
            .put("budgetMs",budgetMs).put("zipPublished",exported)
            .put("withinBudget",withinBudget).put("measurementResult",result)
            .put("result",when {
                !exported->"PARTIAL: benchmark ZIP export failed"
                !withinBudget->"PARTIAL: end-to-end benchmark exceeded budget"
                else->result
            })
    }

    fun finish(context:Context,run:Long,budgetMs:Long,report:JSONObject):JSONObject {
        val short = qualification(report)
        if (report.optInt("terminalProtocol")==1)
            report.put("terminalAttempt",java.util.UUID.randomUUID().toString())
        val checkpointSaved=runCatching{checkpoint(context,report)}.isSuccess
        val archiveHash=runCatching{save(context,run,report)}.getOrNull()
        val exported=archiveHash!=null
        val receipt=terminalReceipt(run,budgetMs,SystemClock.elapsedRealtime()-run,exported,report.getString("result"))
            .put("checkpointSaved",checkpointSaved).put("archiveSha256",archiveHash ?: JSONObject.NULL)
            .put("apkSha256",report.opt("apkSha256") ?: JSONObject.NULL)
            .put("sourceSha",report.opt("sourceSha") ?: JSONObject.NULL).put("a31Qualification", short)
        if (report.optInt("terminalProtocol")==1) {
            receipt.put("terminalPhase","ZIP_FINISHED").put("terminalAttempt",report.getString("terminalAttempt"))
                .put("cleanupStartedMs",report.opt("cleanupStartedMs"))
                .put("cleanupFinishedMs",report.opt("cleanupFinishedMs"))
                .put("catalogueFrameMs",report.opt("catalogueFrameMs") ?: JSONObject.NULL)
            if (!report.optBoolean("terminalViewerSelectionCleared") || report.isNull("catalogueFrameMs"))
                receipt.put("result","PARTIAL: catalogue return unconfirmed")
        }
        receipt.put("archiveReadbackVerified",exported).put("terminalReceiptSaved",true)
        if (!checkpointSaved) receipt.put("result","PARTIAL: private checkpoint unavailable")
        if(runCatching{write(terminalFile(context, short),receipt)}.isFailure)
            receipt.put("terminalReceiptSaved",false).put("result","PARTIAL: terminal receipt unavailable")
        // The archive cannot include its own publication time. Make the
        // durable endpoint available beside it without requiring a re-export.
        if (exported) {
            val published = runCatching { publishReceipt(context,run,receipt) }.isSuccess
            receipt.put("publicReceiptSaved",published)
            if (!published) receipt.put("result","PARTIAL: ZIP saved, timing receipt unavailable")
        }
        val throughReceipt=SystemClock.elapsedRealtime()-run
        receipt.put("elapsedThroughReceiptAttemptMs",throughReceipt)
        if (report.optInt("terminalProtocol")==1) {
            receipt.put("terminalPhase","AWAITING_NOTIFICATION")
            if (throughReceipt !in 0..budgetMs && receipt.optBoolean("withinBudget") && exported)
                receipt.put("result","PARTIAL: receipt exceeded campaign budget")
        }
        if (runCatching { write(terminalFile(context, short),receipt) }.isFailure)
            receipt.put("terminalReceiptSaved",false).put("result","PARTIAL: terminal receipt unavailable")
        return receipt
    }

    /** Persist completion separately from the ZIP and its publication. A late
     * worker must never rewrite a newer campaign or claim its notification. */
    @Synchronized fun complete(context:Context,receipt:JSONObject,toast:Boolean,elapsedMs:Long):Boolean {
        val short = receipt.optBoolean("a31Qualification")
        val terminal = terminalFile(context, short)
        val persisted = runCatching {
            terminal.openRead().bufferedReader().use { JSONObject(it.readText()) }
        }.getOrNull() ?: return false
        if (persisted.optString("terminalPhase")!="AWAITING_NOTIFICATION" ||
            persisted.optString("terminalAttempt").isBlank() ||
            listOf("run","terminalAttempt","sourceSha","apkSha256","archiveSha256","elapsedThroughReceiptAttemptMs").any {
                persisted.optString(it)!=receipt.optString(it)
            }) return false
        val ordered=elapsedMs>=persisted.getLong("elapsedThroughReceiptAttemptMs") &&
            persisted.optLong("cleanupStartedMs",-1) in 0..persisted.optLong("cleanupFinishedMs",-1) &&
            persisted.getLong("cleanupFinishedMs") <= persisted.optLong("catalogueFrameMs",-1) &&
            persisted.getLong("catalogueFrameMs") <= persisted.getLong("elapsedThroughZipPublicationMs")
        val within=ordered && elapsedMs<=persisted.getLong("budgetMs")
        persisted.put("elapsedThroughNotificationMs",elapsedMs).put("notificationDispatched",toast)
            .put("terminalPhase","FINISHED").put("terminalWithinBudget",within)
        if (!persisted.getString("result").startsWith("PARTIAL")) when {
            !toast -> persisted.put("result","PARTIAL: notification failed")
            !ordered -> persisted.put("result","PARTIAL: terminal timing unavailable")
            !within -> persisted.put("result","PARTIAL: terminal actions exceeded campaign budget")
        }
        if (runCatching { write(terminal,persisted) }.isFailure) return false
        // The independent ZIP receipt cannot attest to actions performed after its own publication.
        if (persisted.optBoolean("publicReceiptSaved")) {
            val published=runCatching {
                BenchmarkPublication.write(context,"${archivePrefix(short)}-${persisted.getLong("run")}-completion.json","application/json") {
                    it.write(persisted.toString().toByteArray(Charsets.UTF_8))
                }
            }.isSuccess
            persisted.put("publicCompletionSaved",published)
            if (runCatching { write(terminal,persisted) }.isFailure) return false
        }
        receipt.put("result",persisted.getString("result"))
        return true
    }

    private fun publishReceipt(context:Context,run:Long,receipt:JSONObject) {
        BenchmarkPublication.write(context,"${archivePrefix(receipt.optBoolean("a31Qualification"))}-$run-receipt.json","application/json") {
            it.write(receipt.toString().toByteArray(Charsets.UTF_8))
        }
    }

    private fun withTerminalReceipt(context:Context,report:JSONObject):JSONObject {
        recoverStage(context,report)
        val receipt=runCatching {
            terminalFile(context, qualification(report)).openRead().bufferedReader().use { JSONObject(it.readText()) }
        }.getOrNull()
        if (report.optInt("terminalProtocol")==1) report.remove("terminalArchiveReceipt")
        if(receipt!=null && (report.optInt("terminalProtocol")!=1 ||
                (report.optString("terminalAttempt").isNotBlank() &&
                 report.optString("terminalAttempt")==receipt.optString("terminalAttempt"))) &&
            receipt.optLong("run",-1)==report.optLong("run",-2) &&
            listOf("sourceSha","apkSha256").all { !receipt.has(it) || receipt.optString(it)==report.optString(it) })
            report.put("terminalArchiveReceipt",receipt)
        if (report.optInt("terminalProtocol")==1 &&
            report.optJSONObject("terminalArchiveReceipt")?.optString("terminalPhase")!="FINISHED") {
            val pending=report.optJSONObject("terminalArchiveReceipt") ?: report
            if (!pending.optString("result").startsWith("PARTIAL"))
                pending.put("result","PARTIAL: campaign interrupted before final acknowledgement")
        }
        return report
    }
    @Synchronized fun checkpoint(context:Context,report:JSONObject) {
        val started = report.optLong("run",-1L)
        if (started > 0) report.put("checkpointElapsedMs",SystemClock.elapsedRealtime()-started)
        val envelope=JSONObject().put("report",report).put("segments",JSONArray(DiagnosticLogs.benchmarkSegments().map{it.toString()}))
        write(journal(context, qualification(report)),envelope)
    }
    private fun readEnvelope(file: AtomicFile): JSONObject = file.openRead().use { stream ->
        check(stream.channel.size() in 1..64L * 1024 * 1024) { "Invalid benchmark checkpoint size" }
        JSONObject(stream.bufferedReader().readText())
    }
    private fun readEnvelope(context:Context, short: Boolean):JSONObject? =
        runCatching { readEnvelope(journal(context, short)) }.getOrNull()

    sealed interface ResumeCheckpoint {
        data object Missing : ResumeCheckpoint
        data object Unreadable : ResumeCheckpoint
        data class Saved(val report: JSONObject) : ResumeCheckpoint
    }

    @Synchronized fun readForResume(context: Context, short: Boolean = false): ResumeCheckpoint {
        val file = journal(context, short)
        return try {
            val report = readEnvelope(file).getJSONObject("report")
            ResumeCheckpoint.Saved(withTerminalReceipt(context, report))
        } catch (_: FileNotFoundException) {
            if (file.baseFile.exists()) ResumeCheckpoint.Unreadable else ResumeCheckpoint.Missing
        } catch (_: Exception) {
            ResumeCheckpoint.Unreadable
        }
    }
    @Synchronized fun readLast(context:Context, short: Boolean = false):JSONObject?=readEnvelope(context, short)?.optJSONObject("report")
        ?.let{withTerminalReceipt(context,it)}
    @Synchronized fun exportLast(context:Context, short: Boolean = false):Boolean {
        if (terminalWorkerBusy) return false
        val envelope=readEnvelope(context, short)?:return false
        val report=withTerminalReceipt(context,envelope.getJSONObject("report"))
        val segments=envelope.getJSONArray("segments")
        save(context,report.getLong("run"),report,(0 until segments.length()).map{Uri.parse(segments.getString(it))})
        return true
    }
    fun save(context:Context,run:Long,report:JSONObject,segments:List<Uri> = DiagnosticLogs.benchmarkSegments()):String {
        val resolver=context.contentResolver
        return BenchmarkPublication.write(context,"${archivePrefix(qualification(report))}-$run.zip","application/zip") { stream ->
            ZipOutputStream(stream).use { zip ->
                fun entry(name:String,text:String){
                    zip.putNextEntry(ZipEntry(name));zip.write(text.toByteArray(Charsets.UTF_8));zip.closeEntry()
                }
                zip.setLevel(java.util.zip.Deflater.BEST_SPEED)
                entry("summary.json",report.toString())
                report.optJSONObject("qualification")?.let { entry("a31-checkpoints.json", it.toString()) }
                report.optJSONObject("authorityManifest")?.let { entry("a31-ownership-manifest.json", it.toString()) }
                for((name,key) in listOf("comparison-results.json" to "comparisons",
                    "resumed-whole-pair-receipts.json" to "sealedPairReceipts","playback-continuity.json" to "continuity","playback-transition-timings.json" to "actions",
                    "map-position-results.json" to "mapGeometry","native-activation-results.json" to "cells",
                    "hud-cpu-results.json" to "hudCpuEffects")){
                    entry(name,report.opt(key)?.toString()?:"null")
                }
                val missing=org.json.JSONArray()
                for((index,segment) in segments.withIndex()){
                    val input=runCatching{resolver.openInputStream(segment)}.getOrNull()
                    if(input==null){missing.put(index);continue}
                    zip.putNextEntry(ZipEntry("logs/segment-$index.log"))
                    input.use{it.copyTo(zip,64*1024)}
                    zip.closeEntry()
                }
                entry("device-information.json",report.optJSONObject("deviceQualification")?.toString()?:"null")
                entry("build-identity.json",JSONObject().put("sourceSha",report.opt("sourceSha")).put("apkSha256",report.opt("apkSha256")).toString())
                entry("failed-and-skipped-tests.json",JSONArray().also{out->
                    for((key,pass) in listOf("cells" to "OBSERVED","actions" to "READY",
                        "continuity" to "OBSERVED_INTERNAL_ONLY","baselineWindows" to "OBSERVED")){
                        val rows=report.optJSONArray(key)?:continue
                        for(i in 0 until rows.length()){
                            val row=rows.getJSONObject(i)
                            if(row.optString("result")==pass)continue
                            out.put(JSONObject().put("section",key).put("index",i).put("result",row.opt("result"))
                                .put("reason",row.opt("reason")).put("id",row.opt("cell")?:row.opt("action")?:row.opt("name")))
                        }
                    }
                }.toString())
                entry("log-inventory.json",JSONObject().put("missingSegments",missing)
                    .put("scope","CURRENT_DIAGNOSTIC_CAPTURE_NOT_PHYSICAL_WITNESS").toString())
                entry("archive-write-timing.json",report.optJSONObject("terminalArchiveReceipt")?.toString()?:JSONObject()
                    .put("runElapsedAtLastEntryMs",SystemClock.elapsedRealtime()-run)
                    .put("scope","BEFORE_ZIP_CLOSE_AND_DOWNLOAD_PUBLICATION").toString())
            }
        }
    }
}
