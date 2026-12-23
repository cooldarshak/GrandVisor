package app.grandvisor

import app.grandvisor.scene.SceneGraphicsOwners

import android.os.SystemClock
import app.grandvisor.tiled.NativeHotPath
import app.grandvisor.tiled.NativeStitchingEngine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** Process-wide after-stop observations. A zero cannot prove which earlier
 * owner retired, and a still-live owner can belong to an unrelated operation. */
internal object PlanA31Retirement {
    private val pending=AtomicBoolean()
    private const val SCOPE="PROCESS_MEDIA_AND_HUD_AFTER_OWNED_STOP"

    internal data class OwnerFence(
        val generation:Long, val videoDecoders:Int, val audioDecoders:Int, val audioTracks:Int,
        val localPlayers:Int, val radio:Boolean, val cast:Boolean, val externalDisplay:Boolean,
        val selection:Boolean,
    ) {
        val empty get()=videoDecoders==0 && audioDecoders==0 && audioTracks==0 && localPlayers==0 &&
            !radio && !cast && !externalDisplay && !selection

        fun json()=JSONObject().put("hostGeneration",generation).put("videoDecoders",videoDecoders).put("audioDecoders",audioDecoders)
            .put("audioTracks",audioTracks).put("localPlayers",localPlayers).put("radio",radio)
            .put("cast",cast).put("externalDisplay",externalDisplay).put("selection",selection)
    }

    internal fun bindOwners(result:JSONObject,before:OwnerFence,after:OwnerFence):JSONObject {
        result.put("ownerFence",after.json())
        if(before.generation!=after.generation || before.empty && !after.empty)
            return result.put("result","OWNERSHIP_CHANGED")
        if(result.optString("result")=="ZERO_OBSERVED" && (!before.empty || !after.empty))
            result.put("result","STILL_LIVE")
        return result
    }

    internal fun sample(engine:LongArray?,fragments:LongArray?,hud:LongArray?,
                        allocators:Pair<Int,Long>?,decoders:Int):JSONObject {
        val out=JSONObject().put("scope",SCOPE).put("videoDecoders",decoders)
        if (engine?.size==12 && engine.all { it>=0L } && engine[11]==1L) {
            out.put("engineActive",engine[0]!=0L)
                .put("engineLiveExtents",engine.take(11).any { it!=0L })
        }
        if (fragments?.size==38 && fragments.all { it>=0L } && fragments[2]<=fragments[1] &&
            fragments[1]<=fragments[0]) out.put("fragmentLiveBytes",fragments[1])
            .put("fragmentIdleBytes",fragments[0]-fragments[1])
        if (hud?.size==5 && hud.all { it>=0L }) out.put("hudOwners",hud[0])
            .put("hudLiveExtents",hud.any { it!=0L })
        if (allocators!=null && allocators.first>=0 && allocators.second>=0L)
            out.put("media3Allocators",allocators.first).put("media3InUseBytes",allocators.second)
        val complete=decoders>=0 && out.has("engineActive") && out.has("fragmentLiveBytes") &&
            out.has("hudOwners") && out.has("media3Allocators")
        return out.put("result",when {
            !complete -> "UNVERIFIED"
            decoders!=0 || out.getBoolean("engineLiveExtents") || out.getBoolean("hudLiveExtents") ||
                out.getLong("fragmentLiveBytes")!=0L || out.getInt("media3Allocators")!=0 ||
                out.getLong("media3InUseBytes")!=0L -> "STILL_LIVE"
            else -> "ZERO_OBSERVED"
        })
    }

    internal fun bindRegistries(result:JSONObject,registries:LongArray?,cronet:Int):JSONObject {
        val keys=listOf("selection","scheduler","metadataIndex","archiveLane","httpClient",
            "httpResponses","progressiveDownload","replayIndices")
        val valid=registries?.takeIf{it.size==keys.size+1 && it[0]==1L && it.all { n->n>=0L }}
        val out=JSONObject().put("schema",1).put("cronet",cronet)
        if(valid!=null) keys.forEachIndexed { index,key->out.put(key,valid[index+1]) }
        result.put("playbackRegistries",out)
        if(result.optString("result")=="ZERO_OBSERVED") result.put("result",when {
            valid==null || cronet<0 -> "UNVERIFIED"
            cronet!=0 || valid.drop(1).any{it!=0L} -> "STILL_LIVE"
            else -> "ZERO_OBSERVED"
        })
        return result
    }

