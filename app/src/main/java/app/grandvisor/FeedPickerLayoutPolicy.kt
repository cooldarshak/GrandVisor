package app.grandvisor

/** The feed selector keeps a centered two-column grid even on a wide TV panel. */
internal object FeedPickerLayoutPolicy {
    const val GAP_DP = 8f
    const val SIDE_PADDING_DP = 12f

    fun panelWidthDp(fontScale: Float): Float = 216f + (scale(fontScale) - 1f) * 100f

    fun columns(panelWidthDp: Float): Int =
        if (usableWidth(panelWidthDp) >= 2 * 48f + GAP_DP) 2 else 1

    fun cardSizeDp(panelWidthDp: Float, fontScale: Float): Float {
        val columns = columns(panelWidthDp)
        val maxSize = (usableWidth(panelWidthDp) - GAP_DP * (columns - 1)) / columns
        return minOf(68f + (scale(fontScale) - 1f) * 36f, maxSize)
    }

    private fun usableWidth(width: Float): Float =
        if (width.isFinite()) (width - 2 * SIDE_PADDING_DP).coerceAtLeast(0f) else 0f

    private fun scale(fontScale: Float): Float =
        if (fontScale.isFinite()) fontScale.coerceIn(1f, 2f) else 1f
}
