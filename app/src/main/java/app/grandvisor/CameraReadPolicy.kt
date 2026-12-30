package app.grandvisor

/** Shared camera preferences and private preparation order. */
internal object CameraReadPolicy {
    fun externalFloor(enabled:Boolean,quality:VideoQuality):Int =
        if (enabled && quality.maxHeight>=720) 720 else 0

    // The shortlist can outlive a full layout. Four transport permits bound
    // active work; a low-memory or warm device considers fewer cameras.
    fun shortlistSize(constrained: Boolean): Int = if (constrained) 4 else 6

    // Reserve both sides together when there is room. Do not split a
    // later pair just to fill the tail of this pass. One remaining slot
    // can still prepare a participant in the first event.
    fun participants(shots: List<DirectorShot>, available: Map<String,List<Channel>>,
                     room: Int): Map<Channel,DirectorShot> {
        val selected = linkedMapOf<Channel,DirectorShot>()
        for (shot in shots.sortedBy { it.preparationUtc }) {
            val free = room - selected.size
            if (free <= 0) break
            val needed = shot.drivers.mapNotNull { available[it]?.singleOrNull() }
                .distinct().filterNot(selected::containsKey)
            if (needed.size == 2 && free == 1 && room >= 2) continue
            for (camera in needed.take(free)) selected[camera] = shot
        }
        return selected
    }

    fun mixedCeiling(qualities: List<VideoQuality>, programmeAutoHeight: Int) =
        qualities.maxOf { if (it == VideoQuality.AUTO) programmeAutoHeight else it.targetHeight }

    // A per-feed choice, even explicit Auto, has priority. Retain a lower
    // global data ceiling. Neither driver role nor defaults are persisted.
    fun quality(request: VideoQuality, driver: Boolean, explicit: Boolean): VideoQuality =
        if (driver && !explicit && request.maxHeight > 540) VideoQuality.P540 else request
}
