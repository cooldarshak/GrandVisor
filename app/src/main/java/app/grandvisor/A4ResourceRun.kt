package app.grandvisor

import org.json.JSONObject

/** Separate workloads. Resource screening never supplies a camera motion verdict. */
internal enum class A4ResourceRun(val label:String, val budgetMs:Long) {
    CYCLES("100 add/remove cycles", 1_800_000L),
    SCREEN("1, 4 and 8 feeds · 12 s each", 300_000L),
    STEADY("1, 4 and 8 feeds · 60 s per window", 1_800_000L),
    ENDURANCE("30 minutes · 4 feeds", 2_100_000L),
    RACE("Race length · 4 feeds", 12_000_000L);

    fun windows(seed:Long):List<Int> = when(this) {
        CYCLES -> emptyList()
        SCREEN -> listOf(1,4,8)
        STEADY -> buildList {
            val order=listOf(1,4,8).shuffled(kotlin.random.Random(seed))
            repeat(3) { addAll(order); addAll(order.reversed()) }
        }
        ENDURANCE,RACE -> listOf(4)
    }

    companion object {
        fun cycleMemory(): JSONObject {
            val counters = JSONObject()
            Media3MemoryOwners.cycleCounters().forEach { (name,value) -> counters.put(name,value) }
            app.grandvisor.scene.SceneGraphicsOwners.process.cycleCounters().forEach { (name,value) -> counters.put(name,value) }
            // Foreground and speculative charges are forecasts. They must
            // never be summed with measured allocation counters or PSS.
            val reservations = app.grandvisor.tiled.SpeculativeMemoryAdmission.process.budgetSnapshot()
            counters.put("optionalReservedBytes", reservations.optional)
                .put("optionalPeakReservedBytes", reservations.optionalPeak)
                .put("mandatoryReservedBytes", reservations.mandatory)
                .put("mandatoryPeakReservedBytes", reservations.mandatoryPeak)
            val media = MediaMemoryAccounting.process.snapshot()
            for (kind in MediaMemoryAccounting.Kind.entries) {
                counters.put("${kind.name}OwnedBytes",media[kind]?.owned ?: 0L)
                    .put("${kind.name}PinnedBytes",media[kind]?.pinned ?: 0L)
            }
            return counters
        }

        fun completedPair(previous:Long, added:Long, removed:Long):Boolean =
            previous >= 0 && added > previous && removed > added

        // Every steady comparison starts each forward/reverse pair on the
        // same programme section, regardless of camera setup latency.
        fun steadyAnchorMs(index:Int,durationMs:Long,speed:Float):Long? {
            require(index in 0..17 && (speed==1f || speed==1.5f))
            val span=(60_000L*speed).toLong()
            val room=durationMs-span-20_000L
            if (room<0) return null
            return 10_000L+minOf(room/2,span)*(index/6)
        }

        fun assessment(feeds:Int, durationMs:Long, cpuMs:Long, peakKiB:Long, frames:Long,
                       nwh:Long?, stable:Boolean):JSONObject {
            require(feeds==1 || feeds==4 || feeds==8)
            val cpuLimit=if(feeds==1)110 else 130
            val pssLimit=when(feeds){1->400;4->475;else->575}
            val valid=durationMs>0 && cpuMs>=0 && peakKiB>0 && frames>0 && stable
            val cpu=if(valid)100.0*cpuMs/durationMs else null
            val energy=nwh?.takeIf { valid && it>0 }
            return JSONObject().put("feeds",feeds).put("wallMs",durationMs).put("processCpuMs",cpuMs)
                .put("cpuPct",cpu?:JSONObject.NULL).put("peakPssKiB",peakKiB).put("renderedFrames",frames)
                .put("cpuLimitPct",cpuLimit).put("pssLimitMiB",pssLimit)
                .put("batteryNwhPerFrame",if(energy==null)JSONObject.NULL else energy.toDouble()/frames)
                .put("batteryNwhPerMinute",if(energy==null)JSONObject.NULL else energy*60000.0/durationMs)
                .put("resourceScreen",when {
                    cpu==null -> "UNVERIFIED"
                    cpu>cpuLimit || peakKiB>pssLimit*1024L -> "OVER_LIMIT"
                    else -> "WITHIN_LIMITS"
                })
        }
    }
}
