package app.grandvisor.scene

/** Existing rollback must retire the incompatible rolling source before a fresh install. */
internal class RollingAtlasReplacementRequired(cause: Throwable? = null) :
    java.io.IOException("Rolling atlas replacement could not preserve its validated playback clock", cause)
