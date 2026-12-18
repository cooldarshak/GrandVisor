package app.grandvisor

/** Test only an advertised exact alternate rendition; no automatic downgrade
 * or unadvertised height substitution. The selected result is diagnostic. */
internal object PlanRQualityScenario {
    fun alternate(actualHeight:Int,offered:List<VideoQuality>):VideoQuality? =
        offered.filter{it.targetHeight>0&&it.targetHeight!=actualHeight}
            .minWithOrNull(compareBy<VideoQuality>{kotlin.math.abs(it.targetHeight-actualHeight)}
                .thenByDescending{it.targetHeight})
}
