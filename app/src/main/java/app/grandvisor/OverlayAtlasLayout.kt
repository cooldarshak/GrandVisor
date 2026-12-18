package app.grandvisor

/** Pure deterministic shelf packing. One power-of-two RGBA page, no extra GL
 * context and no painter reordering. The one-pixel gutter is part of the budget. */
internal data class OverlayAtlasRegion(val x: Int, val y: Int, val width: Int, val height: Int)
internal data class OverlayAtlasLayout(val side: Int, val regions: List<OverlayAtlasRegion>) {
    val bytes: Long get() = side.toLong() * side * 4L
    companion object {
        fun pack(sizes: List<Pair<Int, Int>>, maxSide: Int = 1024): OverlayAtlasLayout? {
            if (sizes.isEmpty() || sizes.size > 128 || maxSide !in 1..1024) return null
            if (sizes.any { (w,h) -> w <= 0 || h <= 0 || w > maxSide - 2 || h > maxSide - 2 }) return null
            val order = sizes.indices.sortedWith(compareByDescending<Int> { sizes[it].second }
                .thenByDescending { sizes[it].first }.thenBy { it })
            var side = 8
            while (side <= maxSide && side.toLong() * side * 4L <= OVERLAY_SPRITE_BYTE_BUDGET) {
                val regions = arrayOfNulls<OverlayAtlasRegion>(sizes.size)
                var x = 0; var y = 0; var rowHeight = 0
                var fits = true
                for (index in order) {
                    val (w,h) = sizes[index]
                    val pw = w + 2; val ph = h + 2
                    if (pw > side || ph > side) { fits = false; break }
                    if (x + pw > side) { x = 0; y += rowHeight; rowHeight = 0 }
                    if (y + ph > side) { fits = false; break }
                    regions[index] = OverlayAtlasRegion(x + 1, y + 1, w, h)
                    x += pw; rowHeight = maxOf(rowHeight, ph)
                }
                if (fits) return OverlayAtlasLayout(side, regions.map { checkNotNull(it) })
                side *= 2
            }
            return null
        }
    }
}

/** Instrumentation-only switch. No preference or user-facing setting; default off.
 * Each View captures the choice at creation, so a retiring worker cannot change it. */
internal object OverlayAtlasExperiment {
    @Volatile var requested = false
    @Volatile var recording = false
    @Volatile var translationGeometry = false
    @Volatile var instancing = false
    @Volatile var damage = false
    @Volatile var coordinated = false
    @Volatile var rawSurface = false
    @Volatile var completeRawMap = false
    @Volatile var completeRawTower = false
    @Volatile var swappy = false
    @Volatile var fineTower = false
    @Volatile var splitTowerCommands = false
    @Volatile var bakedRevisionReuse = false
    @Volatile var motionAdmission = false
}

internal data class OverlayAtlasProof(val frames: Long = 0L, val atlasFrames: Long = 0L,
    val fallbackFrames: Long = 0L, val drawCalls: Long = 0L, val uploads: Long = 0L,
    val instancedFrames: Long = 0L, val damagedFrames: Long = 0L,
    val coordinatedTicks: Long = 0L, val sharedTicks: Long = 0L, val hintedFrames: Long = 0L,
    val swappyFrames:Long=0L,val fineFrames:Long=0L,val incrementalUploads:Long=0L,
    val maxWorkerTextureBytes:Long=0L,val maxWorkerUploadScratchBytes:Long=0L,
    val gpuFenceSupported:Long=0L,val gpuFenceCompleted:Long=0L,val gpuFenceSkipped:Long=0L,
    val gpuFenceFailed:Long=0L,val maxGpuFenceObservationNs:Long=0L,
    val presentSupported:Long=0L,val presentRequested:Long=0L,val presentCompleted:Long=0L,
    val presentInvalid:Long=0L,val presentQueryFailed:Long=0L,val presentExpired:Long=0L,
    val presentIdFailed:Long=0L,val maxPresentDelayNs:Long=0L,
    val geometryUploadBytes:Long=0L,val textureRunBuilds:Long=0L,val splitGeometryFrames:Long=0L) {
    operator fun plus(other: OverlayAtlasProof) = OverlayAtlasProof(frames + other.frames,
        atlasFrames + other.atlasFrames, fallbackFrames + other.fallbackFrames,
        drawCalls + other.drawCalls, uploads + other.uploads, instancedFrames + other.instancedFrames, damagedFrames + other.damagedFrames,
        coordinatedTicks + other.coordinatedTicks, sharedTicks + other.sharedTicks, hintedFrames + other.hintedFrames, swappyFrames + other.swappyFrames,fineFrames+other.fineFrames,incrementalUploads+other.incrementalUploads,
        maxOf(maxWorkerTextureBytes,other.maxWorkerTextureBytes),
        maxOf(maxWorkerUploadScratchBytes,other.maxWorkerUploadScratchBytes),
        maxOf(gpuFenceSupported,other.gpuFenceSupported),gpuFenceCompleted+other.gpuFenceCompleted,
        gpuFenceSkipped+other.gpuFenceSkipped,gpuFenceFailed+other.gpuFenceFailed,
        maxOf(maxGpuFenceObservationNs,other.maxGpuFenceObservationNs),
        maxOf(presentSupported,other.presentSupported),presentRequested+other.presentRequested,
        presentCompleted+other.presentCompleted,presentInvalid+other.presentInvalid,
        presentQueryFailed+other.presentQueryFailed,presentExpired+other.presentExpired,
        presentIdFailed+other.presentIdFailed,maxOf(maxPresentDelayNs,other.maxPresentDelayNs),
        geometryUploadBytes+other.geometryUploadBytes,textureRunBuilds+other.textureRunBuilds,
        splitGeometryFrames+other.splitGeometryFrames)
}