    // A stuck vendor call must not hold the viewer, report or another worker.
    // Keep only one outstanding snapshot, with no Activity or player reference.
    private fun request(decoders:Int):CompletableDeferred<JSONObject?>? {
        if (!pending.compareAndSet(false,true)) return null
        val result=CompletableDeferred<JSONObject?>()
        try {
            Dispatchers.IO.dispatch(EmptyCoroutineContext,Runnable {
                try {
                    val observed=sample(NativeStitchingEngine.engineMemorySnapshot(),
                        NativeStitchingEngine.fragmentMemorySnapshot(),NativeHotPath.hudGlMemorySnapshot(),
                        Media3MemoryOwners.snapshot(),decoders)
                    result.complete(bindRegistries(observed,NativeStitchingEngine.playbackRegistrySnapshot(),
                        PlanRMediaTransport.unretiredCronetOwners()))
                } catch (_:Exception) { result.complete(null) }
                catch (_:LinkageError) { result.complete(null) }
                finally { pending.set(false) }
            })
        } catch (_:Exception) { pending.set(false); return null }
        return result
    }

    internal class Confirmation(private val generation: Long) {
        var consecutive = 0
            private set

        fun accept(row: JSONObject, owner: OwnerFence): Boolean {
            if (owner.generation != generation || row.optString("result") == "OWNERSHIP_CHANGED") {
                row.put("result","OWNERSHIP_CHANGED")
                return true
            }
            if (!owner.empty || row.optString("result") != "ZERO_OBSERVED") {
                consecutive = 0
                if (!owner.empty) row.put("result","STILL_LIVE")
                return false
            }
            if (++consecutive >= 2) return true
            row.put("result","UNVERIFIED")
            return false
        }
    }

    fun bindGraphics(row:JSONObject, before:SceneGraphicsOwners.RetirementCheckpoint,
                     owners:SceneGraphicsOwners=SceneGraphicsOwners.process) {
        val after=owners.retirementCheckpoint()
        val failures=after.failures-before.failures
        val verified=failures==0L && after.ids.isEmpty()
        row.put("graphicsOwnersBefore",before.ids.size).put("graphicsOwnersRemaining",after.ids.size)
            .put("graphicsRetirementFailures",failures).put("graphicsRetirementVerified",verified)
        if (row.optString("result")=="ZERO_OBSERVED" && !verified)
            row.put("result",if (after.ids.isEmpty()) "UNVERIFIED" else "STILL_LIVE")
    }

    suspend fun afterStop(app:AppState,run:Long,budgetMs:Long,
                          graphics:SceneGraphicsOwners.RetirementCheckpoint):JSONObject {
        val started=SystemClock.elapsedRealtime()
        // Preserve time to publish and notify even on interrupted campaigns.
        val limit=minOf(900L,budgetMs-(started-run)-2000L)
        var last=JSONObject().put("scope",SCOPE).put("result","UNVERIFIED")
        val initial=app.planA31OwnerFence().generation
        val confirmation=Confirmation(initial)
        var attempts=0
        if (limit>0) withTimeoutOrNull(limit) {
            while (app.tiles.isEmpty()) {
                val before=app.planA31OwnerFence()
                val observed=request(before.videoDecoders)?.await() ?: break
                if (app.tiles.isNotEmpty()) break
                attempts++
                last=bindOwners(observed,before,app.planA31OwnerFence()).put("observedAtMs",SystemClock.elapsedRealtime()-run)
                bindGraphics(last,graphics)
                if(confirmation.accept(last,app.planA31OwnerFence())) break
                delay(75L)
            }
        }
        if (app.tiles.isNotEmpty() || (last.optString("result")=="ZERO_OBSERVED" &&
            app.planA31OwnerFence().let { !it.empty || it.generation!=initial })) last.put("result","OWNERSHIP_CHANGED")
        bindGraphics(last,graphics)
        return last.put("consecutiveZeroSamples",confirmation.consecutive).put("attempts",attempts).put("elapsedMs",SystemClock.elapsedRealtime()-started)
    }
}
