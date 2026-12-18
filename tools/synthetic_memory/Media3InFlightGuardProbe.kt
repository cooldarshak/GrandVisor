package app.grandvisor
fun main() {
    var passed = 0
    fun policy(guard: Boolean = true, producerMs: Long = 500): ArchiveForwardBufferPolicy {
        val p = ArchiveForwardBufferPolicy(guard)
        val w = ArchiveForwardBufferPolicy.ProductionWindow()
        repeat(6) { w.record(producerMs, 6000, 1000L+it) }
        p.bindProduction(w); p.select(true, 1, 2)
        for (lane in 0..2) repeat(6) { n ->
            val id = (lane*10+n).toLong()
            p.startChild(id,lane,startedMs=500L+n)
            p.complete(id,500,6000,1000L+n)
        }
        check(p.target(2000,1.5f)!=null)
        return p
    }
    for (speed in listOf(1f,1.5f)) for (lane in 0..2) {
        val p=policy(); p.startChild(99,lane,startedMs=2000)
        check(p.target(2500,speed)!=null)
        check(p.target(2501,speed)==null)
        p.complete(99,501,6000,2501)
        check(p.target(2502,speed)==null)
        passed++
    }
    run { val p=policy(producerMs=2000); p.startChild(99,0,startedMs=2000); check(p.target(4000,1f)!=null); check(p.target(4001,1f)==null); passed++ }
    for (stamp in listOf(null,-1L,3000L)) { val p=policy(); p.startChild(99,0,startedMs=stamp); check(p.target(2000,1f)==null); passed++ }
    run { val p=policy(); p.startChild(99,4,startedMs=2000); check(p.target(12000,1.5f)!=null); passed++ }
    run { val p=policy(); p.startChild(99,0,startedMs=2000); p.cancel(99); check(p.target(12000,1.5f)!=null); passed++ }
    run { val p=policy(); p.startChild(99,0,startedMs=2000); p.startChild(99,1,startedMs=2001); check(p.target(2002,1f)==null); passed++ }
    run { val p=policy(); repeat(129) { p.startChild(1000L+it,0,startedMs=2000) }; check(p.target(2001,1f)==null); passed++ }
    run { val p=policy(false); p.startChild(99,0,startedMs=2000); check(p.target(12000,1.5f)!=null); passed++ }
    run { val p=policy(); p.startChild(99,0,startedMs=2000); p.reset(); p.complete(99,500,6000,2500); check(p.target(2500,1f)==null); passed++ }
    run { val p=policy(); p.startChild(99,1,1,startedMs=2000); check(p.target(2001,1f)==null); passed++ }
    run { val p=policy(); p.startChild(99,2,startedMs=2000); p.failure(99); check(p.target(2001,1f)==null); passed++ }
    // A lost pending identity cannot be repaired by unrelated clean samples.
    for (overflow in listOf(false, true)) {
        val p = policy()
        if (overflow) repeat(129) { p.startChild(1000L+it,0,startedMs=2000) }
        else { p.startChild(999,0,startedMs=2000); p.startChild(999,1,startedMs=2000) }
        fun fresh(first: Long) {
            for (lane in 0..2) repeat(8) { n ->
                val id = first + lane*10+n
                p.startChild(id,lane,startedMs=1500L+n)
                p.complete(id,500,6000,2000L+n,1024L)
            }
        }
        p.startChild(2000,0,1,startedMs=2000)
        p.startChild(2001,1,startedMs=2000)
        p.failure(2001)
        fresh(3000)
        check(p.target(2100,1.5f)==null)
        check(p.optionalTarget(2100,1.5f)==null)
        check(p.transferForecast(2100)==null)
        p.reset()
        fresh(4000)
        check(p.target(2100,1.5f)!=null)
        passed++
    }
    // A fresh last callback must not revive an otherwise expired rolling window.
    for (expiredLane in -1..2) {
        for (guard in listOf(false, true)) {
            val p = ArchiveForwardBufferPolicy(guard)
            val w = ArchiveForwardBufferPolicy.ProductionWindow()
            p.bindProduction(w); p.select(true, 1, 2)
            val now = 200_000L
            repeat(6) { n ->
                val stamp = if (expiredLane == -1 && n < 5) 1_000L+n else now-10+n
                w.record(500,6000,stamp)
            }
            for (lane in 0..2) repeat(6) { n ->
                val id = (lane*10+n).toLong()
                val stamp = if (expiredLane == lane && n < 5) 1_000L+n else now-10+n
                p.startChild(id,lane,startedMs=stamp-500)
                p.complete(id,500,6000,stamp)
            }
            // A1 requires all selected-lane and producer samples to be fresh
            // in both modes; the guard only controls in-flight overrun checks.
            check(p.target(now,1.5f)==null)
            check(p.optionalTarget(now,1.5f)==null)
            passed++
            // Requalification needs a fresh window, not a permanent disable.
            repeat(8) { n ->
                val stamp = now+1+n
                w.record(500,6000,stamp)
                for (lane in 0..2) {
                    val id = 1000L+lane*10+n
                    p.startChild(id,lane,startedMs=stamp-500)
                    p.complete(id,500,6000,stamp)
                }
            }
            check(p.target(now+10,1.5f)!=null)
            passed++
        }
    }
    println("PASS: $passed isolated in-flight service guard cases; default unchanged; actual scheduler and memory unmeasured")
}
