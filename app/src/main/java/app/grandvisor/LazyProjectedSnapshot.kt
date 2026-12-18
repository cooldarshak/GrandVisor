package app.grandvisor

/** One snapshot and projection per retained generation, evaluated on demand. */
internal fun <T, R> lazyProjectedSnapshot(items: List<T>, project: (T) -> R): Lazy<List<R>> =
    lazy { items.map(project) }
