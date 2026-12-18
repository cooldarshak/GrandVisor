package app.grandvisor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.pow

/** Block is the unit of repetition. Incomplete, fallback, mixed-resource and unmatched rows stay in the report. */
internal object PlanVTransportComparisonResults {
    fun compare(rows: JSONArray, config: PlanVTransportConfig, blocks:Int=config.blocks): JSONArray {
        if(config.bothPipelines){
            val combined=JSONArray()
            for(pipeline in config.pipelines){
                val selected=JSONArray()
                for(i in 0 until rows.length()){
                    val row=rows.getJSONObject(i)
                    if(row.optString("pipeline")==pipeline.name)selected.put(row)
                }
                val paired=compare(selected,config.copy(pipeline=pipeline,bothPipelines=false,quick=false,failedOnly=false),config.blocks)
                for(i in 0 until paired.length())combined.put(paired.getJSONObject(i))
            }
            return combined
        }
        val attempts=(0 until rows.length()).map { rows.getJSONObject(it) }
        val results=JSONArray()
        for (reference in config.arms) for (candidate in config.arms.drop(config.arms.indexOf(reference)+1)) {
            val pairs=JSONArray()
            val cold=mutableListOf<Long>()
            val warm=mutableListOf<Long>()
            val cpu=mutableListOf<Long>()
            for (block in 0 until blocks) {
                val a=attempts.singleOrNull { it.optInt("block")==block && it.optString("arm")==reference.name }
                val b=attempts.singleOrNull { it.optInt("block")==block && it.optString("arm")==candidate.name }
                val pair=JSONObject().put("block",block)
                val common=when {
                    a==null || b==null -> "MISSING_ARM"
                    a.optString("result")!="OBSERVED" || b.optString("result")!="OBSERVED" -> "FAILED_OR_UNAVAILABLE_ARM"
                    a.optString("route").isBlank() || b.optString("route").isBlank() ||
                        a.optString("route")!=b.optString("route") -> "UNMATCHED_RENDITION_OR_ROUTE"
                    !a.has("thermalChanged") || a.isNull("thermalChanged") ||
                        !b.has("thermalChanged") || b.isNull("thermalChanged") ||
                        a.optInt("thermalStart",-1) !in 0..3 || b.optInt("thermalStart",-1) !in 0..3 ||
                        a.optBoolean("thermalChanged") || b.optBoolean("thermalChanged") ||
                        a.optInt("thermalStart",-1)!=b.optInt("thermalStart",-1) -> "UNMATCHED_THERMAL_STATE"
                    else -> null
                }
                fun metric(row:JSONObject?,key:String):Long? {
                    val value=row?.takeIf{it.has(key)&&!it.isNull(key)}?.optLong(key,-1L)?.takeIf{it>=0} ?: return null
                    return if(key=="cpuMs") PlanA2Qualification.cpuBasisPoints(value,row.optLong("steadyDurationMs",0L)) else value
                }
                fun diff(phase:String,key:String,list:MutableList<Long>) {
                    val why=common ?: when {
                        !a!!.optBoolean("${phase}Qualified") || !b!!.optBoolean("${phase}Qualified") -> "UNQUALIFIED_REQUESTS"
                        metric(a,key)==null || metric(b,key)==null -> "MISSING_METRIC"
                        !a.optBoolean("${phase}EntityProof") || !b.optBoolean("${phase}EntityProof") -> "UNVERIFIED_ENTITY_BYTES"
                        a.optString("${phase}Cohort").isBlank() || b.optString("${phase}Cohort").isBlank() ||
                            a.isNull("${phase}Cohort") || b.isNull("${phase}Cohort") ||
                            a.optString("${phase}Cohort")!=b.optString("${phase}Cohort") -> "UNMATCHED_RESOURCE_COHORT"
                        !a.has("${phase}RetiredOptionalCount") || !b.has("${phase}RetiredOptionalCount") ||
                            a.isNull("${phase}RetiredOptionalCount") || b.isNull("${phase}RetiredOptionalCount") ||
                            a.optInt("${phase}RetiredOptionalCount",-1)<0 ||
                            a.optInt("${phase}RetiredOptionalCount",-1)!=b.optInt("${phase}RetiredOptionalCount",-1) ||
                            a.optString("${phase}RetiredOptionalCohort").isBlank() || b.optString("${phase}RetiredOptionalCohort").isBlank() ||
                            a.isNull("${phase}RetiredOptionalCohort") || b.isNull("${phase}RetiredOptionalCohort") ||
                            a.optString("${phase}RetiredOptionalCohort")!=b.optString("${phase}RetiredOptionalCohort") -> "UNMATCHED_RETIRED_OPTIONAL"
                        !a.has("${phase}Groups") || a.isNull("${phase}Groups") ||
                            !b.has("${phase}Groups") || b.isNull("${phase}Groups") ||
                            a.optString("${phase}Groups")!=b.optString("${phase}Groups") -> "UNMATCHED_FETCH_OR_CACHE"
                        else -> null
                    }
                    pair.put("${phase}Verdict",why ?: "MATCHED")
                    if (reference==PlanVTransportArm.STANDARD && candidate==PlanVTransportArm.OKHTTP_H2)
                        pair.put("${phase}IsIdenticalOkHttpH2Control",why==null &&
                            a?.optJSONArray("${phase}Protocols")?.toString()=="[\"h2\"]")
                    if (why==null) {
                        val delta=metric(b,key)!!-metric(a,key)!!
                        val deltaKey=if(key=="cpuMs")"cpuBasisPointsDelta"else "${key}Delta"
                        list.add(delta);pair.put(deltaKey,delta)
                    }
                }
                diff("cold","coldCodecMs",cold)
                diff("warm","warmCodecMs",warm)
                diff("steady","cpuMs",cpu)
                pairs.put(pair)
            }
            results.put(JSONObject().put("pipeline",config.pipeline.name).put("reference",reference.name).put("candidate",candidate.name)
                .put("deltaScope","CANDIDATE_MINUS_REFERENCE").put("blocks",pairs)
                .put("coldCodecMs",distribution(cold)).put("warmCodecMs",distribution(warm))
                .put("steadyCpuBasisPoints",distribution(cpu))
                .put("releaseDecision","PHYSICAL_PICTURE_AND_RESOURCE_REVIEW_REQUIRED"))
        }
        return results
    }

    /** Distribution-free exact sign interval for a population median, independent blocks only. */
    fun distribution(values:List<Long>): JSONObject {
        val sorted=values.sorted()
        val n=sorted.size
        val result=JSONObject().put("pairs",n)
        if (n==0) return result
        result.put("median", (sorted[(n-1)/2].toDouble()+sorted[n/2].toDouble())/2)
        var term=0.5.pow(n)
        var tail=term
        var rank=-1
        for (k in 0 until n/2) {
            if(2*tail>0.05)break
            rank=k
            term *= (n-k).toDouble()/(k+1)
            tail += term
        }
        result.put("median95Low", if(rank>=0)sorted[rank] else JSONObject.NULL)
            .put("median95High", if(rank>=0)sorted[n-1-rank] else JSONObject.NULL)
        return result
    }
}
