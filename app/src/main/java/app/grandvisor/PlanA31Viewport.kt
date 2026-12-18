package app.grandvisor

import app.grandvisor.scene.VideoWindow
import org.json.JSONArray
import org.json.JSONObject

/** Geometry for an independently synchronized recording. No media or channel identifiers. */
internal object PlanA31Viewport {
    fun capture(endpoint: PlanA31PlaybackEndpoint, width: Float, height: Float,
                windows: List<VideoWindow>, prior: Map<Int,Int?>, revision: Long?,
                elapsedNs: Long): JSONObject? {
        if (width <= 0 || height <= 0 || !width.isFinite() || !height.isFinite() ||
            elapsedNs <= 0 || endpoint.displayId == null || endpoint.videoDecoders != 1 ||
            windows.size !in 1..8 || windows.distinctBy { it.id }.size != windows.size ||
            windows.distinctBy { it.source }.size != windows.size) return null
        when (endpoint.output) {
            "DIRECT_TEXTURE_VIEW", "DIRECT_SURFACE_VIEW" ->
                if (windows.size != 1 || revision != null || windows.single().source != 0) return null
            "COMPOSED_TEXTURE_VIEW", "COMPOSED_SURFACE_VIEW" ->
                if (revision == null || revision <= 0) return null
            else -> return null
        }
        val rows = JSONArray()
        for (w in windows) {
            if (w.source < 0 || !w.x.isFinite() || !w.y.isFinite() || !w.z.isFinite() ||
                !w.width.isFinite() || !w.height.isFinite() || w.width <= 0 || w.height <= 0 ||
                w.x >= width || w.y >= height || w.x+w.width <= 0 || w.y+w.height <= 0) return null
            rows.put(JSONObject().put("tile",w.id).put("source",w.source)
                .put("priorTile",prior[w.id] ?: JSONObject.NULL)
                .put("xywh",JSONArray(listOf(w.x,w.y,w.width,w.height))).put("z",w.z))
        }
        return JSONObject().put("scope","OUTPUT_GEOMETRY_ONLY").put("elapsedNs",elapsedNs)
            .put("width",width).put("height",height).put("windows",rows)
            .put("sourceRevision",revision ?: JSONObject.NULL).put("owner",endpoint.id)
            .put("path",endpoint.output).put("display",endpoint.displayId)
            .put("surfaceGeneration",endpoint.surfaceGeneration ?: JSONObject.NULL)
    }
}
