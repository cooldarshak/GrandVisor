package app.grandvisor

import org.json.JSONObject

/** Evidence only. Never alter the active player, gate or user selection.
 * Compare within an existing coverage stratum after duplicate rejection.
 * Resource observations include setup. Motion times retain the original origin.
 */
internal class A12Resources {
    private data class Sample(val cpu:Long,val wall:Long,val pss:Long,val tail:Long,
                              val stalls:Long,val frames:Long,val missed:Long,val motion:Long)
    private val samples = ArrayList<Sample>()
    private var incomplete = 0
    private var overflow = false

    fun add(row:JSONObject, confirmed:Boolean): (() -> Unit)? {
        val ui = row.optJSONObject("report")?.optJSONObject("uiWindow")
        val cpu = row.optLong("attemptCpuMs",-1)
        val wall = row.optLong("attemptWallNs",-1)
        val pss = row.optLong("pssKb",-1)
        val tail = ui?.optLong("p95Ms",-1) ?: -1
        val frames = ui?.optLong("frames",-1) ?: -1
        val missed = ui?.optLong("overDeadline",-1) ?: -1
        val stalls = ui?.optLong("stalls100Ms",-1) ?: -1
        val motion = row.optLong("elapsedNs",-1)
        if (!confirmed || row.optString("continuity") != "Observed" || row.optString("state") != "OBSERVED" ||
            cpu < 0 || wall <= 0 || pss <= 0 || tail !in 0..500 || motion <= 0 ||
            ui?.optInt("lostReports",-1) != 0 || frames <= 0 || missed !in 0L..frames || stalls !in 0L..frames) {
            incomplete++
            return null
        }
        if (samples.size >= 512) {
            overflow = true
            return null
        }
        val sample = Sample(cpu,wall,pss,tail,stalls,frames,missed,motion)
        samples.add(sample)
        return {
            if (samples.remove(sample)) incomplete++
        }
    }

    fun report():JSONObject {
        val result = JSONObject().put("samples",samples.size).put("unmeasured",incomplete).put("overflow",overflow)
        // A truncated prefix would make export order change the result.
        if (samples.isEmpty() || overflow) return result
        fun series(key:String, get:(Sample)->Long) {
            val sorted = samples.map(get).sorted()
            fun p(n:Int) = sorted[(sorted.size*n+99)/100-1]
            result.put(key,JSONObject().put("p50",p(50)).put("p95",p(95)).put("p99",p(99)).put("max",sorted.last()))
        }
        series("motionNs") { it.motion }
        series("attemptCpuMs") { it.cpu }
        series("attemptWallNs") { it.wall }
        series("beforePssKb") { it.pss }
        series("windowP95Ms") { it.tail }
        return result.put("stalls100Ms",samples.sumOf { it.stalls })
            .put("frames",samples.sumOf { it.frames }).put("overDeadline",samples.sumOf { it.missed })
    }

    /** A descriptive comparison only. A stratum may contain different drivers
     * and entry positions. Do not make a promotion decision from these ratios. */
    fun compare(base:A12Resources):JSONObject {
        val a = base.report()
        val b = report()
        val comparison = JSONObject().put("baselineSamples",base.samples.size)
        if (overflow || base.overflow || incomplete != 0 || base.incomplete != 0 ||
            samples.isEmpty() || base.samples.isEmpty()) return comparison.put("status","INCOMPLETE")
        for (field in listOf("motionNs","attemptCpuMs","attemptWallNs","beforePssKb","windowP95Ms")) {
            comparison.put(field+"P95Delta",b.getJSONObject(field).getLong("p95") - a.getJSONObject(field).getLong("p95"))
        }
        return comparison.put("status","DESCRIPTIVE_ONLY")
    }
}
