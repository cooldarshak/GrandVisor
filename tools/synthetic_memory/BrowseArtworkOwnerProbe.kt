package app.grandvisor

fun main() {
    var checks = 0
    fun verify(condition: Boolean) { check(condition); checks++ }
    for (base in listOf(Int.MIN_VALUE, -1, 0, 1, 500, Int.MAX_VALUE)) {
        verify(carouselArtworkPages(base, 0).isEmpty())
        verify(carouselArtworkPages(base, 1).toList() == listOf(0))
        verify(carouselPrefetchIndices(base, 1) == listOf(0))
    }
    for (count in 2..20) {
        for (base in -100..100) {
            verify(carouselArtworkPages(base, count).toList() == listOf(base, base + 1))
            verify(carouselPrefetchIndices(base, count).size == minOf(3, count))
        }
    }
    verify(carouselArtworkPages(Int.MAX_VALUE, 2).toList() == listOf(Int.MAX_VALUE))
    println("BROWSE_ARTWORK_OWNER_PASS checks=$checks")
}
