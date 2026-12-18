package app.grandvisor.scene

import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

/** Source geometry published after the host installs an atlas. Window layout is independent. */
internal class InstalledAtlasDescriptor(
    val owner: Any,
    labels: List<String>,
    val displayWidth: Int,
    val displayHeight: Int,
    val codedWidth: Int,
    val codedHeight: Int,
    val columns: Int,
    val sourceCodedWidth: Int,
    val sourceCodedHeight: Int,
    val sourceDisplayWidth: Int,
    val sourceDisplayHeight: Int,
    rects: List<VideoSourceRect>,
    val frameRate: Double,
    val codecFormatId: String? = null,
    reusedInputGeneration: Long? = null,
    val encodedSlots: Int = labels.size,
) {
    init { require(encodedSlots >= labels.size) }
    val generation: Long = reusedInputGeneration ?: nextGeneration.incrementAndGet()
    val sourceRevision: Long = nextSourceRevision.incrementAndGet()
    val sourceLabels: List<String> = Collections.unmodifiableList(ArrayList(labels))
    val sourceRects: List<VideoSourceRect> = Collections.unmodifiableList(ArrayList(rects))

    // One encoded slot is a real composed replay. Direct Media3 playback
    // has no installed atlas and cannot acquire this session authority.
    fun ownsReplay(host: Any, installedLabels: List<String>?): Boolean =
        owner === host && sourceLabels.isNotEmpty() && sourceLabels == installedLabels

    fun scene(width: Float, height: Float, windows: List<VideoWindow>): VideoScene =
        VideoScene(width, height, displayWidth, displayHeight, encodedSlots, windows,
            columns, sourceCodedWidth, sourceCodedHeight, sourceDisplayWidth, sourceDisplayHeight,
            sourceRects, frameRate, atlasGeneration = generation, codecFormatId = codecFormatId,
            sourceRevision = sourceRevision)

    private companion object {
        val nextGeneration = AtomicLong()
        val nextSourceRevision = AtomicLong()
    }
}
