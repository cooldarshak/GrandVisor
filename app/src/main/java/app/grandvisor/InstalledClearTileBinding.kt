package app.grandvisor

/** Immutable chrome identity for a picture in an installed clear atlas. */
internal data class InstalledClearTilePresentation(
    val id: Int, val sourceLabel: String, val channel: Channel,
    val pinned: Boolean, val main: Boolean,
)

/** A validated atlas source is installed for a particular tile identity.
 * Requested camera changes cannot relabel a picture already submitted by
 * that atlas, even if the requested label also exists in a different tile. */
internal class InstalledClearTileBinding private constructor(
    sourceLabels: List<String>,
    installed: List<Pair<Int, String>>,
    suppressedProgrammeOnly: Boolean,
) {
    constructor(sourceLabels: List<String>, installed: List<Pair<Int, String>>) :
        this(sourceLabels, installed, false)

    companion object {
        /** A suppressed camera remains physically encoded but has no visible tile.
         * The caller must first confirm the programme-only frame on the target owner. */
        fun suppressedReservedProgramme(sourceLabels: List<String>, programmeId: Int,
                                        programmeLabel: String): InstalledClearTileBinding =
            InstalledClearTileBinding(sourceLabels, listOf(programmeId to programmeLabel), true)
    }
    private data class Source(val label: String, val index: Int)
    private val byTile: Map<Int, Source>
    init {
        require(sourceLabels.isNotEmpty() && sourceLabels.distinct().size == sourceLabels.size)
        if (suppressedProgrammeOnly) {
            require(sourceLabels.size == 2 && installed.size == 1 && installed.single().second == sourceLabels[0])
        } else {
            require(installed.size == sourceLabels.size && installed.map { it.first }.distinct().size == installed.size &&
                installed.map { it.second }.toSet() == sourceLabels.toSet())
        }
        val indices = sourceLabels.withIndex().associate { it.value to it.index }
        byTile = installed.associate { (id, label) -> id to Source(label, indices.getValue(label)) }
    }
    fun source(id: Int, label: String): Int? = byTile[id]?.takeIf { it.label == label }?.index
    // HLS in an offer only calls for inspection. Keep a running rolling
    // atlas during a pure grow/shrink if every surviving tile still names
    // its installed camera. New cameras have no old picture to present.
    fun canHoldForResize(requested: List<Pair<Int, String>>): Boolean {
        if (requested.size !in 2..8 || requested.size == byTile.size ||
            requested.distinctBy { it.first }.size != requested.size ||
            requested.distinctBy { it.second }.size != requested.size) return false
        val retained = requested.count { (id, label) -> source(id, label) != null }
        return retained == minOf(requested.size, byTile.size)
    }

    fun matches(requested: Iterable<Pair<Int, String>>): Boolean = requested.all { (id,label) -> source(id,label) != null }
}

/** Tile focus or presentation order does not change the identity of an atlas source. */
internal fun archiveSeekMatchesSelection(selected: List<String>, sourceLabels: List<String>): Boolean =
    selected.size == sourceLabels.size && selected.toSet() == sourceLabels.toSet()
