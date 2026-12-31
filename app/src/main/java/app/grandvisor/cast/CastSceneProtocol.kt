package app.grandvisor.cast

import app.grandvisor.scene.VideoScene
import app.grandvisor.scene.VideoWindow
import app.grandvisor.scene.VideoSourceRect
import org.json.JSONArray
import org.json.JSONObject

internal object CastSceneProtocol {
    const val NAMESPACE = "urn:x-cast:app.pitwall.scene"

    /** Indices that need the negotiated onboard floor. An empty set uses
     * the legacy load contract. Null means this scene cannot be installed. */
    fun googleArchiveOnboards(scene: VideoScene, onboards: Set<Int>): Set<Int>? {
        val mixed = linkedSetOf<Int>()
        for (index in 0 until scene.sources) {
            val height = scene.sourceRects.getOrNull(index)?.height ?: scene.sourceDisplayHeight
            if (height >= 720) continue
            if (height < 540 || index !in onboards) return null
            mixed.add(index)
        }
        return mixed.takeIf { it.size < scene.sources }
    }
    /** The renderer samples these crops in encoded source order. This is
     * scene evidence only. Source SPS evidence stays with the producer. */
    fun sourceCrops(scene: VideoScene): JSONArray = JSONArray().apply {
        repeat(scene.sources) { index ->
            val crop = scene.sourceRects.getOrNull(index)
            put(JSONArray().put(crop?.width ?: scene.sourceDisplayWidth)
                .put(crop?.height ?: scene.sourceDisplayHeight))
        }
    }

    fun encode(scene: VideoScene): JSONObject {
        scene.quads() // Validate coordinates and source boundaries before sending.
        return JSONObject().put("version", 1).put("width", scene.width).put("height", scene.height)
            .put("atlasWidth", scene.atlasWidth).put("atlasHeight", scene.atlasHeight)
            .put("sources", scene.sources).put("atlasColumns", scene.atlasColumns)
            .put("sourceCodedWidth", scene.sourceCodedWidth).put("sourceCodedHeight", scene.sourceCodedHeight)
            .put("sourceDisplayWidth", scene.sourceDisplayWidth).put("sourceDisplayHeight", scene.sourceDisplayHeight)
            .put("sourceRects", JSONArray().apply { scene.sourceRects.forEach { rect ->
                put(JSONObject().put("x", rect.x).put("y", rect.y).put("width", rect.width).put("height", rect.height))
            } })
            .put("windows", JSONArray().apply { scene.windows.forEach { w ->
                put(JSONObject().put("id", w.id).put("source", w.source).put("x", w.x).put("y", w.y)
                    .put("width", w.width).put("height", w.height).put("z", w.z))
            } })
    }

    /** Treat LAN messages as untrusted; fail before allocating a player/GL scene. */
    fun decode(json: JSONObject): VideoScene {
        require(json.getInt("version") == 1) { "Unsupported GrandVisor layout version" }
        fun dimension(key: String) = json.getInt(key).also { require(it in 1..32768) { "Invalid $key" } }
        fun coordinate(obj: JSONObject, key: String): Float = obj.getDouble(key).toFloat().also {
            require(it.isFinite() && kotlin.math.abs(it) <= 100_000f) { "Invalid $key" }
        }
        val sources = json.getInt("sources").also { require(it in 1..24) }
        val windows = json.getJSONArray("windows")
        require(windows.length() in 1..24)
        val scene = VideoScene(coordinate(json, "width"), coordinate(json, "height"),
            dimension("atlasWidth"), dimension("atlasHeight"), sources,
            List(windows.length()) { i -> windows.getJSONObject(i).let { w ->
                VideoWindow(w.getInt("id"), w.getInt("source"), coordinate(w, "x"), coordinate(w, "y"),
                    coordinate(w, "width"), coordinate(w, "height"), coordinate(w, "z"))
            } }, json.getInt("atlasColumns"), dimension("sourceCodedWidth"), dimension("sourceCodedHeight"),
            dimension("sourceDisplayWidth"), dimension("sourceDisplayHeight"),
            json.optJSONArray("sourceRects")?.let { array ->
                require(array.length() == 0 || array.length() == sources) { "Invalid source crop count" }
                List(array.length()) { i ->
                    array.getJSONObject(i).let { obj -> VideoSourceRect(obj.getInt("x"), obj.getInt("y"),
                        obj.getInt("width"), obj.getInt("height")) }
                }
            }.orEmpty())
        require(scene.atlasWidth.toLong() * scene.atlasHeight <= 35_651_584L) { "Atlas exceeds supported picture size" }
        require(scene.atlasColumns in 1..sources)
        if (scene.sourceRects.isEmpty()) {
            require(scene.atlasWidth.toLong() in ((scene.atlasColumns - 1L) * scene.sourceCodedWidth + scene.sourceDisplayWidth)..(scene.atlasColumns.toLong() * scene.sourceCodedWidth)) { "Atlas columns do not match the stream" }
            val rows = (sources + scene.atlasColumns - 1) / scene.atlasColumns
            require(scene.atlasHeight.toLong() in ((rows - 1L) * scene.sourceCodedHeight + scene.sourceDisplayHeight)..(rows.toLong() * scene.sourceCodedHeight)) { "Atlas rows do not match the stream" }
        }
        scene.quads()
        return scene
    }

}

/** Reject partial or mislabelled fragment evidence rather than mixing
 * generations. Only older fragments without an SPS map need geometry. */
internal fun castPublishedSourceSizes(
    labels: List<String>,
    fragment: Map<String, Pair<Int, Int>>,
    legacyGeometry: () -> Map<String, Pair<Int, Int>>,
): Map<String, Pair<Int, Int>> {
    if (labels.isEmpty() || labels.distinct().size != labels.size) return emptyMap()
    val sizes = fragment.ifEmpty(legacyGeometry)
    if (sizes.size != labels.size) return emptyMap()
    return labels.associateWith { label ->
        sizes[label]?.takeIf { (w, h) -> w > 0 && h > 0 } ?: return emptyMap()
    }
}

/** Layout-only edits can expose a subset of an installed archive without
 * changing any compressed lane or its programme audio. */
internal class GoogleArchiveProjection(val load: String, val content: Long, val programme: String,
                                       scene: VideoScene, sources: List<Any>, val required: Set<Int>) {
    private val owners = sources.map { java.lang.ref.WeakReference(it) }
    val windowIds = scene.windows.associate { it.source to it.id }

    init {
        require(load.isNotBlank() && scene.windows.size == scene.sources && windowIds.size == scene.sources &&
            owners.size == scene.sources && required.isNotEmpty() && required.all { it in windowIds })
    }

    fun permits(currentLoad: String, currentContent: Long, currentProgramme: String,
                lanes: Map<Int,Any>): Boolean =
        currentLoad == load && currentContent == content && currentProgramme == programme &&
            lanes.keys.containsAll(required) && lanes.all { (lane,owner) -> owns(lane,owner) }

    fun owns(lane: Int, offer: Any): Boolean = owners.getOrNull(lane)?.get() === offer
}
