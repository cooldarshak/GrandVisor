package app.grandvisor.scene

/** Opt-in clear synchronous output-host retention never implies producer input
 * retention. Each generation must have an independently identifying format. */
internal object ClearSceneOwnerReusePolicy {
    fun compatible(old: VideoScene, next: VideoScene): Boolean =
        old.atlasGeneration > 0L && next.atlasGeneration > 0L &&
            old.atlasGeneration != next.atlasGeneration &&
            !old.codecFormatId.isNullOrBlank() && !next.codecFormatId.isNullOrBlank() &&
            old.codecFormatId != next.codecFormatId &&
            old.atlasWidth == next.atlasWidth && old.atlasHeight == next.atlasHeight &&
            old.sourceFrameRate > 0.0 && old.sourceFrameRate == next.sourceFrameRate
}
