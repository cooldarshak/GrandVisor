package app.grandvisor.scene

/**
 * Count before DiagnosticHistory compacts the process log. A native producer
 * name does not encode a Java object ID. Report temporal overlap separately
 * from the adapter's actual output-index ledger. No actions on log events.
 */
internal class SceneNativeQueueEvidence {
    private val video = mutableMapOf<String, String>()
    private val terminal = mutableSetOf<String>()
    private var soleGeneration: String? = null
    private var activePolls = 0
    private var terminalPolls = 0
    private var duringPlayback = 0
    private var duringRelease = 0
    private var other = 0
    private var free = 0
    private var acquired = 0
    private var platformPlaceholder = 0
    private var violations = 0

    private fun String.number(key: String): String? {
        val i = indexOf(key)
        if (i < 0) return null
        return substring(i + key.length).substringBefore(' ').takeIf { it.toLongOrNull() != null }
    }

    fun observe(line: String) {
        if ("PitwallPlayback: " in line) {
            when {
                " CODEC_OWNER_STARTED " in line && " role=video " in line -> {
                    val generation = line.number(" generation=") ?: return
                    if (video.size < 16) video[generation] = line.number(" surfaceId=") ?: return
                }
                " SCENE_TERMINAL_BEGIN " in line ->
                    if (terminal.size < 16) terminal.add(line.number(" surfaceId=") ?: return)
                " SCENE_TERMINAL_RELEASE " in line -> {
                    val surface = line.number(" surfaceId=") ?: return
                    terminal.remove(surface)
                    video.entries.removeAll { it.value == surface }
                }
                " CODEC_OWNER_RETIRED " in line && " role=video " in line -> {
                    val generation = line.number(" generation=") ?: return
                    // Android can still be detaching slots after adapter.release().
                    val surface = video[generation] ?: return
                    if (surface !in terminal) video.remove(generation)
                }
                " CODEC_OWNER_INVALID_RETURN " in line && " role=video " in line -> violations++
            }
            return
        }
        if ("BufferQueueProducer:" !in line ||
            ("detachBuffer: slot" !in line && "cancelBuffer: slot" !in line)) return
        noteGeneration()
        when {
            terminal.isNotEmpty() -> duringRelease++
            video.isNotEmpty() -> duringPlayback++
            else -> other++
        }
        if ("[MediaCodec.release]" in line) platformPlaceholder++
        if ("state = FREE" in line) free++
        if ("state = ACQUIRED" in line) acquired++
    }

    private fun noteGeneration() {
        val generation = video.keys.singleOrNull() ?: "UNKNOWN"
        if (soleGeneration == null) soleGeneration = generation
        else if (soleGeneration != generation) soleGeneration = "MIXED"
    }

    fun nonblockingPoll() {
        if (video.isEmpty()) return
        noteGeneration()
        if (terminal.isEmpty()) activePolls++ else terminalPolls++
    }

    fun drain(): String? {
        if (duringRelease + duringPlayback + other + violations + activePolls + terminalPolls == 0) return null
        val record = "SCENE_NATIVE_QUEUE scope=PROCESS_LOG_ORDER activeVideoGeneration=${soleGeneration ?: "UNKNOWN"} " +
            "activePollOverlap=$activePolls terminalPollOverlap=$terminalPolls " +
            "terminalOverlap=$duringRelease playbackOverlap=$duringPlayback unclassified=$other " +
            "releasePlaceholder=$platformPlaceholder nativeFree=$free nativeAcquired=$acquired " +
            "clientInvalidReturns=$violations nativeSlotToClientIndex=UNKNOWN"
        resetWindow()
        return record
    }

    private fun resetWindow() {
        activePolls = 0; terminalPolls = 0
        duringRelease = 0; duringPlayback = 0; other = 0
        free = 0; acquired = 0; platformPlaceholder = 0; violations = 0
        soleGeneration = null
    }

    fun clear() {
        resetWindow()
        video.clear()
        terminal.clear()
    }
}
