package com.aidexx.reader.data

import com.aidexx.reader.protocol.AidexReading
import kotlin.math.abs

/**
 * Research/display-only comparison of two independent streams. This does not
 * calculate a blood glucose reference, write a calibration event, replace
 * glucose values, change handover eligibility, or feed alarms.
 */
internal object SensorComparisonAssist {
    const val WINDOW_MS = 30 * 60_000L
    const val MIN_PAIRS = 6
    private const val MIN_SPAN_MS = 5 * 60_000L
    private const val MAX_PAIR_DISTANCE_MS = 60_000L
    private const val ONE_DAY_MS = 24 * 60 * 60_000L
    private const val MAX_SENSOR_MINUTE = 15 * 24 * 60

    enum class Status { WAITING_FOR_CURRENT, WAITING_FOR_STABLE, COLLECTING, READY }

    data class Result(
        val status: Status,
        val sampleCount: Int = 0,
        val spanMinutes: Long = 0,
        // Positive means the replacement is reading higher than the primary.
        val medianDifferenceMgDl: Double? = null,
        val medianAbsoluteDeviationMgDl: Double? = null,
        val usedSavedPrimaryAdjustment: Boolean = false
    )

    private fun usable(
        reading: AidexReading, serial: String, now: Long, maxAge: Long
    ): Boolean = reading.serial.equals(serial, true) &&
        reading.sensorMinute in 60 until MAX_SENSOR_MINUTE &&
        SensorOverlapComparison.eligible(reading, now, maxAge)

    // A flat reported trend is a conservative pairing filter, not proof
    // that the measurement is clinically accurate.
    private fun stable(reading: AidexReading): Boolean = abs(reading.rateMgDlPerMinute) < 1.0

    private fun median(values: List<Double>): Double {
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 0) (sorted[mid - 1] + sorted[mid]) / 2 else sorted[mid]
    }

    fun compare(
        primary: List<AidexReading>, replacement: List<AidexReading>,
        primarySerial: String, replacementSerial: String, now: Long,
        primaryAdjustments: List<CalibrationEvent> = emptyList()
    ): Result {
        if (primarySerial.isBlank() || replacementSerial.isBlank() ||
            primarySerial.equals(replacementSerial, true)) return Result(Status.WAITING_FOR_CURRENT)

        fun samples(readings: List<AidexReading>, serial: String): List<AidexReading> =
            readings.asSequence().filter { usable(it, serial, now, WINDOW_MS) }
                .sortedByDescending { it.receivedAtMs }
                .distinctBy { it.sensorMinute }
                .sortedBy { it.receivedAtMs }
                .toList()

        // If a newer packet is invalid/expired, an earlier valid one must not
        // keep a comparison estimate alive as if both sensors were current.
        val observedA = primary.filter { it.serial.equals(primarySerial, true) }
            .maxByOrNull { it.receivedAtMs }
        val observedB = replacement.filter { it.serial.equals(replacementSerial, true) }
            .maxByOrNull { it.receivedAtMs }
        if (observedA == null || observedB == null ||
            !usable(observedA, primarySerial, now, SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS) ||
            !usable(observedB, replacementSerial, now, SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS))
            return Result(Status.WAITING_FOR_CURRENT)

        val a = samples(primary, primarySerial)
        val b = samples(replacement, replacementSerial)
        val newestA = a.lastOrNull()
        val newestB = b.lastOrNull()
        if (newestA == null || newestB == null ||
            now - newestA.receivedAtMs > SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS ||
            now - newestB.receivedAtMs > SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS ||
            abs(newestA.receivedAtMs - newestB.receivedAtMs) > MAX_PAIR_DISTANCE_MS)
            return Result(Status.WAITING_FOR_CURRENT)
        if (!stable(newestA) || !stable(newestB)) return Result(Status.WAITING_FOR_STABLE)

        val usedMinutes = mutableSetOf<Int>()
        val pairs = a.filter(::stable).mapNotNull { old ->
            val next = b.asSequence().filter { stable(it) && it.sensorMinute !in usedMinutes &&
                abs(it.receivedAtMs - old.receivedAtMs) <= MAX_PAIR_DISTANCE_MS
            }.minByOrNull { abs(it.receivedAtMs - old.receivedAtMs) } ?: return@mapNotNull null
            usedMinutes.add(next.sensorMinute)
            old to next
        }
        val first = pairs.firstOrNull()?.first?.receivedAtMs
        val last = pairs.lastOrNull()?.first?.receivedAtMs
        val span = if (first != null && last != null) last - first else 0L
        // Do not display an old estimate once the matched readings go stale.
        val latest = pairs.lastOrNull()
        if (pairs.size < MIN_PAIRS || span < MIN_SPAN_MS || latest == null ||
            now - latest.first.receivedAtMs > SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS ||
            now - latest.second.receivedAtMs > SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS)
            return Result(Status.COLLECTING, pairs.size, span / 60_000L)

        // Compare against the old sensor's displayed, time-specific value,
        // including only its own previously saved meter-based adjustment.
        // Neither input stream nor its calibration history is modified.
        val referenceEvents = primaryAdjustments.filter { it.serial.equals(primarySerial, true) }
        var usedSavedAdjustment = false
        val differences = pairs.map { (old, next) ->
            val event = CalibrationTimeline.eventFor(old.receivedAtMs, referenceEvents)
            if (event != null) usedSavedAdjustment = true
            val displayedOld = if (event == null) old.glucoseMgDl.toDouble() else
                CalibrationTimeline.applyMgDl(old.glucoseMgDl.toDouble(), old.receivedAtMs, referenceEvents)
            next.glucoseMgDl - displayedOld
        }
        val typical = median(differences)
        val spread = median(differences.map { abs(it - typical) })
        return Result(Status.READY, pairs.size, span / 60_000L, typical, spread, usedSavedAdjustment)
    }

    /**
     * Conservative gate for the existing optional, user-confirmed fingerstick
     * adjustment on the dual-sensor screen. Never takes a CGM as the reference.
     * App-level adjustment is not manufacturer sensor calibration.
     */
    fun manualReferenceIssue(
        replacement: AidexReading, now: Long, lastAdjustmentAtMs: Long?, bloodMgDl: Int
    ): String? = when {
        !usable(replacement, replacement.serial, now, SensorOverlapComparison.DEFAULT_MAX_SAMPLE_AGE_MS) ->
            "Wait for a current verified replacement reading."
        replacement.sensorMinute < 24 * 60 -> "Wait until the replacement has been worn for 24 hours."
        !stable(replacement) -> "Wait until the replacement trend is stable."
        replacement.glucoseMgDl !in 90..270 || bloodMgDl !in 90..270 ->
            "Outside the comparison adjustment range. Use manufacturer guidance."
        lastAdjustmentAtMs != null &&
            (lastAdjustmentAtMs > now || now - lastAdjustmentAtMs < ONE_DAY_MS) ->
            "A recent adjustment already exists. Follow manufacturer guidance."
        else -> null
    }
}
