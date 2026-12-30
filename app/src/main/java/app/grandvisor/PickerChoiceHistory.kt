package app.grandvisor

/** Picker-looper state. Keep the first surviving edit, including a removal
 * made to free a slot. A deselected driver cannot backdate a later choice. */
internal class PickerChoiceHistory<T:Any> {
    private val additions=mutableMapOf<T,Long>()
    private val removals=mutableMapOf<T,Long>()

    fun record(added:List<T>,removed:List<T>,now:Long) {
        additions.keys.removeAll { it !in added }
        removals.keys.removeAll { it !in removed }
        for (item in added) additions.putIfAbsent(item,now)
        for (item in removed) removals.putIfAbsent(item,now)
    }

    fun first(added:List<T>,removed:List<T>):Long? {
        var earliest=Long.MAX_VALUE
        for (item in added) earliest=minOf(earliest,additions[item] ?: Long.MAX_VALUE)
        for (item in removed) earliest=minOf(earliest,removals[item] ?: Long.MAX_VALUE)
        return earliest.takeIf { it!=Long.MAX_VALUE }
    }
}
