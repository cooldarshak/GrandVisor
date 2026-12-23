package app.grandvisor

import java.util.concurrent.Executor

/** Conflates immutable preference snapshots, serializes outside the UI/lock,
 * and excludes stale asynchronous writes after an explicit final flush.
 * All posted work holds only the copied snapshot, not Compose state. */
internal class LatestPreferenceSnapshot<T>(
    private val executor:Executor,
    private val encode:(T)->String,
    private val publish:(String)->Unit,
    private val failure:(Exception)->Unit={}
) {
    private var version=0L
    private var pending:Pair<Long,T>?=null
    private var active=false
    private var closed=false
    private var hasLastValue=false
    private var lastValue:T?=null

    fun submit(value:T) {
        val schedule=synchronized(this){
            if(closed)return
            if(hasLastValue&&lastValue==value)return
            hasLastValue=true
            lastValue=value
            pending=++version to value
            if(active)false else {active=true;true}
        }
        if (schedule) try {
            executor.execute(::drain)
        } catch (error: Exception) {
            // Rejected scheduling has no live drain. Permit retry of the
            // exact latest unpublished snapshot on the next submission.
            synchronized(this) {
                active = false
                if (pending != null) hasLastValue = false
            }
            reportFailure(error)
        }
    }
    private fun drain(){
        while(true){
            val item=synchronized(this){
                if(closed){active=false;return}
                pending.also{pending=null} ?: run{active=false;return}
            }
            try {
                val encoded=encode(item.second)
                synchronized(this){if(!closed&&version==item.first)publish(encoded)}
            } catch (error:Exception) {
                // A malformed optional recent entry must not leave the
                // writer permanently marked active and strand future saves.
                synchronized(this) {
                    if (version == item.first) hasLastValue = false
                }
                reportFailure(error)
            }
        }
    }
    private fun reportFailure(error: Exception) {
        // Optional diagnostics must not strand a live drain.
        try { failure(error) } catch (_: Exception) { }
    }
    /** Final lifecycle save. Encoding may be synchronous only on explicit
     * background/close; periodic playback never awaits this writer. */
    fun flush(value:T,retire:Boolean=false) {
        val stamp=synchronized(this){
            if(closed)return
            hasLastValue=true
            lastValue=value
            pending=null
            if (retire) closed = true
            ++version
        }
        try {
            val encoded=encode(value)
            synchronized(this){
                if(version==stamp)publish(encoded)
            }
        } catch(error:Exception) {
            synchronized(this) { if(version==stamp) { hasLastValue=false; if (retire) closed=false } }
            throw error
        }
    }
}
