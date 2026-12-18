package app.grandvisor

/** Exact production presentation-key contract, no Android runtime needed. */
fun main() {
    val session = Any()
    val old = Any()
    val initial = timingOverlayKey(session, old, "race/Q", true, 1000)
    repeat(1000) { i ->
        check(initial == timingOverlayKey(session, Any(), "race/Q", true, 1000L+i)) {
            "Same live session refresh invalidated display at $i"
        }
    }
    check(initial != timingOverlayKey(Any(), old, "race/Q", true, 1000))
    check(initial != timingOverlayKey(session, old, "race/R", true, 1000))
    check(initial != timingOverlayKey(session, old, "race/Q", false, 1000))
    val archive = timingOverlayKey(session, old, "race/Q", false, 1000)
    check(archive == timingOverlayKey(session, Any(), "race/Q", false, 1000))
    check(archive != timingOverlayKey(session, old, "race/Q", false, 1001))
    check(timingOverlayKey(null, old, "", true, 1000) != timingOverlayKey(null, Any(), "", true, 1000))
    println("PASS: 1000 live refreshes retain the same presentation owner; six session/source/clock/unknown-owner checks")
}
