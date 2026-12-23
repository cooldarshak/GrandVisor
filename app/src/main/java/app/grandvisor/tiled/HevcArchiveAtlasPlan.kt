package app.grandvisor.tiled

import kotlin.math.abs
import kotlin.math.ln

/** A rectangular encoded atlas. Extra cells duplicate the last source and are never displayed. */
internal data class HevcArchiveAtlasPlan(val columns: Int, val rows: Int) {
    companion object {
        // Two 1080p rows can each carry eight coded padding lines.
        const val MAX_CODED_WIDTH = 4096
        const val MAX_CODED_HEIGHT = 2176

        /** A partial CTB belongs only at the final grid edge. Geometry
         * declarations alone cannot prove actual coded cell placement. */
        fun chooseUniform(feeds:Int,width:Int,height:Int,ctb:Int,maxWidth:Int,maxHeight:Int):HevcArchiveAtlasPlan? {
            if(ctb<=0||width<=0||height<=0)return null
            return choose(feeds,width,height,
                if(width%ctb==0)maxWidth else minOf(maxWidth,width),
                if(height%ctb==0)maxHeight else minOf(maxHeight,height))
        }

        /** Use actual padded SPS dimensions. Replay exactly the session's
         * uniform packing under each narrower limit before reducing quality. */
        fun televisionWidth(feeds:Int, width:Int, height:Int, ctb:Int, maxWidth:Int,
                            supported:(Int,Int)->Boolean):Int? {
            if (feeds !in 2..8 || width !in 1..maxWidth || height !in 1..MAX_CODED_HEIGHT) return null
            var limit=maxWidth
            while (limit>=width) {
                val plan=chooseUniform(feeds,width,height,ctb,limit,MAX_CODED_HEIGHT) ?: return null
                val coded=plan.columns*width
                if (supported(coded,plan.rows*height)) return limit
                limit=coded-width
            }
            return null
        }

        /** Grow from a single camera only when the exact source size and tile
         * grid fit the composed decoder's supported output envelope. */
        fun expandedReservation(width: Int, height: Int, ctb: Int, sourceCells: Int,
                                maxWidth: Int, supported: (Int, Int) -> Boolean): Int? {
            if (sourceCells <= 0) return null
            for (capacity in listOf(8, 4)) {
                val plan = chooseUniform(capacity, width, height, ctb, maxWidth, MAX_CODED_HEIGHT) ?: continue
                val codedCells = plan.columns * plan.rows
                if (codedCells > 256 / sourceCells) continue
                if (supported(plan.columns * width, plan.rows * height)) return capacity
            }
            return null
        }

        /** Isolated candidate only: return a strictly smaller uniform atlas, or null
         * to retain the existing route. The caller must independently admit exact
         * source partitions and the actual selected codec/rate/protection. The
         * callback is mandatory; this geometry search is not HEVC legality proof. */
        fun smallerCandidate(feeds: Int, width: Int, height: Int, maxWidth: Int, maxHeight: Int,
                             eligible: (HevcArchiveAtlasPlan, Int, Int) -> Boolean): HevcArchiveAtlasPlan? {
            // The current uniform domain is at most 24 sources. Unsupported or
            // unproven workloads stay on the existing route.
            if (feeds !in 1..24 || width <= 0 || height <= 0 || maxWidth <= 0 || maxHeight <= 0) return null
            val baseline = choose(feeds, width, height, maxWidth, maxHeight) ?: return null
            val baselineCells = baseline.columns * baseline.rows
            if (baselineCells == feeds) return null
            val candidates = ArrayList<HevcArchiveAtlasPlan>()
            for (columns in 1..minOf(feeds, maxWidth / width)) {
                val minRows = (feeds + columns - 1) / columns
                val maxRows = minOf(feeds, maxHeight / height, (baselineCells - 1) / columns)
                for (rows in minRows..maxRows) candidates.add(HevcArchiveAtlasPlan(columns, rows))
            }
            // Products passed to eligible are bounded by the caller's Int
            // envelope. Equal-area alternatives are never adopted over baseline.
            candidates.sortWith(compareBy<HevcArchiveAtlasPlan> { it.columns * it.rows }
                .thenBy { if (it.columns == 1 || it.rows == 1) 1 else 0 }
                .thenBy { abs(ln((width.toDouble() * it.columns / (height.toDouble() * it.rows)) / (16.0 / 9.0))) }
                .thenBy { it.columns })
            return candidates.firstOrNull { eligible(it, width * it.columns, height * it.rows) }
        }

        fun choose(feeds: Int, width: Int, height: Int, maxWidth: Int, maxHeight: Int): HevcArchiveAtlasPlan? {
            require(feeds > 0 && width > 0 && height > 0 && maxWidth > 0 && maxHeight > 0)
            if (width.toLong() * feeds <= maxWidth && height <= maxHeight) return HevcArchiveAtlasPlan(feeds, 1)
            return (1..feeds).mapNotNull { columns ->
                val rows = (feeds + columns - 1) / columns
                if (width.toLong() * columns > maxWidth || height.toLong() * rows > maxHeight) null
                else HevcArchiveAtlasPlan(columns, rows)
            }.minWithOrNull(compareBy<HevcArchiveAtlasPlan> { if (it.columns == 1 || it.rows == 1) 1 else 0 }
                .thenBy { it.columns * it.rows - feeds }
                .thenBy { abs(ln((width.toDouble() * it.columns / (height.toDouble() * it.rows)) / (16.0 / 9.0))) })
        }
    }
}
