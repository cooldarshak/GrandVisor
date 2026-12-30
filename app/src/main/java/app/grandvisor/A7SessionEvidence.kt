package app.grandvisor

/** Cumulative samples cover gaps between edits as well as the edit itself.
 * Segment by output/player ownership, intentional seek and counter reset.
 * Sampling can disprove continuity. It cannot certify gap-free output. */
internal class A7SessionEvidence {
    data class Sample(val now: Long, val clock: Long, val video: Any, val audio: Any,
                      val counters: Any?, val drops: Int, val breaks: Long, val under: Long,
                      val audioErrors: Long, val videoEvents: Long, val audioEvents: Long,
                      val decoders: Int, val buffering: Boolean, val playing: Boolean,
                      val audible: Boolean, val editing: Boolean,
                      val videoPtsUs: Long? = null, val sink: ProgrammeSinkTrace.Clock? = null,
                      val output: CameraOutput? = null, val submittedOnly: Boolean = false,
                      val intent: Long? = null)

    private var missingVideo = 0
    private var missingSink = 0
    private var submittedSamples = 0
    private var clockMissing = 0
    private var clockFaults = 0
    private var maxSampleGap = 0L
    private var firstBreakMs: Long? = null

    private var last: Sample? = null
    internal val lastSample: Sample? get() = last
    private var started = 0L
    private var logged = 0L
    private var samples = 0
    private var unknown = 0
    private var interruptions = 0
    private var missingAudio = 0
    private var buffering = 0
    private var mismatch = 0
    private var drops = 0
    private var breaks = 0L
    private var under = 0L
    private var errors = 0L
    private var videoEvents = 0L
    private var audioEvents = 0L
    private var outsideDrops = 0
    private var outsideUnder = 0L
    private var outsideBreaks = 0L
    // Keep individual sample qualification strict. A single drop or
    // unobserved counter does not disarm all subsequent comparisons.
    var interruptionsObserved = 0L
        private set
    var faults = 0L
        private set

    fun observe(row: Sample, emit: (String) -> Unit) {
        var old = last
        if (old != null && (row.output != old.output || row.video !== old.video || row.audio !== old.audio || row.clock != old.clock ||
                row.now < old.now || row.under < old.under || row.breaks < old.breaks ||
                row.videoEvents < old.videoEvents || row.audioEvents < old.audioEvents || row.audioErrors < old.audioErrors)) {
            finish("NEW_EPOCH", emit)
            old = null
        }
        if (row.submittedOnly) submittedSamples++
        if (old == null) {
            started = row.now
            logged = row.now
        }
        val comparable = old != null && row.counters != null && old.counters === row.counters &&
            old.drops >= 0 && row.drops >= old.drops
        val d = if (comparable && old != null) row.drops - old.drops else 0
        val b = row.breaks - (old?.breaks ?: row.breaks)
        val u = row.under - (old?.under ?: row.under)
        val e = row.audioErrors - (old?.audioErrors ?: row.audioErrors)
        val v = row.videoEvents - (old?.videoEvents ?: row.videoEvents)
        val a = row.audioEvents - (old?.audioEvents ?: row.audioEvents)
        val gap = old != null && (!comparable || row.now - old.now > 1_500)
        if (old != null && row.output != null) {
            maxSampleGap = maxOf(maxSampleGap, row.now-old.now)
            val p = old.videoPtsUs
            val q = row.videoPtsUs
            val a0 = old.sink
            val a1 = row.sink
            if (p == null || q == null || a0 == null || a1 == null || gap) {
                if (p == null || q == null) missingVideo++
                if (a0 == null || a1 == null) missingSink++
                clockMissing++
                faults++
            } else if (q <= p || a1.owner != a0.owner || a1.positionUs <= a0.positionUs ||
                a1.bytes < a0.bytes || a1.resets != a0.resets) {
                clockFaults++
                interruptionsObserved++
                faults++
            }
        }
        if (b > 0 && firstBreakMs == null) firstBreakMs = row.now-started
        samples++
        if (gap || row.counters == null) unknown++
        if (row.buffering) buffering++
        if (row.decoders != 1) mismatch++
        if (!row.playing) interruptions++
        if (!row.audible) missingAudio++
        under += u
        breaks += b
        drops += d
        errors += e
        audioEvents += a
        videoEvents += v
        if (old?.editing == false && !row.editing) {
            outsideDrops += d
            outsideUnder += u
            outsideBreaks += b
        }
        val issue = gap || row.counters == null || d > 0 || b + u + e + v + a > 0L ||
            !row.audible || !row.playing || row.buffering || row.decoders != 1
        if (issue) faults++
        if (b+u+e+v+a>0L || !row.audible || !row.playing || row.buffering || row.decoders != 1)
            interruptionsObserved++
        last = row
        if (samples == 1 || row.now-logged >= 10_000 || issue && row.now-logged >= 1_000) {
            emit(report("SAMPLE",row))
            logged = row.now
        }
    }

    private fun report(reason: String, row: Sample) =
        "A7_SESSION reason=$reason epoch=${row.clock} durationMs=${row.now-started} samples=$samples unknown=$unknown " +
            "drops=$drops outputBreaks=$breaks underruns=$under audioErrors=$errors videoEvents=$videoEvents audioEvents=$audioEvents " +
            "betweenDrops=$outsideDrops betweenUnderruns=$outsideUnder betweenBreaks=$outsideBreaks " +
            "missingVideo=$missingVideo missingSink=$missingSink submittedOnly=$submittedSamples " +
            "clockMissing=$clockMissing clockFaults=$clockFaults maxSampleGapMs=$maxSampleGap firstBreakMs=${firstBreakMs ?: -1} " +
            "route=${row.output?.route} secure=${row.output?.protected} live=${row.output?.live} " +
            "bufferingSamples=$buffering decoderMismatchSamples=$mismatch notPlayingSamples=$interruptions inaudibleSamples=$missingAudio" +
            (row.intent?.let { " intent=$it" } ?: "")

    fun finish(reason: String, emit: (String) -> Unit) {
        val row = last ?: return
        emit(report(reason,row))
        last = null
        faults++
        missingVideo = 0
        missingSink = 0
        submittedSamples = 0
        clockMissing = 0
        clockFaults = 0
        maxSampleGap = 0
        firstBreakMs = null
        samples = 0
        unknown = 0
        interruptions = 0
        buffering = 0
        missingAudio = 0
        mismatch = 0
        drops = 0
        breaks = 0
        under = 0
        errors = 0
        videoEvents = 0
        audioEvents = 0
        outsideDrops = 0
        outsideUnder = 0
        outsideBreaks = 0
    }
}
