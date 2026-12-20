package com.aidexx.reader

/** Width budget matches the shared header's fixed 48dp controls and row spacing. */
internal object HeaderLayoutPolicy {
    fun useSingleRow(
        availableWidthDp: Float,
        fontScale: Float,
        showHome: Boolean,
        hasSensor: Boolean
    ): Boolean {
        val actionWidth = if (hasSensor) 3 * 48 + 2 * 4 else 48
        val homeWidth = if (showHome) 48 + 4 else 0
        val titleWidth = (if (showHome) 120f else 156f) * fontScale.coerceAtLeast(1f)
        return availableWidthDp >= actionWidth + homeWidth + 8 + titleWidth
    }
}
