package com.aidexx.reader.data

/** Pure policy. Each sample is a distinct, directly observed current sensor minute. */
object SensorHandoverPolicy {
    const val PRIMARY_TIMEOUT_MS = 15 * 60_000L
    const val REPLACEMENT_MAX_AGE_MS = 5 * 60_000L
    const val REQUIRED_SAMPLES = 3

    data class Sample(val minute: Int, val atMs: Long)
    data class Decision(val ready: Boolean, val reason: String, val sampleCount: Int)

    /** Verify replacement continuity independently of the current primary's age. */
    fun replacementReadiness(now: Long, samples: List<Sample>): Decision {
        val recent = samples.filter { it.minute >= 60 && it.atMs in (now - REPLACEMENT_MAX_AGE_MS)..now }
            .distinctBy { it.minute }.sortedBy { it.minute }
        val count = recent.size
        if (count < REQUIRED_SAMPLES)
            return Decision(false, "Waiting for verified replacement samples ($count/$REQUIRED_SAMPLES)", count)
        // Historical/batched samples must not establish live continuity on their own.
        if (recent.zipWithNext().any { (a, b) -> b.atMs <= a.atMs } ||
            recent.last().atMs - recent.first().atMs < 60_000L)
            return Decision(false, "Waiting for replacement live sample progression", count)
        return Decision(true, "Replacement live readings verified", count)
    }

    fun evaluate(now: Long, oldAt: Long?, samples: List<Sample>): Decision {
        val replacement = replacementReadiness(now, samples)
        val count = replacement.sampleCount
        if (oldAt == null || oldAt <= 0 || oldAt > now)
            return Decision(false, "Waiting for a trustworthy primary timestamp", count)
        if (now - oldAt < PRIMARY_TIMEOUT_MS)
            return Decision(false, "Primary last valid reading ${(now - oldAt) / 60_000} min ago; waiting for 15 min", count)
        if (!replacement.ready) return replacement
        return Decision(true, "Primary stale; replacement live readings verified", count)
    }
}
