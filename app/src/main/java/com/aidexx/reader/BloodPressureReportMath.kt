package com.aidexx.reader

import com.aidexx.reader.data.BloodPressureEntry

internal enum class BpCategory(val label: String, val argb: Long) {
    LOW("Low", 0xFF5BC5DF),
    NORMAL("Normal", 0xFF7CDE96),
    ELEVATED("Elevated", 0xFFFFD75E),
    STAGE_ONE("High · Stage 1", 0xFFFFAD65),
    STAGE_TWO("High · Stage 2", 0xFFF4649A)
}

// Adult AHA reading ranges, not a diagnosis:
// https://www.heart.org/en/health-topics/high-blood-pressure/understanding-blood-pressure-readings
// High values take priority when the two measurements fall in different categories.
internal fun bpCategory(systolic: Int, diastolic: Int): BpCategory = when {
    systolic >= 140 || diastolic >= 90 -> BpCategory.STAGE_TWO
    systolic >= 130 || diastolic >= 80 -> BpCategory.STAGE_ONE
    systolic < 90 || diastolic < 60 -> BpCategory.LOW
    systolic >= 120 -> BpCategory.ELEVATED
    else -> BpCategory.NORMAL
}

internal enum class BpRange(val label: String, val days: Int? = null, val count: Int? = null) {
    LAST_5("Last 5 readings", count = 5),
    LAST_10("Last 10 readings", count = 10),
    LAST_20("Last 20 readings", count = 20),
    ALL("All readings"),
    DAYS_7("Last 7 days", days = 7),
    DAYS_14("Last 14 days", days = 14),
    DAYS_30("Last 30 days", days = 30),
    DAYS_60("Last 60 days", days = 60),
    DAYS_90("Last 90 days", days = 90),
    DAYS_180("Last 180 days", days = 180)
}

internal fun bpReadings(entries: List<BloodPressureEntry>, range: BpRange, nowMs: Long): List<BloodPressureEntry> {
    range.days?.let { return bpWindow(entries, it, nowMs) }
    val sorted = entries.filter { it.timestampMs <= nowMs }.sortedWith(compareBy({ it.timestampMs }, { it.id }))
    return range.count?.let { sorted.takeLast(it) } ?: sorted
}

/** Date filters keep their full time window; reading filters span the selected measurements. */
internal fun bpChartBounds(entries: List<BloodPressureEntry>, range: BpRange, nowMs: Long): Pair<Long, Long> {
    range.days?.let { return (nowMs - it.toLong() * 86_400_000L) to nowMs }
    if (entries.isEmpty()) return (nowMs - 86_400_000L) to nowMs
    val first = entries.minOf { it.timestampMs }
    val last = entries.maxOf { it.timestampMs }
    return if (first == last) (first - 43_200_000L) to (last + 43_200_000L) else first to last
}

internal fun bpWindow(entries: List<BloodPressureEntry>, days: Int, nowMs: Long): List<BloodPressureEntry> {
    val start = nowMs - days.toLong() * 86_400_000L
    return entries.filter { it.timestampMs in start..nowMs }.sortedBy { it.timestampMs }
}

// Largest remainder rounding keeps the displayed legend total exactly 100%.
internal fun bpPercentages(counts: List<Int>): List<Int> {
    val total = counts.sum()
    if (total == 0) return counts.map { 0 }
    val exact = counts.map { it * 100.0 / total }
    val rounded = exact.map { it.toInt() }.toMutableList()
    val remaining = 100 - rounded.sum()
    exact.indices.sortedByDescending { exact[it] - rounded[it] }.take(remaining).forEach { rounded[it]++ }
    return rounded
}
