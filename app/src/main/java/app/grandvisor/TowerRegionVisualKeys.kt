package app.grandvisor

/** Keep the offscreen row surface while isolating rapidly changing gear and
 * speed commands inside it. The capture and full-redraw paths keep their
 * existing painter contracts. */
internal fun retainTowerFieldCommands(
    television: Boolean, rowOffscreen: Boolean, bakedOwned: Boolean, fullRedraw: Boolean,
): Boolean = (television || rowOffscreen) && !bakedOwned && !fullRedraw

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

    /** Preserve the other five command identities on gear/speed ticks.
     * Never mutate a previously published array or retain a mutable text view. */
    fun telemetryChange(fields: Array<Any>, text: TowerRowText): Array<Any> =
        fields.copyOf().also { it[2] = Telemetry(text.gearText, text.speed, base.density, base.fontScale) }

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
    /** Compare the painted fields directly on the published immutable cells.
     * Previous lap text belongs to other views. Copying it out of each key
     * allocated a list and new cells every time a speed-only update rebuilt a row. */
    internal class Sector(
        val cells: List<SectorCell?>, val density: Float, val fontScale: Float,
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Sector || density.toBits() != other.density.toBits() ||
                fontScale.toBits() != other.fontScale.toBits() || cells.size != other.cells.size) return false
            if (cells === other.cells) return true
            for (index in cells.indices) {
                val cell = cells[index]
                val candidate = other.cells[index]
                if (cell === candidate) continue
                if (cell == null || candidate == null || cell.time != candidate.time ||
                    cell.pace != candidate.pace || cell.segments != candidate.segments) return false
            }
            return true
        }

        override fun hashCode(): Int {
            var cellHash = 1
            for (cell in cells) {
                val visible = if (cell == null) 0 else
                    31 * (31 * cell.time.hashCode() + cell.pace.hashCode()) + cell.segments.hashCode()
                cellHash = 31 * cellHash + visible
            }
            return 31 * (31 * cellHash + density.hashCode()) + fontScale.hashCode()
        }
    }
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
    sectors = TowerRegionVisualKeys.Sector(prepared.sectors, density, fontScale),
    tyre = TowerRegionVisualKeys.TyreRegion(
        tyre?.compound, tyre?.laps, density, fontScale,
    ),
)

/** One visible driver slot. Draw invalidation reads the latest immutable
 * text without recomposing focus, gestures or accessibility for telemetry. */
internal class TowerRowCommands(private val split: Boolean) {
    private var previousText: TowerRowText? = null
    private var previous: TowerRegionVisualKeys? = null
    private lateinit var fields: Array<Any>

    fun keys(driver: DriverInfo?, state: CardState, text: TowerRowText, tyre: Tyre?,
             highlight: Boolean, density: Float, fontScale: Float): Array<Any> {
        val last = previousText
        val keys = previous
        if (last != null && keys != null && keys.matchesStyle(driver, state, tyre, highlight, density, fontScale)) {
            if (last === text) return fields
            if (split && text.name == last.name && text.position == last.position &&
                text.positionChange == last.positionChange && text.lastLap == last.lastLap &&
                text.bestLap == last.bestLap && text.interval == last.interval && text.leader == last.leader &&
                text.sectors == last.sectors) {
                if (text.gearText != last.gearText || text.speed != last.speed)
                    fields = keys.telemetryChange(fields, text)
                previousText = text
                return fields
            }
        }
        val next = towerRegionVisualKeys(driver, state, text, tyre, highlight, density, fontScale)
        fields = if (split) next.commandGroups() else arrayOf(next.base, next.sectors, next.tyre)
        previousText = text
        previous = next
        return fields
    }
}
