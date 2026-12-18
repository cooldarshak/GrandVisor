package app.grandvisor

internal sealed interface PlanJWorkloadIdentity {
    fun diagnostic(): String
}

/** Receiver has no local video/decoder fields; keep its distinct typed route. */
internal data object PlanJReceiverWorkload : PlanJWorkloadIdentity {
    override fun diagnostic() = "route=pitwall_receiver"
}

/** Immutable scene inputs; diagnostic formatting happens only when this value changes. */
internal data class PlanJWorkload(
    val feeds: Int, val visibleTiles: Int, val requestedFeeds: Int,
    val decoder: DecoderMode, val requestedDecoder: DecoderMode, val requestedQuality: VideoQuality,
    val softwareDrm: Boolean, val layout: LayoutMode, val map: MapMode, val speed: Float,
    val playing: Boolean, val chrome: Boolean, val towerRequested: Boolean,
    val mapOpacity: Float, val towerOpacity: Float, val mapGeometry: PlanJRect, val towerGeometry: PlanJRect,
    val rustRequested: Boolean, val legacy: OverlayRendererMode, val audio: String,
    val captions: Boolean, val epoch: Long,
) : PlanJWorkloadIdentity {
    override fun diagnostic(): String =
        "feeds=$feeds visibleTiles=$visibleTiles requestedFeeds=$requestedFeeds decoder=$decoder requestedDecoder=$requestedDecoder " +
        "requestedQuality=$requestedQuality softwareDrm=$softwareDrm layout=$layout map=$map speed=$speed playing=$playing " +
        "chrome=$chrome towerRequested=$towerRequested mapOpacity=$mapOpacity towerOpacity=$towerOpacity " +
        "mapGeometry=${mapGeometry.x},${mapGeometry.y},${mapGeometry.w},${mapGeometry.h} " +
        "towerGeometry=${towerGeometry.x},${towerGeometry.y},${towerGeometry.w},${towerGeometry.h} " +
        "rustRequested=$rustRequested legacy=$legacy audio=$audio captions=$captions epoch=$epoch"
}
