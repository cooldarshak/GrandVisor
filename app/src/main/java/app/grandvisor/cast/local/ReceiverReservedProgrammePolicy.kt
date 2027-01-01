package app.grandvisor.cast.local

/** The A12 marker is optional for normal reserved startup and cannot authorize it. */
internal object ReceiverReservedProgrammePolicy {
    fun markerAllowed(reservedProgramme: Boolean, a12Startup: Boolean): Boolean =
        !a12Startup || reservedProgramme
}
