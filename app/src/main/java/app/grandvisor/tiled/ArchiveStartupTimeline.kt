package app.grandvisor.tiled

/** One startup owner's monotonic stage receipts. Callback/decoder output is
 * not physical presentation. A seek or replacement epoch cannot complete
 * an earlier startup timeline. Missing or reordered intervals stay unknown. */
internal class ArchiveStartupTimeline(private val createdMs:Long) {
    enum class Stage {
        PREPARE_ENTER, PROGRESSIVE_PREFIX_READY, COMPLETE_PARENT_READY, STATIC_MPD_VALIDATED,
        HOST_MEDIA_SOURCE_INSTALL, MEDIA3_PREPARE_DISPATCHED, MEDIA3_INIT_OPEN, MEDIA3_FIRST_FRAGMENT_OPEN,
        MEDIA3_FIRST_FRAGMENT_READ, MEDIA3_VIDEO_INPUT_FORMAT, MEDIA3_FIRST_VIDEO_FRAME_RELEASE_REQUEST,
        DECODER_INITIALIZED, DECODER_FIRST_FRAME, HOST_EXACT_INSTALLED_SOURCE_REUSED, HOST_INSTALL_FAILED,
        MEDIA3_VIDEO_TRACK_SELECTED, MEDIA3_AUDIO_TRACK_SELECTED, MEDIA3_TEXT_TRACK_SELECTED,
        MEDIA3_STATE_READY_CALLBACK, MEDIA3_MERGED_TIMELINE_CALLBACK, MEDIA3_REAL_MERGED_TIMELINE_CALLBACK,
        MEDIA3_SOURCE_ONLY_PREPARE_START, MEDIA3_SOURCE_ONLY_TIMELINE_READY,
        MEDIA3_SOURCE_ONLY_TRANSFER_ACKNOWLEDGED, MEDIA3_SOURCE_ONLY_TRANSFER_UNVERIFIED,
        MEDIA3_SOURCE_ONLY_NOT_ELIGIBLE, MEDIA3_SOURCE_ONLY_TIMEOUT, MEDIA3_SOURCE_ONLY_LOOPER_ENTER,
        MEDIA3_SOURCE_ONLY_FIRST_CALLBACK, MEDIA3_SOURCE_ONLY_PLACEHOLDER, MEDIA3_SOURCE_ONLY_PREPARE_FAILED,
        MEDIA3_SOURCE_ONLY_REJECTED, MEDIA3_SOURCE_ONLY_CALLER_RETIRED, HANDOFF_LEASE_CONFIRMED,
        INCUMBENT_RUNNING_UNTIL_COMPATIBLE_INSTALL, SOURCE_DECODERS_RELEASED
    }
    private var epoch:Long?=null
    private val times=LongArray(Stage.entries.size){-1L}
    @Synchronized fun begin(currentEpoch:Long,nowMs:Long){
        if(epoch!=null||currentEpoch<0||nowMs<createdMs)return
        epoch=currentEpoch
        times[Stage.PREPARE_ENTER.ordinal]=nowMs-createdMs
    }
    @Synchronized fun record(currentEpoch:Long,stage:String,nowMs:Long){
        if(epoch!=currentEpoch||nowMs<createdMs)return
        val known=Stage.entries.firstOrNull{it.name==stage}?:return
        val elapsed=nowMs-createdMs
        if(elapsed<times[Stage.PREPARE_ENTER.ordinal]||times[known.ordinal]>=0)return
        times[known.ordinal]=elapsed
    }
    @Synchronized fun snapshot(currentEpoch:Long):Map<String,Any?> {
        fun at(stage:Stage)=times[stage.ordinal].takeIf{it>=0}
        fun delta(from:Stage,to:Stage):Long?{
            if(epoch!=currentEpoch)return null
            val a=at(from)?:return null
            val b=at(to)?:return null
            return (b-a).takeIf{it>=0}
        }
        val ready=if(at(Stage.PROGRESSIVE_PREFIX_READY)!=null)Stage.PROGRESSIVE_PREFIX_READY
            else Stage.COMPLETE_PARENT_READY
        return linkedMapOf(
            "startupEpoch" to epoch,"currentEpoch" to currentEpoch,"epochCurrent" to (epoch==currentEpoch),
            "stageClock" to "ELAPSED_REALTIME_MS_FROM_SESSION_CREATION",
            "stages" to Stage.entries.associate{it.name to at(it)},
            "prepareToRequiredMediaReadyMs" to delta(Stage.PREPARE_ENTER,ready),
            "availabilityToPrepareDispatchMs" to delta(ready,Stage.MEDIA3_PREPARE_DISPATCHED),
            "prepareDispatchToFirstReadMs" to delta(Stage.MEDIA3_PREPARE_DISPATCHED,Stage.MEDIA3_FIRST_FRAGMENT_READ),
            "sourceOnlyLooperQueueMs" to delta(Stage.MEDIA3_SOURCE_ONLY_PREPARE_START,Stage.MEDIA3_SOURCE_ONLY_LOOPER_ENTER),
            "sourceOnlyFirstCallbackMs" to delta(Stage.MEDIA3_SOURCE_ONLY_LOOPER_ENTER,Stage.MEDIA3_SOURCE_ONLY_FIRST_CALLBACK),
            "sourceOnlyTimelinePrepareMs" to delta(Stage.MEDIA3_SOURCE_ONLY_PREPARE_START,Stage.MEDIA3_SOURCE_ONLY_TIMELINE_READY),
            "prepareDispatchToRealTimelineMs" to delta(Stage.MEDIA3_PREPARE_DISPATCHED,Stage.MEDIA3_REAL_MERGED_TIMELINE_CALLBACK),
            "prepareDispatchToInitOpenMs" to delta(Stage.MEDIA3_PREPARE_DISPATCHED,Stage.MEDIA3_INIT_OPEN),
            "realTimelineCallbackToInitOpenMs" to delta(Stage.MEDIA3_REAL_MERGED_TIMELINE_CALLBACK,Stage.MEDIA3_INIT_OPEN),
            "initOpenToFirstReadMs" to delta(Stage.MEDIA3_INIT_OPEN,Stage.MEDIA3_FIRST_FRAGMENT_READ),
            "realTimelineToFirstReadMs" to delta(Stage.MEDIA3_REAL_MERGED_TIMELINE_CALLBACK,Stage.MEDIA3_FIRST_FRAGMENT_READ),
            "firstReadToCodecReleaseRequestMs" to delta(Stage.MEDIA3_FIRST_FRAGMENT_READ,Stage.MEDIA3_FIRST_VIDEO_FRAME_RELEASE_REQUEST),
            "prepareDispatchToRenderedCallbackMs" to delta(Stage.MEDIA3_PREPARE_DISPATCHED,Stage.DECODER_FIRST_FRAME),
            "physicalPresentation" to "UNVERIFIED"
        )
    }
}
