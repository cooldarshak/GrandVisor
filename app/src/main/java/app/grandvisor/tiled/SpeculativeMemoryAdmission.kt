package app.grandvisor.tiled

/** Process-wide reservation for overlapping speculative archive groups. A reservation
 * is a forecast, not resident bytes. Never reject or throttle foreground media. */
internal class SpeculativeMemoryAdmission {
    private var reserved = 0L
    private var peak = 0L
    private var foreground = 0L
    private var peakForeground = 0L
    /** Mandatory media is not rejected by a forecast. Its outstanding charge
     * consumes speculative headroom, including concurrent local/Cast groups. */
    fun beginForeground(charge: Long): AutoCloseable = beginGroup(charge)

    @Synchronized fun beginGroup(charge: Long): Group {
        require(charge >= 0)
        foreground = Math.addExact(foreground, charge)
        peakForeground = maxOf(peakForeground, foreground)
        return Group(charge)
    }

    // The ordinary and progressive producers are alternatives for this
    // exact group. The latter forecast already includes its input and
    // output. Keep max(ordinary, progressive) until one owner releases.
    inner class Group internal constructor(private val base:Long):AutoCloseable {
        private var active = true
        private var stream = 0L
        private var extra = 0L

        fun claim(charge:Long,limit:Long):AutoCloseable? = synchronized(this@SpeculativeMemoryAdmission) {
            if (!active || stream!=0L || charge<=0L) return null
            val delta=(charge-base).coerceAtLeast(0L)
            if (limit<foreground || reserved>limit-foreground || delta>limit-foreground-reserved) return null
            stream=charge
            extra=delta
            reserved+=delta
            peak=maxOf(peak,reserved)
            val done=java.util.concurrent.atomic.AtomicBoolean()
            AutoCloseable {
                synchronized(this@SpeculativeMemoryAdmission) {
                    if (done.compareAndSet(false,true)) {
                        reserved-=extra
                        extra=0L
                        stream=0L
                    }
                }
            }
        }

        override fun close() {
            synchronized(this@SpeculativeMemoryAdmission) {
                if (!active) return
                active=false
                foreground-=base
                // A retained result can outlive the foreground operation.
                reserved+=stream-extra
                extra=stream
                peak=maxOf(peak,reserved)
            }
        }
    }
    data class BudgetSnapshot(val optional:Long,val optionalPeak:Long,val mandatory:Long,val mandatoryPeak:Long) {
        /** Forecast headroom only, never actual resident memory or a mandatory cap. */
        fun optionalRemaining(limit:Long):Long =
            if(limit<mandatory||optional>limit-mandatory)0L else limit-mandatory-optional
    }
    @Synchronized fun budgetSnapshot()=BudgetSnapshot(reserved,peak,foreground,peakForeground)
    @Synchronized fun foregroundSnapshot() = foreground to peakForeground
    @Synchronized fun tryReserve(charge: Long, limit: Long): AutoCloseable? {
        if (charge <= 0 || limit < foreground || reserved > limit - foreground ||
            charge > limit - foreground - reserved) return null
        reserved += charge
        peak = maxOf(peak, reserved)
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable {
            if (released.compareAndSet(false, true)) synchronized(this) {
                check(reserved >= charge)
                reserved -= charge
            }
        }
    }
    @Synchronized fun snapshot() = reserved to peak
    companion object {
        val process = SpeculativeMemoryAdmission()
        /** Bounded source group forecast when real observed sizes are unavailable. */
        fun sourceForecast(feeds: Int, perFeedLimit: Int): Long {
            require(feeds > 0 && perFeedLimit > 0)
            return Math.multiplyExact(feeds.toLong(), perFeedLimit.toLong())
        }
        fun charge(input: Long, output: Long): Long? =
            if (input in 1..Int.MAX_VALUE.toLong() && output in 1..Int.MAX_VALUE.toLong())
                input + 2L * output + 8L * 1024 * 1024 else null
        fun limit(h: NativeStitchingDeviceBudget.Headroom): Long =
            if (h.lowMemory || h.threshold < 0 || h.available <= h.threshold) 0L
            else minOf((h.available - h.threshold) / 8, h.jvmHeadroom / 2).coerceAtLeast(0L)
    }
}
