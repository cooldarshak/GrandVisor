package app.grandvisor

/**
 * One canonical dependency list for the three separately retained tower
 * display lists. A change in only one region must not re-record the others.
 */
internal data class TowerRegionVisualKeys(
    val base: Base,
    val sectors: Sector,
    val tyre: TyreRegion,
) {
    /** The first four groups replay in original painter order on the same
     * HWUI target: backdrop, identity, telemetry and lap/gap. No extra bitmap. */
    // Typed keys avoid temporary lists, vararg arrays and boxing every
    // primitive in every timing row on each telemetry tick.
    private data class Backdrop(val retired:Boolean,val selected:Boolean,val density:Float)
    private data class Identity(val name:String,val position:String,val change:Int?,val color:Int?,
        val density:Float,val fontScale:Float)
    private data class Telemetry(val gear:String,val speed:String,val density:Float,val fontScale:Float)
    private data class Times(val last:String,val best:String,val interval:String,val leader:String,
        val lastPace:Pace?,val bestPace:Pace?,val pit:Boolean,val density:Float,val fontScale:Float)

    fun commandGroups(): Array<Any> = with(base) { arrayOf(
        Backdrop(retired, selected, density),
        Identity(name, position, positionChange, teamColor, density, fontScale),
        Telemetry(gear, speed, density, fontScale),
        Times(lastLap, bestLap, interval, leader, lastPace, bestPace, inPit, density, fontScale),
        sectors, tyre,
    ) }

    /** The retained row can skip reconstructing keys when its immutable text
     * snapshot is still current and the non-text painter inputs match. */
    fun matchesStyle(
        driver: DriverInfo?, state: CardState, currentTyre: Tyre?, highlight: Boolean,
        density: Float, fontScale: Float,
    ): Boolean = base.teamColor == driver?.color && base.retired == state.retired &&
        base.inPit == state.inPit && base.selected == highlight &&
        base.lastPace == state.lastLap?.pace && base.bestPace == state.bestLap?.pace &&
        base.density == density && base.fontScale == fontScale &&
        tyre.compound == currentTyre?.compound && tyre.laps == currentTyre?.laps

    internal data class Base(
        val name: String, val position: String, val positionChange: Int?,
        val retired: Boolean, val inPit: Boolean, val selected: Boolean,
        val teamColor: Int?, val gear: String, val speed: String,
        val lastLap: String, val bestLap: String, val interval: String,
        val leader: String, val lastPace: Pace?, val bestPace: Pace?,
        val density: Float, val fontScale: Float,
    )
    internal data class Sector(
        val cells: List<SectorCell?>, val density: Float, val fontScale: Float,
    )
    internal data class TyreRegion(
        val compound: String?, val laps: Int?, val density: Float, val fontScale: Float,
    )
}

internal fun towerRegionVisualKeys(
    driver: DriverInfo?, state: CardState, prepared: TowerRowText,
    tyre: Tyre?, highlight: Boolean, density: Float, fontScale: Float,
): TowerRegionVisualKeys = TowerRegionVisualKeys(
    base = TowerRegionVisualKeys.Base(
        name = prepared.name, position = prepared.position,
        positionChange = prepared.positionChange,
        retired = state.retired, inPit = state.inPit, selected = highlight,
        teamColor = driver?.color, gear = prepared.gearText, speed = prepared.speed,
        lastLap = prepared.lastLap, bestLap = prepared.bestLap,
        interval = prepared.interval, leader = prepared.leader,
        lastPace = state.lastLap?.pace, bestPace = state.bestLap?.pace,
        density = density, fontScale = fontScale,
    ),
    sectors = TowerRegionVisualKeys.Sector(
        // Previous-lap text is used elsewhere, never painted by this row.
        // A previousTime-only update must not re-record visible mini-sectors.
        visibleTowerSectors(prepared.sectors),
        density, fontScale,
    ),
    tyre = TowerRegionVisualKeys.TyreRegion(
        tyre?.compound, tyre?.laps, density, fontScale,
    ),
)


// The worker publishes immutable lists. Speed-only updates can retain those
// cells directly. Copy only when hiding previous-lap text from the draw key.
internal fun visibleTowerSectors(sectors: List<SectorCell?>): List<SectorCell?> {
    if (sectors.none { !it?.previousTime.isNullOrEmpty() }) return sectors
    return sectors.map { cell ->
        if (cell == null || cell.previousTime.isEmpty()) cell else cell.copy(previousTime = "")
    }
}
