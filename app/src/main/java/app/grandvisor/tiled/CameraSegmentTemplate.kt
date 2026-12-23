package app.grandvisor.tiled

/**
 * The local archive data source addresses every segment by zero-based index.
 * Only fold contiguous runs after conversion to track ticks. A rounding step,
 * a shorter final group or a gap must retain its explicit presentation time.
 */
internal inline fun cameraSegmentTemplate(
    count: Int, scale: Long, offset: Long,
    startTicks: (Int) -> Long, durationTicks: (Int) -> Long,
): String = buildString {
    require(count > 0 && scale > 0)
    append("<SegmentTemplate timescale=\"$scale\" presentationTimeOffset=\"$offset\" startNumber=\"0\" ")
    append("initialization=\"init.mp4\" media=\"s-\$Number\$.m4s\"><SegmentTimeline>")
    var first = 0L
    var previous = 0L
    var duration = 0L
    var repeats = 0
    for (i in 0..count) {
        val start = if (i == count) 0L else Math.addExact(offset, startTicks(i))
        val length = if (i == count) 0L else durationTicks(i)
        if (i > 0 && i < count && duration == length && start == Math.addExact(previous, duration)) {
            repeats++
        } else {
            if (i > 0) {
                append("<S t=\"").append(first).append("\" d=\"").append(duration).append('"')
                if (repeats > 0) append(" r=\"").append(repeats).append('"')
                append("/>")
            }
            first = start
            duration = length
            repeats = 0
        }
        previous = start
    }
    append("</SegmentTimeline></SegmentTemplate>")
}
