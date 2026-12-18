package app.grandvisor

/**
 * A single visible L3 feed can use SurfaceView so Android composes video independently of the
 * Compose timing/map overlays. Multiple L3 feeds keep TextureView because arbitrary tile overlap
 * and z-order must be preserved. L1 always uses SurfaceView for secure output.
 */
internal fun useTextureViewForFeed(usesSoftwareDrm: Boolean, visibleFeedCount: Int): Boolean =
    usesSoftwareDrm && visibleFeedCount > 1

/** The selected count can grow before the new atlas has a picture. The
 * exact visible incumbent is still the same sole direct output. */
internal fun soleDirectPresentation(selectedFeeds:Int,retainedPreview:Boolean):Boolean =
    selectedFeeds==1||retainedPreview
