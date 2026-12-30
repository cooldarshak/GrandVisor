package app.grandvisor.tiled

import app.grandvisor.PitwallPlayerMemoryPolicy

/** Opt-in measurements only. No network, no authority to arm a cut. */
internal object CameraExperimentPolicy {
    fun tryCurrent(clock:ArchiveStartupClock,queued:Boolean,availableMs:Long,reserveMs:Long,
                   missing:Int,programmeReads:Int,thermalRoom:Boolean):Boolean =
        queued && thermalRoom && clock.upcomingCameraChange && clock.advancing && clock.speed==1f &&
        clock.rendererReadUs>=0 && programmeReads==0 && missing==1 && clock.recentReadMs in 1L..4_000L &&
        availableMs in 1L..6_000L && clock.recentReadMs*5/4+100L<=availableMs &&
        reserveMs>=availableMs+ArchiveCameraChange.QUEUE_LEAD_MS+2L*PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS

    fun boundedWorkers(admitted:Int,clock:ArchiveStartupClock,ageMs:Long,busy:Int):Int {
        val reserve=clock.programmeBufferMs ?: return admitted
        if (admitted<=1 || ageMs !in 0..60_000 || clock.recentReadMs !in 1..60_000 ||
            clock.speed !in 0.25f..2f || reserve<0 || !clock.advancing) return admitted
        val wallMs=(reserve/maxOf(1.0,clock.speed.toDouble())).toLong()-ageMs
        val forecast=clock.recentReadMs*5/4+ArchiveCameraChange.QUEUE_LEAD_MS
        // Never borrow more lanes than the platform granted. Re-evaluate
        // when a worker finishes or the programme's reserve changes.
        return if (busy>0 || wallMs-forecast<PitwallPlayerMemoryPolicy.REBUFFER_FLOOR_MS) 1 else admitted
    }
}
