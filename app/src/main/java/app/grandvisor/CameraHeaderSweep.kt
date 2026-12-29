package app.grandvisor

import java.lang.ref.WeakReference

/** Playback-looper bookkeeping only. A launch is not coverage. The playlist,
 * variant and init must still be present together after publication. */
internal class CameraHeaderSweep {
    class Ticket internal constructor(val driver: String, internal val retry: Boolean)
    private var owner: WeakReference<Any>? = null
    private var content = Long.MIN_VALUE
    private var network = Long.MIN_VALUE
    private var permission = Long.MIN_VALUE
    private var next = 0L
    private var turnAfter: String? = null
    private val pending = mutableMapOf<String,Ticket>()
    private val settled = mutableSetOf<String>()
    private val misses = linkedMapOf<String,Long>()
    private var retries = 0

    // A reopened race can have the same content and network but a new set
    // of signed offers. Never carry the old cursor or cooldown into it.
    fun bind(id:Long, generation:Long, authorization:Long, session:Any): Boolean {
        if (owner?.get() === session && content == id && network == generation && permission == authorization)
            return false
        reset()
        owner = WeakReference(session)
        content = id
        network = generation
        permission = authorization
        return true
    }

    fun reset() {
        owner = null
        turnAfter = null
        next = 0L
        clearPass()
    }

    private fun clearPass() {
        pending.clear()
        settled.clear()
        misses.clear()
        retries = 0
    }

    fun due(now: Long) = now >= next
    fun defer(now: Long, duration: Long) { next = maxOf(next,now+duration) }

    // The limit counts unique drivers. A small separate retry allowance
    // covers an interrupted or partial publication after all first attempts.
    fun next(now: Long, roster: List<String>, tv:Boolean, limit:Int,
             priority: List<String> = emptyList(), fullRoster:Boolean = false):List<Ticket> {
        if (!due(now) || limit <= 0) return emptyList()
        if (roster.isEmpty()) { defer(now,1_000L); return emptyList() }
        val slots = minOf(limit, if (tv) 1 else 2) - pending.size
        if (slots <= 0) return emptyList()
        val free = (if (tv && !fullRoster) 5 else 22) - pending.size - settled.size - misses.size
        val start = (roster.indexOf(turnAfter) + 1) % roster.size
        val batch = ArrayList<Ticket>(slots)
        if (free > 0) {
            val ordered = priority.filter { it in roster }.distinct() + roster.drop(start) + roster.take(start)
            for (driver in ordered) {
                if (driver in pending || driver in settled || driver in misses) continue
                val ticket = Ticket(driver,false)
                pending[driver] = ticket
                turnAfter = driver
                batch.add(ticket)
                if (batch.size == minOf(slots,free)) break
            }
        }
        if (batch.isEmpty() && pending.isEmpty()) {
            val left = (if (tv) 1 else 4) - retries
            if (left > 0) {
                val available = misses.filterKeys { it in roster }
                for ((driver,at) in available) {
                    if (now < at) continue
                    val ticket = Ticket(driver,true)
                    pending[driver] = ticket
                    misses.remove(driver)
                    batch.add(ticket)
                    if (batch.size == minOf(slots,left)) break
                }
                if (batch.isEmpty() && available.isNotEmpty()) {
                    defer(now,400L)
                    return emptyList()
                }
            }
            if (batch.isEmpty()) {
                clearPass()
                defer(now,if (fullRoster) 10_000L else 45_000L)
                return emptyList()
            }
        }
        defer(now,400L)
        return batch
    }

    /** Worker admission refused. No read took place, so refund the slot. */
    fun release(ticket: Ticket) {
        if (!pending.remove(ticket.driver,ticket)) return
        if (ticket.retry) misses[ticket.driver] = 0L
    }

    fun finish(ticket: Ticket, retryable: Boolean, now: Long) {
        if (!pending.remove(ticket.driver,ticket)) return
        if (ticket.retry) retries++
        if (retryable && !ticket.retry) misses[ticket.driver] = now + 2_500L
        else settled.add(ticket.driver)
    }

    fun cancel(now: Long) {
        pending.values.toList().forEach { finish(it,true,now) }
    }
}
