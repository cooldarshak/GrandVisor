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
    private var staleBuffers = 0
    private var terminalStale = 0

    // Keep a second clock for the GL cadence sample. The capture worker
    // flushes log bursts more frequently than the renderer emits windows.
    private var frameOwner: String? = null
    private var windowPolls = 0
    private var multiAcquired = 0
    private var peakDequeued = -1
    private var nextWindow: String? = null

    private fun resetCadence(owner: String? = null) {
        frameOwner = owner
        windowPolls = 0
        multiAcquired = 0
        peakDequeued = -1
    }

    private fun scene(line: String) {
        val id = line.number(" decoderInputSurfaceId=")
        val generation = video.keys.singleOrNull()
        if (generation == null || id == null || id != video[generation] || terminal.isNotEmpty()) {
            resetCadence()
            return
        }
        // Require two consecutive matching snapshots. A window that spans a
        // decoder replacement cannot be attributed to either generation.
        val duration = line.number(" cadenceWindowNs=")?.toLongOrNull() ?: 0L
        if (generation == frameOwner && duration > 0L) {
            nextWindow = "SCENE_QUEUE_WINDOW scope=PROCESS_LOG_OVERLAP generation=$generation " +
                "inputSurfaceId=$id durationNs=$duration polls=$windowPolls multiAcquired=$multiAcquired " +
                "peakDequeued=$peakDequeued submitted=${line.number(" pacingPresented=")} " +
                "callbackGaps=${line.number(" callbackGaps45ms=")} displayGaps=${line.number(" displayGaps45ms=")} " +
                "latchContention=${line.number(" latchContentionDraws=")} epochs=${line.number(" timestampEpochTransitions=")} " +
                "nativeProducerIdentity=UNVERIFIED"
        }
        resetCadence(generation)
    }

    fun drainCadence(): String? = nextWindow.also { nextWindow = null }

    private fun String.number(key: String): String? {
        val i = indexOf(key)
        if (i < 0) return null
        return substring(i + key.length).substringBefore(' ').removeSuffix(",").takeIf { it.toLongOrNull() != null }
    }

    fun observe(line: String) {
        if ("GrandVisorSingleDecoder: SINGLE_DECODER_SCENE " in line) {
            scene(line)
            return
        }
        if ("Codec2-OutputBufferQueue: receiving stale buffer:" in line) {
            noteGeneration()
            staleBuffers++
            if (terminal.isNotEmpty()) terminalStale++
            return
        }
        if ("PitwallPlayback: " in line) {
            when {
                " CODEC_OWNER_STARTED " in line && " role=video " in line -> {
                    val generation = line.number(" generation=") ?: return
                    resetCadence()
                    if (video.size < 16) video[generation] = line.number(" surfaceId=") ?: return
                }
                " SCENE_TERMINAL_BEGIN " in line -> {
                    resetCadence()
                    if (terminal.size < 16) terminal.add(line.number(" surfaceId=") ?: return)
                }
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

    fun nonblockingPoll(line: String) {
        if (video.isEmpty()) return
        noteGeneration()
        if (terminal.isEmpty()) activePolls++ else terminalPolls++
        if (frameOwner != null) {
            windowPolls++
            if ((line.number(" acquiredCount: ")?.toIntOrNull() ?: 0) >= 2) multiAcquired++
            line.number(" dequeuedCount: ")?.toIntOrNull()?.let { peakDequeued = maxOf(peakDequeued,it) }
        }
    }

    fun drain(): String? {
        if (duringRelease + duringPlayback + other + violations + activePolls + terminalPolls + staleBuffers == 0) return null
        val record = "SCENE_NATIVE_QUEUE scope=PROCESS_LOG_ORDER activeVideoGeneration=${soleGeneration ?: "UNKNOWN"} " +
            "activePollOverlap=$activePolls terminalPollOverlap=$terminalPolls " +
            "terminalOverlap=$duringRelease playbackOverlap=$duringPlayback unclassified=$other " +
            "releasePlaceholder=$platformPlaceholder nativeFree=$free nativeAcquired=$acquired " +
            "nativeStale=$staleBuffers terminalStale=$terminalStale " +
            "clientInvalidReturns=$violations nativeSlotToClientIndex=UNKNOWN"
        resetWindow()
        return record
    }

    private fun resetWindow() {
        activePolls = 0; terminalPolls = 0
        staleBuffers = 0; terminalStale = 0
        duringRelease = 0; duringPlayback = 0; other = 0
        free = 0; acquired = 0; platformPlaceholder = 0; violations = 0
        soleGeneration = null
    }

    fun clear() {
        resetWindow()
        resetCadence()
        nextWindow = null
        video.clear()
        terminal.clear()
    }
}
