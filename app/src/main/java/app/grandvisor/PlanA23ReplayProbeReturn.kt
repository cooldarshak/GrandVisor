package app.grandvisor

import android.content.Context
import android.widget.Toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Main-process receipt handles ordinary return and isolated worker death. */
internal object PlanA23ReplayProbeReturn {
    private fun pending(context:Context) = context.getSharedPreferences("replay-probe-return",Context.MODE_PRIVATE)
    fun remember(context:Context, token:String?) {
        pending(context).edit().putString("token",token).apply()
    }

    /** Called on the activity dispatcher. Only the selected receipt can consume the ticket. */
    suspend fun notifyIfPending(context:Context) {
        val app=context.applicationContext
        val token=pending(app).getString("token",null) ?: return
        if (!token.matches(Regex("[0-9a-f-]{36}"))) {
            if (pending(app).getString("token",null)==token) remember(app,null)
            return
        }
        // Allow the worker's entire export budget before deferring to next resume.
        repeat(49) { attempt ->
            if (pending(app).getString("token",null)!=token) return
            val message=withContext(Dispatchers.IO) {
                val lease=runCatching { ReplayWorkerLease.acquire(app.filesDir) }.getOrNull()
                    ?: return@withContext null
                try {
                    if (pending(app).getString("token",null)==token) collectOwned(app,token) else null
                } finally { runCatching { lease.close() } }
            }
            if (pending(app).getString("token",null)!=token) return
            if (message!=null) {
                remember(app,null)
                Toast.makeText(app,message,Toast.LENGTH_LONG).show()
                withContext(Dispatchers.IO) { File(app.filesDir,"a23-$token-exported").delete() }
                return
            }
            if (context !is android.app.Activity || context.isFinishing || context.isDestroyed || attempt==48) return
            delay(250)
        }
    }

    private fun collectOwned(context:Context,token:String):String? {
        val file = android.util.AtomicFile(File(context.filesDir,"a23-last.json"))
        val report=runCatching {
            file.openRead().use { input ->
                require(input.channel.size() in 1L..8L*1024*1024)
                JSONObject(input.bufferedReader().readText())
            }
        }.getOrNull()
        if (report?.optString("token")==token && report.optString("result")=="IN_PROGRESS") {
            val pid = report.optInt("workerPid",-1)
            val started = report.optLong("startedUtcMs",-1)
            val exit = if (pid>0 && started>0) runCatching {
                context.getSystemService(android.app.ActivityManager::class.java)
                    ?.getHistoricalProcessExitReasons(context.packageName,pid,4)
                    ?.firstOrNull { it.processName == context.packageName+":a23_player_probe" && it.timestamp>=started }
            }.getOrNull() else null
            val cause = when(val reason = exit?.reason) {
                android.app.ApplicationExitInfo.REASON_CRASH -> "WORKER_CRASH"
                android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "WORKER_NATIVE_CRASH"
                android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "WORKER_LOW_MEMORY"
                android.app.ApplicationExitInfo.REASON_ANR -> "WORKER_ANR"
                null -> "WORKER_RETURN_UNCONFIRMED"
                else -> "WORKER_EXIT_$reason"
            }
            // A journal with a lease was never relinquished while in progress.
            // For older snapshots consult process liveness conservatively.
            if (exit == null && !report.optBoolean("workerJournalLease")) {
                if (pid>0 && runCatching {
                    context.getSystemService(android.app.ActivityManager::class.java)?.runningAppProcesses
                        ?.any { it.pid==pid && it.processName==context.packageName+":a23_player_probe" }
                }.getOrNull()!=false) {
                    return null
                }
            }
            val events=File(context.filesDir,"a23-$token-events.log")
            recoverStage(events,report.optLong("checkpointElapsedMs",-1))?.let {
                report.put("lastCommittedStage",report.optString("lastStage")).put("lastStage",it)
            }
            report.put("result","INCOMPLETE").put("reason",cause)
            val bytes=report.toString().toByteArray()
            val saved=runCatching {
                val output = file.startWrite()
                try { output.write(bytes);file.finishWrite(output) }
                catch (error:Exception) { file.failWrite(output);throw error }
                file.readFully().contentEquals(bytes)
            }.getOrDefault(false)
            if (!saved) return null
        }
        File(context.cacheDir,"a23-$token.fmp4").delete()
        File(context.cacheDir,"a23-$token.mp4").delete()
        File(context.cacheDir,"a23-$token-extra.fmp4").delete()
        File(context.cacheDir,"a23-$token-extra.mp4").delete()
        File(context.cacheDir,"a23-$token-programme.fmp4").delete()
        File(context.cacheDir,"a23-$token-programme.m4a").delete()
        File(context.cacheDir,"a23-$token-programme-av.mp4").delete()
        File(context.cacheDir,"a23-$token-switch.fmp4").delete()
        File(context.cacheDir,"a23-$token-switch.mp4").delete()
        File(context.cacheDir,"a23-$token-rendition.fmp4").delete()
        File(context.cacheDir,"a23-$token-rendition.mp4").delete()
        File(context.cacheDir,"a23-$token-adaptive").deleteRecursively()
        val published = File(context.filesDir,"a23-$token-exported")
        val message = if (published.isFile) resultMessage(token,report)
            else resultMessage(token,report) + ". ZIP export unconfirmed"
        return message
    }
    /** A process can die between the stage append and the next arm snapshot. */
    internal fun recoverStage(events:File,checkpoint:Long):String? {
        if (checkpoint<0 || !events.isFile) return null
        return runCatching {
            java.io.RandomAccessFile(events,"r").use { input ->
                val length=input.length()
                if(length !in 1L..2_000_000L)return null
                val bytes=ByteArray(length.toInt())
                input.readFully(bytes)
                val lines=bytes.toString(Charsets.UTF_8).substringBeforeLast('\n',"")
                var previous=-1L
                var stage:String?=null
                for(line in lines.lineSequence()) {
                    if(line.startsWith("native "))continue
                    val time=line.substringBefore(' ').toLongOrNull() ?: return null
                    if(time<previous)return null
                    previous=time
                    val name=line.substringAfter(' ',"")
                    if(name.length !in 1..180 || name.any { it !in ' '..'~' })return null
                    if(time>checkpoint)stage=name
                }
                stage
            }
        }.getOrNull()
    }

    internal fun resultMessage(token:String,report:JSONObject?):String {
        val result=report?.takeIf{it.optString("token")==token}?.optString("result")
        return when(result){
            "COMPLETE_SCREEN_ONLY"->"Replay player A/B test complete"
            "COMPLETE_WITH_UNVERIFIED_PAIRS"->report?.optJSONObject("principalVideoCoverage")?.let {
                "Replay A/B finished. ${it.optInt("matchedScoredPairs")}/16 video pairs matched. See ZIP for unverified tests."
            } ?: "Replay player A/B complete; some pairs unverified"
            else->when(report?.takeIf { it.optString("token")==token }?.optString("reason")) {
                "USER_STOP" -> "Replay player A/B test stopped"
                "WORKER_LOW_MEMORY" -> "Android stopped the replay test because memory was low"
                "WORKER_NATIVE_CRASH","WORKER_CRASH" -> "Replay player test process crashed"
                "WORKER_ANR","WATCHDOG_TIMEOUT" -> "Replay player test timed out"
                "BACKGROUND_SURFACE_LOST" -> "Replay player test stopped in the background"
                else -> "Replay player A/B test failed or was interrupted"
            }
        }
    }
}
