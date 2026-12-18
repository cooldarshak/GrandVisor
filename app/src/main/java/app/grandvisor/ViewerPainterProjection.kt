package app.grandvisor

import app.grandvisor.scene.VideoWindow

/** The submitted window, rather than a requested tile, is the evidence for
 * both camera identity and painter order while an atlas is installed. */
internal class ViewerPainterProjection(windows: List<VideoWindow>?, sourceLabels: List<String>?) {
    private val matches = HashMap<Pair<Int, String?>, Pair<VideoWindow, Int>>()

    init {
        windows?.forEachIndexed { index, window ->
            val label = sourceLabels?.getOrNull(window.source)
            matches.putIfAbsent(window.id to label, window to index)
        }
    }

    fun window(id: Int, label: String): VideoWindow? = matches[id to label]?.first

    fun index(id: Int, label: String): Int? = matches[id to label]?.second
}
