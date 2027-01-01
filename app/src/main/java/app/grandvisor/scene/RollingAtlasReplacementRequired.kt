package app.grandvisor.scene

/** Existing rollback must retire the incompatible rolling source before a fresh install. */
internal class RollingAtlasReplacementRequired(cause: Throwable? = null) :
    java.io.IOException("Rolling atlas replacement could not preserve its validated playback clock", cause)

/** The next live publication can be tried while the installed atlas owns playback. */
internal class RollingAtlasWindowNotReady :
    java.io.IOException("Replacement atlas does not yet cover the current playback position")

/** The candidate failed after source installation and the exact prior
 * Media3 source was reinstalled. Presentation still needs a fresh frame. */
internal class RollingAtlasPreviousSourceRestored(cause: Exception) :
    java.io.IOException("Rolling replacement rejected and previous source restored", cause)
