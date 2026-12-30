package app.grandvisor

/**
 * Independent ABI v1 reference for CameraShadow's ordered, immutable events.
 * One instance per serial worker. No player, transport or publication authority.
 * Word -1 denotes status. Keep the first disagreement through terminal output.
 */
internal class CameraReplay {
    val row = LongArray(48)
    data class Difference(val op: Long, val word: Int, val expected: Long, val actual: Long)
    var first: Difference? = null
        private set
    private var status = 0

    fun observe(event: LongArray) {
        if (event[0] == 1L) {
            if (row[5] != 6L) row.fill(0)
            first = null
        }
        status = reduce(event)
    }

    fun compare(op: Long, result: Int, actual: LongArray): Difference? {
        if (first != null) return null
        val mismatch = when {
            result != status -> Difference(op, -1, status.toLong(), result.toLong())
            else -> row.indices.firstOrNull { row[it] != actual[it] }?.let {
                Difference(op, it, row[it], actual[it])
            }
        }
        first = mismatch
        return mismatch
    }

    private fun plus(a: Long, nonnegative: Long) =
        if (a > Long.MAX_VALUE - nonnegative) Long.MAX_VALUE else a + nonnegative

    private fun reduce(e: LongArray): Int {
        val s = row
        val now = e[4]
        val phase = s[5]
        if (e[1] <= 0 || e[2] < 0 || e[3] <= 0 || now <= 0) return 1
        if (e[0] == 1L) {
            if (e[5] !in 1L..e[6] || e[6] > e[7] || e[7] > now ||
                e[8] !in 1L..3L || e[9] !in 0L..1023L || e[10] !in 0L..3L) return 1
            if (e[1] <= s[0]) return 2
            s.fill(0)
            e.copyInto(s, 0, 1, 4)
            s[3] = e[5]
            s[4] = plus(e[5], 700_000_000)
            s[5] = 1
            e.copyInto(s, 31, 6, 8)
            e.copyInto(s, 12, 8, 10)
            e.copyInto(s, 46, 10, 12)
            for (i in intArrayOf(7,8,9,14,16,17,18,23,25,29,30,45)) s[i] = -1
            return 0
        }
        if ((0..2).any { s[it] != e[it+1] } || now < s[32] || phase == 6L) return 2
        val current = e[5] == s[14] && e[6] == s[6]
        when (e[0]) {
            2L -> {
                s[27] = e[5]
                e.copyInto(s, 16, 6, 9)
            }
            3L -> return if (phase >= 5) 3 else forecast(e)
            4L -> {
                if (phase !in 2L..4L) return 3
                if (!current) return 2
                if (e[7] !in 0L..9L || e[8] !in 1L..3L || e[9] < 0) return 1
                val lane = 33 + e[7].toInt()
                if (s[lane] != 0L) return 3
                s[lane] = e[8]
                s[15] = plus(s[15], e[9])
            }
            5L -> {
                if (phase !in 2L..3L) return 3
                if (!current) return 2
                if (e[7] !in 1L..2L) return 1
                if (e[7] == 2L && (phase != 3L || (0..9).any {
                    (s[13] shr it) and 1L != 0L && s[33+it] == 0L
                })) return 3
                s[5] = 2 + e[7]
            }
            6L -> {
                e.copyInto(s, 20, 5, 8)
                s[11] = when {
                    (if (e[6] > 0) e[6] else now) >= s[4] -> -1
                    phase == 5L && e[5] >= s[32] && e[6] in (e[5]..now) && e[6] != e[5] &&
                        e[7] == s[13] && e[8] == 1L && e[9] == 1L && s[46] == 1L -> 1
                    else -> 0
                }
                s[5] = 6
            }
            7L -> {
                s[11] = if (now >= s[4]) -1 else -2
                s[5] = 6
            }
            8L -> {
                if (phase != 4L) return 3
                if (!current || e[7] < 0 || e[7] <= s[25] || e[8] != 1L) return 2
                s[30] = e[7]
                s[5] = 5
            }
            else -> return 3
        }
        return 0
    }

    private fun forecast(e: LongArray): Int {
        val s = row
        val speed = e[7]
        if (e[5] < 0 || e[6] < 0 || speed !in 1L..8000L || e[19] !in 0L..28L ||
            e[15] !in 0L..60000L || e[16] < 0 || e[17] !in 0L..1L ||
            e[12] !in -1L..120000L || e[13] !in 0L..120000L || e[14] !in 0L..120000L) return 1
        s[29] = s[6]
        s[23] = s[7]
        s[6] = plus(s[6], 1)
        if (e[5] != s[14]) {
            s[43] = s[15]
            s[15] = 0
            s.fill(0, 33, 43)
        }
        s[14] = e[5]
        s[24] = e[6]
        s[25] = e[8]
        s[26] = speed
        s[27] = e[9]
        s[28] = e[10]
        s[44] = e[17]
        s[19] = e[18]
        s[8] = maxOf(e[12], e[13]) + e[14] + e[15]
        val advance = s[8] * speed
        val consumed = (advance + 999) / 1000
        s[9] = maxOf(e[9], Long.MIN_VALUE + consumed) - consumed
        val fence = maxOf(e[8], plus(e[6], advance))
        var target = -1L
        for (i in 20 until 20 + e[19].toInt()) {
            if (e[i] > fence && (target < 0 || e[i] < target)) target = e[i]
        }
        s[7] = target
        var flags = 0L
        if (e[12] < 0 || s[16] < 0 || s[18] < 0 || e[9] < 0 || e[18] <= 0) flags += 1
        if (e[10] <= 0 || e[11] != 0L) flags += 2
        if (s[18] == 0L) flags += 4
        if (s[16] >= 3) flags += 8
        if (s[9] < e[16]) flags += 16
        if (s[17] != 1L || s[46] != 1L || e[8] < 0) flags += 128
        if (target < 0) {
            flags += 32
            s[45] = -1
        } else {
            val distance = target - e[6]
            val cost = if (distance > Long.MAX_VALUE / 1_000_000) Long.MAX_VALUE else distance * 1_000_000
            val due = plus(e[4], cost / speed)
            if (due >= s[4]) flags += 64
            s[45] = due - e[15] * 1_000_000
        }
        s[10] = flags
        s[5] = 2
        return 0
    }
}
