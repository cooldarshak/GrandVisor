package app.grandvisor

/** Fixed profiles only; Custom is a vector editor, not a seventh candidate. */
internal object PlanJAutoSchedule {
    const val ANCHOR_MS=3_600_000L
    enum class Step(val label:String,val seconds:Int){
        NATIVE("Native allocation trace",90),
        JAVA("Java object graph",25),
        SYSTEM("System trace",60),
        FUNCTIONAL("Functional check",30),
        PERFORMANCE("Performance screen",120),
        ENDURANCE("Battery / endurance",300),
        SEEK("Seek recovery",120)
    }
    // Require the actual deferred seek dispatch; a previously playing frame
    // within the broad anchor range is not a post-seek readiness signal.
    fun seekCommitted(before:Long,after:Long,pending:Boolean,position:Long,target:Long,active:Boolean)=
        after>before&&!pending&&active&&position>=target-1000L&&position<=target+35_000L
    fun progressed(initialPosition:Long,position:Long,initialFrames:Int,frames:Int)=
        position>=initialPosition+3000L&&frames>=initialFrames+2
    val steps=Step.entries.toList()
    val profiles get()=PlanJProfileRegistry.mobile.filter{it.kind==PlanJProfileRegistry.Kind.LEGACY||it.kind==PlanJProfileRegistry.Kind.FIXED}
    // All distinct fixed vectors exposed by the TV and mobile menus. Aliases
    // use their canonical ID because activation and resume evidence use it.
    fun profilesFor(tv:Boolean):List<PlanJProfileRegistry.Entry> =
        if(!tv)profiles else (PlanJProfileRegistry.tv+PlanJProfileRegistry.mobile)
            .filter{it.kind==PlanJProfileRegistry.Kind.LEGACY||it.kind==PlanJProfileRegistry.Kind.FIXED}
            .distinctBy{it.canonical}
            .map{PlanJSelection(it.id).canonicalized().entry}
    val minimumReplayMs get()=ANCHOR_MS+(steps.maxOf{it.seconds}+90)*1000L
}
