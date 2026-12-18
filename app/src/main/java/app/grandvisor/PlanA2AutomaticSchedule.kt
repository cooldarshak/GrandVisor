package app.grandvisor

/** Matched one-factor *screening* schedule, not the longer qualification
 * suites. Every pair uses the same source count, replay anchor and workload.
 * Reserve time for guarded restoration; remaining rows are explicitly NOT_RUN. */
internal object PlanA2AutomaticSchedule {
    const val TOTAL_MS=30*60_000L
    const val RESTORE_RESERVE_MS=120_000L
    const val WINDOW_MS=12_000L
    const val MIN_PAIR_TIME_MS=2*WINDOW_MS+15_000L
    enum class Factor {
        SELECTION_SHADOW, SELECTION_CANDIDATE, SCHEDULER_SHADOW,
        METADATA_INDEX, NATIVE_LANE, DESCRIPTOR_ONLY, MAP_POSE,
        OBSERVER_DETAIL, ATLAS, INSTANCING, ROW_OFFSCREEN, FINE_TOWER, A3_RUST_RETAINED_HUD, A3_RUST_RETAINED_TOWER, A3_FUSED_MAP_POSE, A3_METADATA_PAYLOAD, A2_1_SOURCE_TIMELINE;
        val metadataCandidate get()=this==METADATA_INDEX||this==A3_METADATA_PAYLOAD
        val mapPoseCandidate get()=this==MAP_POSE||this==A3_FUSED_MAP_POSE
        val multiOnly get()=metadataCandidate||this in setOf(SCHEDULER_SHADOW,NATIVE_LANE,DESCRIPTOR_ONLY,A2_1_SOURCE_TIMELINE)
        val rendererPair get()=when(this){
            ATLAS->A2RendererPair.ATLAS
            INSTANCING->A2RendererPair.INSTANCING
            ROW_OFFSCREEN->A2RendererPair.ROW_OFFSCREEN
            FINE_TOWER->A2RendererPair.FINE_TOWER
            A3_RUST_RETAINED_HUD->A2RendererPair.RUST_RETAINED_HUD
            A3_RUST_RETAINED_TOWER->A2RendererPair.RUST_RETAINED_TOWER
            else->null
        }
        val overlayOnly get()=this==OBSERVER_DETAIL||rendererPair!=null
        val a3Only get()=this in setOf(A3_RUST_RETAINED_HUD,A3_RUST_RETAINED_TOWER,A3_FUSED_MAP_POSE,A3_METADATA_PAYLOAD,A2_1_SOURCE_TIMELINE)
    }
    data class Pairing(val factor:Factor,val count:Int,val comparisonFirst:Boolean,val repetition:Int=0){
        val id get()="${factor.name}_${count}"+if(repetition>0)"_R$repetition" else ""
        fun arms()=if(comparisonFirst)listOf(true,false)else listOf(false,true)
        fun armId(candidate:Boolean)=id+if(candidate)"_CANDIDATE" else "_CONTROL"
    }
    /** Prioritize one eligible common workload across all factors before
     * extending core experiments to other available counts. */
    fun pairs(preferred:Int,seed:Long):List<Pairing>{
        require(preferred in PlanRScenarioSchedule.counts)
        val rng=java.util.Random(seed)
        val primary=Factor.entries.filterNot{it.a3Only}.map{factor->
            Pairing(factor,if(factor.multiOnly&&preferred==1)4 else preferred,rng.nextBoolean())
        }
        return primary + PlanRScenarioSchedule.counts.filter{it!=preferred}.flatMap{count->
            Factor.entries.filter{!it.a3Only&&!it.overlayOnly&&(!it.multiOnly||count>1)}.mapNotNull{factor->
                if(primary.any{it.factor==factor&&it.count==count})null else Pairing(factor,count,rng.nextBoolean())
            }
        }
    }
    fun preferred(available:Int):Int=when{
        available>=4->4
        else->1
    }
    val focusedA3Factors=listOf(Factor.SELECTION_CANDIDATE,Factor.A3_METADATA_PAYLOAD,Factor.NATIVE_LANE,
        Factor.A3_FUSED_MAP_POSE,Factor.A3_RUST_RETAINED_HUD,Factor.A3_RUST_RETAINED_TOWER)
    /** Prior A2 failures and unverified arms may be repeated in isolation,
     * without broad reruns or changing the six-pair A3 screen. */
    val residualA2Pairs = listOf(
        Factor.DESCRIPTOR_ONLY to 4, Factor.DESCRIPTOR_ONLY to 8,
        Factor.ATLAS to 4, Factor.INSTANCING to 4, Factor.ROW_OFFSCREEN to 4,
        Factor.SELECTION_SHADOW to 1, Factor.MAP_POSE to 1,
        Factor.SCHEDULER_SHADOW to 8, Factor.A2_1_SOURCE_TIMELINE to 4)
    fun focusedA3Pairs(count:Int,seed:Long,target:Factor?=null):List<Pairing> {
        require(count in PlanRScenarioSchedule.counts)
        val rng=java.util.Random(seed)
        require(target==null||target in focusedA3Factors || (target to count) in residualA2Pairs)
        if(target!=null && target !in focusedA3Factors)
            return listOf(Pairing(target,count,rng.nextBoolean()))
        // Generate the same seeded order before filtering, so a targeted
        // pair is an exact two-arm schedule, never a lone candidate rerun.
        return focusedA3Factors.map{factor->Pairing(factor,
                if((factor==Factor.SELECTION_CANDIDATE||factor.multiOnly)&&count==1)4 else count,rng.nextBoolean())}
            .filter{target==null||it.factor==target}
    }
    val excluded=mapOf(
        "SLINT" to "NO_ELIGIBLE_ANDROID_PRODUCTION_OWNER",
        "PROTECTED_OR_LIVE_NATIVE_AUTHORITY" to "CONDITIONAL_ROUTE_NOT_QUALIFIED_BY_LOCAL_RECORDED_REPLAY",
        "RUST_PROVIDER_SCHEDULER_AUTHORITY" to "SHADOW_FORECAST_ONLY_NO_SAFE_PROVIDER_REPLACEMENT",
        "PHYSICAL_DISPLAY_AND_ENERGY_PROMOTION" to "INDEPENDENT_DEVICE_WITNESS_REQUIRED"
    )
}
