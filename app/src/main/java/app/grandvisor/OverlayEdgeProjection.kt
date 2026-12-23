package app.grandvisor

/**
 * Retained, allocation-bounded map-edge projection/sort. Reuses primitive
 * arrays rather than building Pair/Offset records and sorted lists at 60 Hz.
 * Stable insertion sort preserves the original sortedBy(progress) tie order,
 * which matters for overlapping driver labels and 44dp focus targets.
 */
internal class OverlayEdgeProjection(private val nativeRequested: Boolean = false) {
    private var geometryOwner: TrackGeometry? = null
    private var nativeGeometry: NativeCircuitProjection? = null
    private fun projection(geometry: TrackGeometry): NativeCircuitProjection? {
        if (!nativeRequested) return null
        if (geometryOwner !== geometry) {
            geometryOwner = geometry
            nativeGeometry = NativeCircuitProjection(geometry)
        }
        return nativeGeometry
    }
    private var drivers = arrayOfNulls<Car>(24)
    private var order = IntArray(24)
    private var coordinates = LongArray(24)
    private var positions = FloatArray(24)
    private var projectedGeometry: TrackGeometry? = null
    var size: Int = 0
        private set

    fun update(cars: List<Car>, geometry: TrackGeometry): Int {
        updateForDraw(cars, geometry)
        if (drivers.size < size) drivers = arrayOfNulls(order.size)
        for (i in 0 until size) drivers[i] = cars[order[i]]
        for (i in size until drivers.size) drivers[i] = null
        return size
    }

    private fun coordinate(car: OverlayMotionCar): Long =
        (car.x.toRawBits().toLong() shl 32) or (car.y.toRawBits().toLong() and 0xffffffffL)

    // A paused seek, a live correction or a Cast packet can change the same
    // mutable list at the same media time. Only exact ordered coordinates
    // on the same circuit authorize reusing the sorted fractions.
    internal fun matches(cars: List<OverlayMotionCar>, geometry: TrackGeometry): Boolean =
        projectedGeometry === geometry && size == cars.size &&
            cars.indices.all { coordinates[it] == coordinate(cars[it]) }

    /** Cache geometry only. Never retain the sampler's mutable draw cars.
     * Read numbers and lap states from the current list using [drawIndex]. */
    fun updateForDraw(cars: List<OverlayMotionCar>, geometry: TrackGeometry): Int {
        if (matches(cars, geometry)) return size
        projectedGeometry = null
        if (order.size < cars.size) {
            val capacity = maxOf(order.size * 2, cars.size)
            order = IntArray(capacity)
            coordinates = LongArray(capacity)
            positions = FloatArray(capacity)
        }
        val native = projection(geometry)
        if (native?.project(cars) == true) {
            for (i in cars.indices) {
                coordinates[i] = coordinate(cars[i])
                order[i] = native.order[i]
                positions[i] = native.fractions[order[i]]
            }
        } else {
            for (i in cars.indices) {
                val car = cars[i]
                coordinates[i] = coordinate(car)
                val fraction = geometry.progress(car.x, car.y)
                var insertion = i
                while (insertion > 0 && fraction < positions[insertion - 1]) {
                    order[insertion] = order[insertion - 1]
                    positions[insertion] = positions[insertion - 1]
                    insertion--
                }
                order[insertion] = i
                positions[insertion] = fraction
            }
        }
        size = cars.size
        projectedGeometry = geometry
        return size
    }

    fun drawIndex(i: Int): Int = order[i]
    fun car(i: Int): Car = requireNotNull(drivers[i])
    fun fraction(i: Int): Float = positions[i]
}
