package app.grandvisor

/** Independent build-time rollbacks. These never grant media access or
 * change the route, decoder limit, user quality, or programme reserve. */
internal object CameraDeliveryPolicy {
    const val SHARED_FOREGROUND = true
    const val TWO_WINDOWS = true
    const val RETAIN_PRIOR = true
    const val GROUP_ADMISSION = true
    const val ADAPTIVE_RESERVE = true
}
