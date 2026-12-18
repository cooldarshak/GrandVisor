package app.grandvisor.tiled

/** Local rolling HLS only. Never turn an unfinished source into finite VOD.
 * The ordinary audio player's real window origin is the common clock.
 * A moving/sliding or rewritten playlist needs a new composition generation;
 * never silently shift an already-published decoder timeline. */
internal class GrowingHlsClock {
    data class Reference(val label: String, val startUs: Long)
    data class Playlist(val label: String, val ended: Boolean, val hasPdt: Boolean,
        val startUs: Long, val mediaSequence: Long, val discontinuity: Int,
        val count: Int, val durationUs: Long, val firstDurationUs: Long)
    private var origin: Reference? = null
    private var previous: List<Playlist>? = null

    /** Null means ordinary complete replay. Throws a typed retryable error for
     * missing initial evidence, or permanent error for unsafe epoch changes. */
    fun resolve(reference: Reference?, playlists: List<Playlist>): Long? {
        if (origin == null && playlists.all { it.ended }) return null
        if (playlists.any { it.count == 0 })
            throw ArchivePlaylistPending("A selected feed has not published media segments yet")
        if (reference == null || reference.startUs <= 0L || playlists.any { !it.hasPdt || it.startUs <= 0L })
            throw ArchivePlaylistPending("Waiting for the selected feeds and audio to publish a common HLS clock")
        val clock = playlists.singleOrNull { it.label == reference.label }
            ?: throw PermanentCaptureException("Rolling HLS audio clock feed is not selected")
        val oldOrigin = origin
        if (oldOrigin != null && oldOrigin != reference)
            throw PermanentCaptureException("HLS playback window moved; restart composition at the new position")
        // Media3 exposes windowStartTimeMs at millisecond precision. Do not
        // treat a separate segment alignment tolerance as clock-origin proof.
        if (kotlin.math.abs(clock.startUs - reference.startUs) > 999L)
            throw ArchivePlaylistPending("Waiting for the audio and video HLS window origins to align")
        val old = previous
        if (old != null && (old.size != playlists.size || old.zip(playlists).any { (a, b) ->
            a.label != b.label || a.startUs != b.startUs || a.mediaSequence != b.mediaSequence ||
                a.discontinuity != b.discontinuity || a.firstDurationUs != b.firstDurationUs ||
                b.count < a.count || b.durationUs < a.durationUs ||
                a.ended && (!b.ended || a.count != b.count || a.durationUs != b.durationUs)
        })) throw PermanentCaptureException("HLS playlist window changed; restart composition at the new position")
        origin = reference
        previous = playlists.toList()
        return reference.startUs
    }

    fun reset() { origin = null; previous = null }
}


/** Retain a finite picture during growing-HLS preparation only when the
 * real ordinary programme has the same position-zero clock. A different
 * origin requires a separate explicit timeline transition, not a rewind or
 * a clamped guess while the old scene remains active. */
internal object GrowingHlsHandoffClock {
    fun sameOrigin(finiteOriginMs:Long?,ordinaryOriginMs:Long?):Boolean =
        finiteOriginMs!=null&&finiteOriginMs>0L&&ordinaryOriginMs==finiteOriginMs
    fun reference(label:String,finiteOriginMs:Long?,ordinaryOriginMs:Long?):GrowingHlsClock.Reference? {
        if(label.isBlank()||!sameOrigin(finiteOriginMs,ordinaryOriginMs))return null
        val origin=requireNotNull(ordinaryOriginMs)
        if(origin>Long.MAX_VALUE/1000L)return null
        return GrowingHlsClock.Reference(label,origin*1000L)
    }
}
