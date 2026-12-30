package app.grandvisor

/** A window survives only with its own authorized offer. Its source index
 * can change when another slot is retired or the visual order changes. */
internal class CameraLaneRebase private constructor(
    val retained: Set<Int>, val removed: Set<Int>, val added: Set<Int>,
    val changed: Set<Int>, val reordered: Set<Int>,
) {
    class Lane(val id: Int, val offer: PlayInfo, val height: Int)

    companion object {
        fun between(before: List<Lane>, after: List<Lane>): CameraLaneRebase? {
            val previous = before.associateBy { it.id }
            val requested = after.associateBy { it.id }
            if (previous.size != before.size || requested.size != after.size ||
                before.distinctBy { it.offer.profileLabel }.size != before.size ||
                after.distinctBy { it.offer.profileLabel }.size != after.size) return null
            val retained = linkedSetOf<Int>()
            val changed = linkedSetOf<Int>()
            val reordered = linkedSetOf<Int>()
            for ((index, lane) in after.withIndex()) {
                val prior = previous[lane.id] ?: continue
                if (prior.offer !== lane.offer || prior.height != lane.height) changed += lane.id
                else {
                    retained += lane.id
                    if (before.getOrNull(index)?.id != lane.id) reordered += lane.id
                }
            }
            return CameraLaneRebase(retained, previous.keys - requested.keys, requested.keys - previous.keys,
                changed, reordered)
        }
    }
}

/** Picker operations are relative to the source visible when it was
 * unpicked. Never remove a replacement just because it has the same name. */
internal class CameraPickerRebase {
    private class Removal(val id: Int, val offer: PlayInfo)
    private val targets = mutableMapOf<Channel, Removal>()

    fun unpick(tile: Tile) { targets[tile.channel] = Removal(tile.id, tile.feed.sourceStream) }
    fun restore(channel: Channel) { targets.remove(channel) }

    fun reconcile(sheet: FeedPicker, current: List<Tile>): Boolean {
        val byChannel = current.filter { it.contentId == sheet.contentId }.associateBy { it.channel.channelId }
        val retired = mutableListOf<Channel>()
        for (channel in sheet.removing) {
            val target = targets[channel] ?: continue
            val visible = byChannel[channel.channelId]
            if (visible == null) retired += channel
            else if (visible.id != target.id || visible.feed.sourceStream !== target.offer || visible.channel != channel)
                return false
        }
        // An intervening publication may have satisfied some or all edits.
        // Keep the remaining operations in the order the user selected.
        if (retired.isNotEmpty()) sheet.removing.removeAll(retired.toSet())
        sheet.selected.removeAll { it.channelId in byChannel }
        return true
    }
}
