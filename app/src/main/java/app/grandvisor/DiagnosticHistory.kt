package app.grandvisor

internal class DiagnosticHistory {
    private data class Burst(val waitKind:String, var repeats: Int = 0, var last: String = "")
    private val nativeQueues = app.grandvisor.scene.SceneNativeQueueEvidence()
    private val queueTotals=java.util.concurrent.atomic.AtomicLongArray(3)
    fun bufferQueueTotals():LongArray=LongArray(3){queueTotals.get(it)}
    private val deadCodecMessages = java.util.concurrent.atomic.AtomicLong()
    fun deadCodecMessageCount() = deadCodecMessages.get()
    private val bursts = LinkedHashMap<String, Burst>()
    private val milestones = ArrayDeque<String>()
    private val latestCameraRuns = linkedMapOf<String,String>()
    private var replayStart: String? = null
    private var repeatedFrameworkRateHints = 0
    private var latestFrameworkRateHint: String? = null

    fun accept(line: String): String? {
        nativeQueues.observe(line)
        if ("android.media.MediaCodec\$EventHandler" in line && "sending message to a Handler on a dead thread" in line)
            deadCodecMessages.incrementAndGet()
        // Android 16/Compose prints this platform diagnostic at display cadence.
        // Retain the first exact record, count every following repeat, and
        // preserve the last full record in the periodic summary. This keeps
        // important codec/HEVC lines in the 5MB rotating capture.
        if ("View    : setRequestedFrameRate frameRate=NaN" in line &&
            "androidx.compose.ui.platform." in line) {
            repeatedFrameworkRateHints++
            latestFrameworkRateHint = line
            if (repeatedFrameworkRateHints > 1) return null
        }
        val tag = line.indexOf("BufferQueueProducer:")
        val timeout = line.indexOf("dequeueBuffer: waitForFreeSlotThenRelock: timeout")
        if (tag < 0 || timeout <= tag) return line
        // The same producer can change from an immediate poll to a timed
        // dequeue. Never merge those modes into a single misleading count.
        val valueAt=line.indexOf("mDequeueTimeout:",timeout).takeIf{it>=0}
            ?:line.indexOf("mDequeueTimeout=",timeout).takeIf{it>=0}
        val wait=valueAt?.let{at->
            val start=at+"mDequeueTimeout:".length
            val tail=line.substring(start).trimStart()
            tail.takeWhile{it=='-'||it in '0'..'9'}.toLongOrNull()
        }
        val kind=when{
            wait==0L->"NONBLOCKING_REFUSAL"
            wait!=null&&wait>0L->"TIMED_DEQUEUE"
            else->"UNKNOWN"
        }
        queueTotals.incrementAndGet(when(kind){"NONBLOCKING_REFUSAL"->0;"TIMED_DEQUEUE"->1;else->2})
        if (wait == 0L) nativeQueues.nonblockingPoll(line)
        // Keep the observed producer/consumer pressure of each poll.
        // Previously, unlike states were all attributed to the last sample.
        val state = line.indexOf("dequeuedCount:", timeout)
        val surface = line.substring(tag, timeout)+"|"+kind +
            if (state >= 0 && valueAt != null && state < valueAt) line.substring(state,valueAt) else ""
        val burst = bursts[surface]
        if (burst == null) {
            if (bursts.size < 32) bursts[surface] = Burst(kind)
            return line
        }
        burst.repeats++
        burst.last = line
        return null
    }

    fun drain(): List<String> {
        val summaries = bursts.values.mapNotNull {
            if (it.repeats == 0) null else "BUFFER_QUEUE_TIMEOUT repeats=${it.repeats} " +
                (if(it.waitKind=="UNKNOWN") "" else "kind=${it.waitKind} physicalPresentation=NOT_MEASURED ")+"last=${it.last}"
        }.toMutableList()
        bursts.clear()
        nativeQueues.drain()?.let(summaries::add)
        nativeQueues.drainCadence()?.let(summaries::add)
        if (repeatedFrameworkRateHints > 1) {
            summaries += "PLATFORM_FRAME_RATE_NAN repeats=${repeatedFrameworkRateHints - 1} " +
                "last=${latestFrameworkRateHint.orEmpty()}"
        }
        repeatedFrameworkRateHints = 0
        latestFrameworkRateHint = null
        return summaries
    }

    fun retain(line: String) {
        if (line.startsWith("A7_SUITE ") && line.length <= 12 * 1024) latestCameraRuns["SUITE"] = line
        if (line.startsWith("A7_EXPERIMENT ") && line.length <= 24 * 1024) {
            // Keep just the latest checkpoint of each comparison. A single
            // later run must not evict the other arms from a rotated export.
            val mode = line.substringAfter("\"mode\":\"","").substringBefore('"')
            if (mode in setOf("COLD","PREPARED","METADATA","OBSERVE","INDEXED","PRODUCTION"))
                latestCameraRuns[mode] = line
        }
        if ("Starting timing load for content=" in line) replayStart = line.take(1024)
        if (("GrandVisorTiming:" in line && "heapUsedMiB=" !in line) ||
            ("PitwallPlayback:" in line && "event=sample" !in line && "event=scene" !in line) ||
            ("GrandVisorSingleDecoder:" in line && ("F1_COMPOSITION_" in line || "ARCHIVE_VOD_FAILED" in line)) ||
            ("PitwallReceiver:" in line && ("VIDEO_DECODER_INIT" in line || "VIDEO_FORMAT" in line || "SCENE_RENDERING_CONFIRMED" in line)) ||
            "GRAPHICS_OWNER_EVENT" in line || "CAST_SENDER_MODE" in line || "CAST_LOCAL_PREVIEW_BLANKED" in line ||
            "PREVIOUS_PROCESS_EXIT" in line
        ) {
            if (milestones.size == 96) milestones.removeFirst()
            milestones.addLast(line.take(1024))
        }
    }

    fun context(): List<String> = (listOfNotNull(replayStart) + latestCameraRuns.values + milestones).distinct()

    fun clear() {
        nativeQueues.clear()
        for(i in 0..2)queueTotals.set(i,0)
        bursts.clear()
        milestones.clear()
        replayStart = null
        latestCameraRuns.clear()
        repeatedFrameworkRateHints = 0
        latestFrameworkRateHint = null
    }
}
