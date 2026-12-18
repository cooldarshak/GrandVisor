package app.grandvisor

import androidx.media3.exoplayer.upstream.Allocation
import androidx.media3.exoplayer.upstream.DefaultAllocator
import java.util.Locale
import java.util.WeakHashMap

// The pinned real DefaultAllocator, not a modeled pool. Counts live blocks and
// reuse; does not measure Android GC, PSS, player scheduler or device pressure.
private const val BLOCK = 65536
private const val MIB = 1048576
private const val BLOCKS_PER_MIB = MIB / BLOCK

private fun exactSemantics() {
    val a = DefaultAllocator(true, BLOCK)
    a.setTargetBufferSize(16 * MIB)
    val live = List(128) { a.allocate().also { it.data[it.offset] = 42 } }
    val free = List(128) { a.allocate() }
    free.forEach { a.release(it) }
    check(a.totalBytesAllocated == 8 * MIB && a.unusedBytesAllocated == 8 * MIB)
    check(trimFreeBlocks(a, 2 * MIB) == 6L * MIB)
    check(a.totalBytesAllocated == 8 * MIB && a.unusedBytesAllocated == 2 * MIB)
    check(live.all { it.data[it.offset] == 42.toByte() })
    live.forEach { a.release(it) }
    // SampleDataQueue.reset() invokes allocator.trim(); the previous target
    // is not restored by the trim helper. This is a retention-side effect.
    check(a.unusedBytesAllocated == 10 * MIB)
    a.trim()
    check(a.unusedBytesAllocated == 10 * MIB)
    val active = List(16 * BLOCKS_PER_MIB) { a.allocate() }
    active.forEach { a.release(it) }
    a.trim()
    check(a.unusedBytesAllocated == 10 * MIB)
    // A subsequent LoadControl track-selection target update can restore it.
    a.setTargetBufferSize(16 * MIB)
    val next = List(16 * BLOCKS_PER_MIB) { a.allocate() }
    next.forEach { a.release(it) }
    a.trim()
    check(a.unusedBytesAllocated == 16 * MIB)
    a.reset()
    check(a.totalBytesAllocated == 0 && a.unusedBytesAllocated == 0)
    println("allocator semantics: free-only, active bytes intact, persistent retention target, subsequent target restore and terminal reset PASS")
}

private fun scenario(feeds: Int, enabled: Boolean, resetTrim: Boolean) {
    val a = DefaultAllocator(true, BLOCK)
    a.setTargetBufferSize(feeds * 16 * MIB)
    val policy = SteadyArchiveFreeTrimPolicy()
    val active = ArrayList<Allocation>()
    val seen = WeakHashMap<Allocation, Boolean>()
    var newly = 0L
    var reused = 0L
    var trimmed = 0L
    var trimEvents = 0
    var peak = 0L
    var total = 0L
    for (s in 0..120) {
        val target = when {
            s < 10 -> feeds * 16
            s < 30 -> feeds * 4
            s < 38 -> feeds * 16
            s < 80 -> feeds * 5
            s < 90 -> feeds * 16
            else -> feeds * 5
        } * BLOCKS_PER_MIB
        while (active.size > target) {
            val block = active.removeAt(active.lastIndex)
            check(block.data[block.offset] == 42.toByte())
            a.release(block)
        }
        while (active.size < target) {
            val block = a.allocate()
            if (seen.put(block, true) == null) newly++ else reused++
            block.data[block.offset] = 42
            active.add(block)
        }
        // Optional queue reset/trim at start of a new large load cycle.
        // This calls the same allocator API but isn't a real SampleQueue.
        if (resetTrim && s in setOf(30, 80, 90)) {
            val before = a.unusedBytesAllocated
            a.trim()
            trimmed += before - a.unusedBytesAllocated
        }
        if (enabled && policy.observe(s * 1000L, s !in 30..37 && s !in 80..89,
                a.unusedBytesAllocated)) {
            trimmed += trimFreeBlocks(a, 2 * MIB)
            trimEvents++
        }
        check(a.totalBytesAllocated == target * BLOCK)
        val retained = a.totalBytesAllocated.toLong() + a.unusedBytesAllocated
        peak = maxOf(peak, retained)
        total += retained
    }
    val finalFree = a.unusedBytesAllocated / MIB
    check(active.all { it.data[it.offset] == 42.toByte() })
    check(newly * BLOCK - trimmed == a.totalBytesAllocated.toLong() + a.unusedBytesAllocated)
    println(String.format(Locale.US,
        "allocator feeds=%d trim=%s queueTrim=%s peakMiB=%.2f meanMiB=%.2f finalFreeMiB=%d newlyAllocatedMiB=%.2f reusedBlocks=%d trimmedMiB=%.2f trimEvents=%d",
        feeds, enabled, resetTrim, peak.toDouble()/MIB, total.toDouble()/121/MIB,
        finalFree, newly.toDouble()*BLOCK/MIB, reused, trimmed.toDouble()/MIB, trimEvents))
    active.forEach { a.release(it) }
    active.clear()
    a.reset()
    check(a.totalBytesAllocated == 0 && a.unusedBytesAllocated == 0)
}

fun main() {
    exactSemantics()
    for (n in listOf(4,8)) for (queueTrim in listOf(false,true))
        for (enabled in listOf(false,true)) scenario(n,enabled,queueTrim)
}
