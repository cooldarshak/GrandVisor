package app.grandvisor

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Inventory for diagnostics on the sampling worker. Never scans unrelated PIDs. */
internal object PlanA31DeviceEvidence {
    data class Counters(val start:Long, val cpuTicks:Long)

    fun counters(stat:String, pid:Int):Counters? = runCatching {
        // Linux task comm can contain whitespace and parentheses. utime and
        // stime exclude children, which are counted under their own identities.
        if (stat.substringBefore(" (").toInt() != pid) return null
        val fields=stat.substringAfterLast(") ").trim().split(' ')
        val start=fields[19].toLong()
        val user=fields[11].toLong()
        val kernel=fields[12].toLong()
        if (start<=0 || user<0 || kernel<0) return null
        Counters(start,Math.addExact(user,kernel))
    }.getOrNull()

    fun inventory(context:Context, selfPss:Int?):JSONObject? = runCatching {
        val manager=context.getSystemService(ActivityManager::class.java) ?: return null
        val uid=Process.myUid()
        val self=Process.myPid()
        val pids=manager.runningAppProcesses?.filter { it.uid==uid && it.pid>0 }
            ?.map { it.pid }?.distinct()?.sorted() ?: return null
        if (self !in pids || pids.size>16) return null
        val hz=Os.sysconf(OsConstants._SC_CLK_TCK)
        if (hz<=0) return null
        fun read(pid:Int)=runCatching { counters(File("/proc/$pid/stat").readText(),pid) }.getOrNull()
        val rows=JSONArray()
        for (pid in pids) {
            val before=read(pid)
            val pss=if (pid==self) selfPss else runCatching {
                manager.getProcessMemoryInfo(intArrayOf(pid)).singleOrNull()?.totalPss
            }.getOrNull()
            val current=if (pid==self) before else read(pid)?.takeIf { it.start==before?.start }
            rows.put(JSONObject().put("pid",pid).put("self",pid==self)
                .put("startTicks",current?.start ?: JSONObject.NULL)
                .put("cpuTicks",current?.cpuTicks ?: JSONObject.NULL)
                .put("pssKiB",pss?.takeIf { it>0 && current!=null } ?: JSONObject.NULL))
        }
        JSONObject().put("ticksPerSecond",hz).put("processes",rows)
            .put("scope","VISIBLE_SAME_UID_SNAPSHOTS_EXTERNAL_CODEC_EXCLUDED")
            .put("peerPssScope","ANDROID_MAY_CACHE_OR_RESTRICT")
    }.getOrNull()

    fun powerStatus(samples:JSONArray):String {
        if (samples.length()<2) return "INSUFFICIENT_SAMPLES"
        var first=-1L
        var previous=-1L
        for (i in 0 until samples.length()) {
            val sample=samples.getJSONObject(i)
            if (sample.optJSONObject("deviceEvidence")?.optInt("batteryPlugged",-1)!=0)
                return "CHARGING_OR_UNKNOWN"
            val energy=sample.optLong("energyNwh",-1)
            if (energy<0) return "ENERGY_COUNTER_UNAVAILABLE"
            if (i==0) first=energy
            if (i>0 && energy>previous) return "COUNTER_INCREASED"
            previous=energy
        }
        return if (previous==first) "NO_RESOLVABLE_DISCHARGE" else "DEVICE_DISCHARGE_NOT_APP_ATTRIBUTION"
    }
}
