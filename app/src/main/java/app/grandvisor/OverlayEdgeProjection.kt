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
    private var drawDrivers = arrayOfNulls<OverlayMotionCar>(24)
    private var positions = FloatArray(24)
    var size: Int = 0
        private set

    fun update(cars: List<Car>, geometry: TrackGeometry): Int {
        if (drivers.size < cars.size) {
            val capacity = maxOf(drivers.size * 2, cars.size)
            drivers = drivers.copyOf(capacity)
            drawDrivers = drawDrivers.copyOf(capacity)
            positions = positions.copyOf(capacity)
        }
        size = 0
        val native = projection(geometry)
        if (native?.project(cars) == true) {
            size = cars.size
            for (i in 0 until size) {
                val id = native.order[i]
                drivers[i] = cars[id]
                positions[i] = native.fractions[id]
            }
            for (i in size until drivers.size) drivers[i] = null
            return size
        }
        for (car in cars) {
            val fraction = geometry.progress(car.x, car.y)
            var insertion = size
            while (insertion > 0 && fraction < positions[insertion - 1]) {
                drivers[insertion] = drivers[insertion - 1]
                positions[insertion] = positions[insertion - 1]
                insertion--
            }
            drivers[insertion] = car
            positions[insertion] = fraction
            size++
        }
        // Release references when a source shrinks/driver retires.
        for (i in size until drivers.size) drivers[i] = null
        return size
    }

    /** Synchronously sort the mutable 60Hz Canvas projection, without creating Car objects. */
    fun updateForDraw(cars: List<OverlayMotionCar>, geometry: TrackGeometry): Int {
        if (drawDrivers.size < cars.size) {
            val capacity = maxOf(drawDrivers.size * 2, cars.size)
            drawDrivers = drawDrivers.copyOf(capacity)
            drivers = drivers.copyOf(capacity)
            positions = positions.copyOf(capacity)
        }
        size = 0
        val native = projection(geometry)
        if (native?.project(cars) == true) {
            size = cars.size
            for (i in 0 until size) {
                val id = native.order[i]
                drawDrivers[i] = cars[id]
                positions[i] = native.fractions[id]
            }
            for (i in size until drawDrivers.size) drawDrivers[i] = null
            return size
        }
        for (car in cars) {
            val fraction = geometry.progress(car.x, car.y)
            var insertion = size
            while (insertion > 0 && fraction < positions[insertion - 1]) {
                drawDrivers[insertion] = drawDrivers[insertion - 1]
                positions[insertion] = positions[insertion - 1]
                insertion--
            }
            drawDrivers[insertion] = car
            positions[insertion] = fraction
            size++
        }
        for (i in size until drawDrivers.size) drawDrivers[i] = null
        return size
    }

    fun drawCar(i: Int): OverlayMotionCar = requireNotNull(drawDrivers[i])
    fun car(i: Int): Car = requireNotNull(drivers[i])
    fun fraction(i: Int): Float = positions[i]
}
