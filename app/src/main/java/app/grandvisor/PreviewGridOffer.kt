package app.grandvisor

import app.grandvisor.scene.InstalledAtlasDescriptor
import app.grandvisor.scene.VideoSourceRect
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/** No URL, JSON, credentials, arbitrary keys or provider strings survive this inspection. */
internal class PreviewGridOffer private constructor(
    val verdict: Verdict, val mapped: Mapping?, val details: String, private val feedCount: Int = 0,
) {
    enum class Verdict { UNVERIFIED, NO_SIGNAL, SIGNAL_ONLY, MAPPED_OFFER }

    fun unavailableMessage(senderOnly: Boolean): String {
        val scope = if (senderOnly) "Sender only. " else ""
        val checked = when (feedCount) {
            0 -> ""
            1 -> "Checked 1 feed. "
            else -> "Checked $feedCount feeds. "
        }
        return scope + checked + when (verdict) {
            Verdict.NO_SIGNAL -> "No shared grid found."
            Verdict.SIGNAL_ONLY -> "No verified driver map for a shared grid."
            else -> "Couldn’t verify the current F1 offer."
        }
    }
    class Mapping(val channel: Int, val width: Int, val height: Int, val regions: Map<Int, VideoSourceRect>) {
        /** Match VideoScene.quads exactly for an installed uniform atlas. Never
         * flatten an incomplete mixed map or infer a slot from the channel order. */
        fun crops(atlas: InstalledAtlasDescriptor): List<VideoSourceRect>? {
            val slot = atlas.sourceLabels.indices.singleOrNull { atlas.sourceLabels[it] == "channel-$channel" }
                ?: return null
            val source = if (atlas.sourceRects.isNotEmpty()) {
                if (atlas.sourceRects.size != atlas.encodedSlots) return null
                atlas.sourceRects[slot]
            } else {
                if (atlas.columns !in 1..atlas.encodedSlots ||
                    atlas.sourceDisplayWidth !in 1..atlas.sourceCodedWidth ||
                    atlas.sourceDisplayHeight !in 1..atlas.sourceCodedHeight) return null
                val x = (slot % atlas.columns).toLong() * atlas.sourceCodedWidth
                val y = (slot / atlas.columns).toLong() * atlas.sourceCodedHeight
                if (x >= atlas.displayWidth || y >= atlas.displayHeight) return null
                VideoSourceRect(x.toInt(), y.toInt(), atlas.sourceDisplayWidth, atlas.sourceDisplayHeight)
            }
            return crops(source, atlas.displayWidth, atlas.displayHeight)
        }

        /** Coordinates refer to the offered display plane, never to the padded HEVC tile. */
        fun crops(source: VideoSourceRect, atlasWidth: Int, atlasHeight: Int): List<VideoSourceRect>? {
            if (source.width != width || source.height != height || source.x < 0 || source.y < 0 ||
                source.x.toLong() + width > atlasWidth || source.y.toLong() + height > atlasHeight) return null
            return regions.values.map { it.copy(x = source.x + it.x, y = source.y + it.y) }
        }
    }

    companion object {
        val UNKNOWN = PreviewGridOffer(Verdict.UNVERIFIED, null, "scope=NO_SHARED_OFFER")
        private val kinds = setOf("type","kind","role","purpose","layout","format","streamtype","contenttype")
        private val links = setOf("url","manifesturl","hlsurl","dashurl","uri")
        private fun signal(label: String): String? = when {
            "mosaic" in label || "multicam" in label || "contactsheet" in label -> "MOSAIC"
            "grid" in label -> "GRID"
            "sprite" in label || "thumbnail" in label || "storyboard" in label -> "STILL"
            "preview" in label -> "PREVIEW"
            "tile" in label || "region" in label || "crop" in label -> "REGION"
            else -> null
        }

        /** A successful shared PLAY may have other objects next to tme.feeds. Count signals
         * there, but only a resolved feed can become an input. Never follow a nested link. */
        fun inspect(root: JSONObject, streams: Map<Int, PlayInfo>): PreviewGridOffer {
            if (streams.size !in 1..64) return UNKNOWN
            val feeds = root.optJSONObject("tme")?.optJSONArray("feeds") ?: return UNKNOWN
            if (feeds.length() != streams.size) return UNKNOWN
            val signals = linkedSetOf<String>()
            var remaining = 4096
            var limited = false
            var settings = 0
            var metadata = 0
            var tme = 0
            var extraLinks = 0
            var tileSize = false
            fun visit(node: Any?, area: String, depth: Int) {
                if (depth > 7 || remaining-- <= 0) { limited = true; return }
                when (node) {
                    is JSONArray -> {
                        if (node.length() > 64) limited = true
                        for (i in 0 until minOf(node.length(), 64)) {
                            if (remaining <= 0) { limited = true; break }
                            visit(node.opt(i), area, depth + 1)
                        }
                    }
                    is JSONObject -> {
                        val it = node.keys()
                        var count = 0
                        while (it.hasNext()) {
                            if (++count > 96 || --remaining < 0) { limited = true; break }
                            val key = it.next()
                            if (key.length > 64) { limited = true; continue }
                            val normalized = key.lowercase(Locale.ROOT).replace("_","").replace("-","")
                            if (normalized.contains("token") || normalized.contains("cookie") ||
                                normalized.contains("license") || normalized.contains("password") ||
                                normalized.contains("authorization") || normalized in setOf("laurl","drm","headers")) continue
                            val child = node.opt(key)
                            val location = when (normalized) {
                                "settings" -> "SETTINGS"
                                "tme" -> "TME"
                                "feeds" -> "FEED"
                                "metadata" -> "META"
                                else -> area
                            }
                            when (location) {
                                "SETTINGS" -> settings++
                                "META" -> metadata++
                                "TME" -> tme++
                            }
                            // tme.advanced.tile_size describes a coded tile, not which
                            // driver occupies each region. Still inspect nested fields.
                            if (location == "TME" && normalized == "tilesize") tileSize = true
                            else signal(normalized)?.let { tag -> signals.add("$location.$tag") }
                            if (normalized in links && location != "FEED" && child is String) extraLinks++
                            if (normalized in kinds && child is String && child.length <= 48 &&
                                child.all { c -> c.isLetterOrDigit() || c in "_- " }) {
                                signal(child.lowercase(Locale.ROOT).replace("_","").replace("-",""))
                                    ?.let { tag -> signals.add("$location.$tag") }
                            }
                            if (child is JSONObject || child is JSONArray) visit(child, location, depth + 1)
                        }
                    }
                }
            }
            visit(root, "ROOT", 0)
            val ids = mutableSetOf<Int>()
            val valid = mutableListOf<Mapping>()
            for (i in 0 until feeds.length()) {
                val feed = feeds.optJSONObject(i) ?: return UNKNOWN
                val meta = feed.optJSONObject("metadata") ?: return UNKNOWN
                val id = meta.optInt("channel_id", -1)
                val stream = streams[id] ?: return UNKNOWN
                if (id <= 0 || !ids.add(id)) return UNKNOWN
                // Explicit pixel maps are a diagnostic capability, not a presumed F1 contract.
                // A URL in settings, a channel name, or a set of independent onboards is insufficient.
                val grids = listOfNotNull(meta.optJSONObject("previewGrid"), meta.optJSONObject("preview_grid"),
                    meta.optJSONObject("mosaic"), feed.optJSONObject("previewGrid"))
                if (grids.size != 1 || stream.profileLabel != "channel-$id" ||
                    stream.url.length > 8192 || feed.opt("url") != stream.url ||
                    ManifestProtocol.fromUrl(stream.url) == ManifestProtocol.UNKNOWN) continue
                val uri = runCatching { URI(stream.url) }.getOrNull() ?: continue
                if (uri.scheme != "https" || uri.host.isNullOrEmpty() || uri.rawUserInfo != null ||
                    uri.rawFragment != null) continue
                mapping(grids.single(), id, streams.keys)?.let(valid::add)
            }
            val mapped = valid.singleOrNull()?.takeUnless { limited }
            val verdict = when {
                limited -> Verdict.UNVERIFIED
                mapped != null -> Verdict.MAPPED_OFFER
                signals.isNotEmpty() -> Verdict.SIGNAL_ONLY
                else -> Verdict.NO_SIGNAL
            }
            return PreviewGridOffer(verdict, mapped, "scope=PLAY feeds=${feeds.length()} tmeKeys=$tme " +
                "settingsKeys=$settings metadataKeys=$metadata otherLinkFields=$extraLinks bounded=$limited " +
                "hints=${signals.sorted().joinToString(",").ifEmpty { "NONE" }} mappings=${valid.size} " +
                "regions=${mapped?.regions?.size ?: 0} tileSize=$tileSize", streams.size)
        }

        private fun mapping(node: JSONObject, source: Int, channels: Set<Int>): Mapping? {
            // Unknown fields could redefine ownership, scale or protection. Treat them as
            // discovery hints until the provider's schema is known, never as usable crops.
            if (node.length() != 5 || node.opt("synchronized") != true ||
                node.opt("coordinateSystem") != "DISPLAY_PIXELS_TOP_LEFT") return null
            val width = node.opt("width") as? Int ?: return null
            val height = node.opt("height") as? Int ?: return null
            if (width !in 2..8192 || height !in 2..8192) return null
            val cells = node.optJSONArray("regions") ?: return null
            if (cells.length() !in 2..32) return null
            val bounds = linkedMapOf<Int, VideoSourceRect>()
            for (i in 0 until cells.length()) {
                val cell = cells.optJSONObject(i) ?: return null
                if (cell.length() != 5) return null
                val channel = cell.opt("channel_id") as? Int ?: return null
                if (channel == source || channel !in channels || channel in bounds) return null
                val x = cell.opt("x") as? Int ?: return null
                val y = cell.opt("y") as? Int ?: return null
                val w = cell.opt("width") as? Int ?: return null
                val h = cell.opt("height") as? Int ?: return null
                if (x < 0 || y < 0 || w !in 2..width || h !in 2..height || x > width-w || y > height-h ||
                    bounds.values.any { x < it.x+it.width && x+w > it.x && y < it.y+it.height && y+h > it.y }) return null
                bounds[channel] = VideoSourceRect(x,y,w,h)
            }
            return Mapping(source, width, height, bounds)
        }
    }
}
