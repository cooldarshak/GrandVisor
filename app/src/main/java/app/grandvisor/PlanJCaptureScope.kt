package app.grandvisor
/** Pure publication of opt-in capture identity; probes do not initialize the
 * Android log writer and Handler just to check whether a capture exists. */
internal object PlanJCaptureScope {
    @Volatile var id:String?=null
}
