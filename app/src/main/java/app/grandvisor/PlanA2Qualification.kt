package app.grandvisor

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.random.Random

/** A2 comparison contract, independent of provider and existing Plan J same-APK
 * pairing. This is a pure model; it does not activate a candidate or claim a
 * physical witness that the Android collector has not produced. */
internal object PlanA2Qualification {
    const val MAX_PAIRS=128
    enum class Mode { OBSERVER_AA, CANDIDATE_AB }
    enum class Arm { REFERENCE, COMPARISON }
    enum class Outcome { OBSERVED, FAILED, CANCELLED, UNAVAILABLE }
    data class Cell(val pair:Int,val arm:Arm)
    data class Identity(val sourceSha:String,val apkSha256:String) {
        init {
            require(sourceSha.matches(Regex("[0-9a-f]{40}")))
            require(apkSha256.matches(Regex("[0-9a-f]{64}")))
        }
    }
    /** Opaque digests represent the exact ordered source/rendition/route and
     * observer scope. No URL, token, account identity or header is exported. */
    data class Scope(val deviceRunId:String,val workloadSha256:String,val networkCohort:String,
                     val thermal:Int,val refreshMilliHz:Int,val brightness:Int) {
        init {
            require(deviceRunId.isNotBlank() && deviceRunId.length<=128)
            require(workloadSha256.matches(Regex("[0-9a-f]{64}")))
            require(networkCohort.isNotBlank() && networkCohort.length<=128)
            require(thermal in 0..3 && refreshMilliHz>0 && brightness in 0..1000)
        }
    }
    data class Receipt(val cell:Cell,val identity:Identity,val scope:Scope,
                       val outcome:Outcome,val detailObserver:Boolean,
                       val pipeline:String,val visiblePictureWitness:Boolean,
                       val thermalChanged:Boolean,val networkChanged:Boolean,
                       val durationMs:Long,val cpuMs:Long?,val firstPictureMs:Long?) {
        init {
            require(pipeline.isNotBlank() && pipeline.length<=128)
            require(durationMs>=0 && (cpuMs==null||cpuMs>=0) &&
                (firstPictureMs==null||firstPictureMs>=0))
        }
    }
    data class PairResult(val pair:Int,val status:String,val cpuDeltaBasisPoints:Long?=null,
                          val pictureDeltaMs:Long?=null)
    data class Result(val pairs:List<PairResult>,val observerNoiseCpuBasisPoints:Long?,
                      val observerNoisePictureMs:Long?)

    /** Balanced AB/BA order, with at most one extra first arm on an odd count.
     * Seal seed and count before collection; no post-result reorder. */
    fun schedule(seed:Long,pairs:Int):List<Cell> {
        require(pairs in 3..MAX_PAIRS)
        val random=Random(seed)
        val first=MutableList(pairs){if(it%2==0)Arm.REFERENCE else Arm.COMPARISON}
        if(random.nextBoolean())for(i in first.indices)first[i]=other(first[i])
        first.shuffle(random)
        return first.flatMapIndexed { pair,arm->listOf(Cell(pair,arm),Cell(pair,other(arm))) }
    }
    private fun other(arm:Arm)=if(arm==Arm.REFERENCE)Arm.COMPARISON else Arm.REFERENCE

    /** One fully occupied logical core is 10,000 basis points (100%). */
    fun cpuBasisPoints(cpuMs:Long,durationMs:Long):Long? =
        if(cpuMs<0||durationMs<=0)null else (cpuMs.toDouble()/durationMs*10_000).let{
            if(it.isFinite()&&it<Long.MAX_VALUE.toDouble())it.roundToLong()else null
        }

    fun compare(mode:Mode,seed:Long,pairs:Int,reference:Identity,comparison:Identity,
                collected:List<Receipt>,durationMs:Long):Result {
        require(durationMs>0 && collected.size<=2*MAX_PAIRS)
        if(mode==Mode.OBSERVER_AA)require(reference==comparison)
        val expected=schedule(seed,pairs)
        require(collected.all{it.cell in expected})
        // A duplicate or missing receipt stays unqualified; never pick the
        // faster arm or silently remove a failed pair.
        val orderMatches=collected.map{it.cell}==expected.filter{cell->collected.any{it.cell==cell}}
        val results=(0 until pairs).map{pair->
            val a=collected.singleOrNull{it.cell==Cell(pair,Arm.REFERENCE)}
            val b=collected.singleOrNull{it.cell==Cell(pair,Arm.COMPARISON)}
            val reason=when {
                a==null||b==null->"MISSING_OR_DUPLICATE"
                !orderMatches->"OUT_OF_ORDER"
                a.identity!=reference||b.identity!=comparison->"IDENTITY_MISMATCH"
                a.outcome!=Outcome.OBSERVED||b.outcome!=Outcome.OBSERVED->"FAILED_OR_UNAVAILABLE"
                a.scope!=b.scope||a.thermalChanged||b.thermalChanged||a.networkChanged||b.networkChanged->"UNMATCHED_SCOPE"
                mode==Mode.OBSERVER_AA && (a.pipeline!=b.pipeline||a.detailObserver||!b.detailObserver)->"UNMATCHED_OBSERVER"
                mode==Mode.CANDIDATE_AB && a.detailObserver!=b.detailObserver->"UNMATCHED_OBSERVER"
                !a.visiblePictureWitness||!b.visiblePictureWitness->"PICTURE_UNKNOWN"
                a.durationMs<durationMs||b.durationMs<durationMs->"INCOMPLETE_WINDOW"
                a.cpuMs==null||b.cpuMs==null||a.firstPictureMs==null||b.firstPictureMs==null||
                    cpuBasisPoints(a.cpuMs,a.durationMs)==null||cpuBasisPoints(b.cpuMs,b.durationMs)==null->"METRIC_UNKNOWN"
                else->null
            }
            if(reason!=null)PairResult(pair,reason)
            else PairResult(pair,"OBSERVED",cpuBasisPoints(b!!.cpuMs!!,b.durationMs)!!-cpuBasisPoints(a!!.cpuMs!!,a.durationMs)!!,b.firstPictureMs!!-a.firstPictureMs!!)
        }
        // With small N report every pair and the worst absolute A/A delta;
        // do not invent p95 or a physical release decision.
        val allObserved=results.all{it.status=="OBSERVED"} && collected.map{it.cell}==expected
        return Result(results,
            if(mode==Mode.OBSERVER_AA&&allObserved)results.maxOf{abs(it.cpuDeltaBasisPoints!!)}else null,
            if(mode==Mode.OBSERVER_AA&&allObserved)results.maxOf{abs(it.pictureDeltaMs!!)}else null)
    }
}
