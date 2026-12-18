package app.grandvisor.cast

import app.grandvisor.NativePositionBatch
import app.grandvisor.PlanA2ActivationEvidence
import app.grandvisor.SessionTiming
import app.grandvisor.tiled.NativeHotPath

/** One compact native history owner samples all receiver endpoints; its
 * independent per-step cursors remain Rust-owned. Mixed/unavailable histories
 * use the established per-step batch path, then protocol reference fallback. */
internal class NativeCastPrediction(private val timing: SessionTiming) : AutoCloseable {
    private val slots = timing.tracks.keys.withIndex().associate { it.value to it.index }
    private val batches = arrayOfNulls<NativePositionBatch>(6)
    private val timeOwners=timing.tracks.values.map{it.timeline}.toTypedArray()
    private val pointOwners=timing.tracks.values.map{it.coordinates}.toTypedArray()
    private val counts=timing.tracks.values.map{it.n}.toIntArray()
    private var bound:NativeHotPath.PositionSampler?=null
    private var attempted=false
    private var boundUsed=false
    private var closed=false
    private var usedSteps=0
    private var reported=false
    private val xy=FloatArray(12*counts.size)
    private val active=IntArray(6*counts.size)
    override fun close(){
        if(closed)return
        closed=true;usedSteps=0;boundUsed=false
        bound?.close();bound=null
        batches.forEach{it?.close()};batches.fill(null)
    }
    fun sample(now:Long,steps:Int):NativeCastPrediction?{
        require(steps in 1..batches.size)
        if(closed)return null
        usedSteps=0;boundUsed=false
        if(!attempted){
            attempted=true
            if(counts.isNotEmpty()&&timeOwners.all{it.handle>0L}&&pointOwners.all{it.handle>0L})
                bound=NativeHotPath.bindPositionSampler(LongArray(counts.size){timeOwners[it].handle},
                    LongArray(counts.size){pointOwners[it].handle},counts,arrayOf(timeOwners,pointOwners))
        }
        bound?.let { owner->
            val started=PlanA2ActivationEvidence.boundaryStart()
            val accepted=owner.samplePrediction(now,CastTimingProtocol.POSITION_STEP_MS,steps,xy,active)
            PlanA2ActivationEvidence.boundaryFinish(PlanA2ActivationEvidence.BoundaryOp.CAST_PREDICTION_JNI,
                started,accepted,20L,12L*steps*counts.size)
            if(accepted){
                boundUsed=true;usedSteps=steps
                if(!reported){reported=true;android.util.Log.i("GrandVisorA3HUD","CAST_PREDICTION owner=RUST_BOUND_MULTI steps=$steps histories=${counts.size} kotlin_cursor_words=0")}
                return this
            }
            owner.close();bound=null
        }
        for(i in 0 until steps){
            val batch=batches[i]?:NativePositionBatch(timing).also{batches[i]=it}
            if(!batch.sample(now+(i+1)*CastTimingProtocol.POSITION_STEP_MS,includeMetadata=false))return null
        }
        usedSteps=steps
        return this
    }
    fun x(number:String,step:Int,fallback:Float):Float=coordinate(number,step,fallback,0)
    fun y(number:String,step:Int,fallback:Float):Float=coordinate(number,step,fallback,1)
    private fun coordinate(number:String,step:Int,fallback:Float,axis:Int):Float {
        if(step !in 1..usedSteps)return fallback
        val slot=slots[number]?:return fallback
        if(boundUsed){val index=(step-1)*counts.size+slot;return if(active[index]==0)fallback else xy[2*index+axis]}
        val batch=batches[step-1]?:return fallback
        return if(batch.active[slot]==0)fallback else batch.xy[2*slot+axis]
    }
}
