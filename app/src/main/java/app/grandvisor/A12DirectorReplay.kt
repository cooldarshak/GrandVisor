package app.grandvisor

/** Only the diagnostic event stream is synthetic. Playback still owns UTC, the
 * channels, camera admission and publication. A matched seek may land before
 * lights out or while the archive is partial, so don't mix in archive events. */
internal class A12DirectorReplay(
    source: SessionTiming,
    private val operation: String,
    private val participants: List<String>,
    private val stamp: Long,
    opponent: String? = null,
) {
    private val detector = DirectorCoverage()
    private val fixture = SessionTiming(
        "Race", source.drivers.filterKeys(participants::contains), emptyMap(), emptyMap(),
        source.outline, source.hasStartFinish, emptyList(), stamp, startedUtc = stamp,
        geometry = source.geometry
    ).apply {
        if (operation == "DIRECTOR_INCIDENT") {
            directorControl = listOf(DirectorControlEvent(stamp, participants.first(), "Replay incident"))
        }
    }
    private val signals = when (operation) {
        "DIRECTOR_STALE", "DIRECTOR_REPLAY" -> {
            val at = if (operation == "DIRECTOR_STALE") stamp - maxOf(SmartDirector.MAX_AGE_MS, 60_000L) - 1 else stamp
            listOf(DirectorMoment(participants.first(), at, DirectorReason.BATTLE, opponent))
        }
        "DIRECTOR_PASS", "DIRECTOR_PAIRS" -> participants.chunked(2).map {
            DirectorMoment(it.first(), stamp, DirectorReason.OVERTAKE, it.last())
        }
        else -> emptyList()
    }
    val pits = if (operation == "DIRECTOR_PIT")
        DirectorPitFrame(participants.map { DirectorPitVisit(it, stamp) }, emptyMap()) else null

    fun shots(utc: Long, view: DirectorView): List<DirectorShot> {
        if (operation == "DIRECTOR_RESTART" && view == DirectorView.RESTART && utc >= stamp)
            return listOf(DirectorShot(view, participants, stamp))
        return detector.sample(fixture, utc, null, signals, setOf(view))
            .filter { it.view == view && it.hasParticipants && it.drivers.all(participants::contains) }
    }
}

/** Only drive another synthetic tick after the preceding edit has actually
 * advanced a strict subset of this scenario. Never retry a failed edit,
 * unrelated camera, user selection, or a completed group. */
internal fun continueDirectorReplay(operation:String, intended:Set<String>, shown:Set<String>,
                                    receipt:org.json.JSONObject, elapsedNs:Long):Boolean {
    if (operation!="DIRECTOR_PAIRS" && operation!="DIRECTOR_PIT") return false
    if (elapsedNs !in 0L until 15_000_000_000L || shown.isEmpty() ||
        shown.size>=intended.size || !intended.containsAll(shown)) return false
    return receipt.optJSONObject("a6")?.optString("controller")=="DIRECTOR" &&
        receipt.optString("outcome")=="MOVING_REQUESTED_ATLAS" &&
        receipt.optJSONArray("requestedSources")?.length()==shown.size+1
}
