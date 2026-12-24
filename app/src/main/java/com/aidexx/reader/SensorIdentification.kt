package com.aidexx.reader

import com.aidexx.reader.protocol.AidexSensor

/** Discovery is not proof of ownership or an unused factory state. */
object SensorIdentification {
    private val serialPattern = Regex("[A-Z0-9]{10}")
    private val labelledPattern = Regex("(?i)(?:AiDEX X|LinX|Lumi|Smart)-([A-Z0-9]{10})")
    const val MAX_SIGNAL_AGE_MS = 120_000L

    fun serialFromCode(raw: String?): String? {
        val value = raw?.trim()?.uppercase(java.util.Locale.ROOT) ?: return null
        return value.takeIf { serialPattern.matches(it) }
            ?: labelledPattern.matchEntire(value)?.groupValues?.get(1)?.uppercase(java.util.Locale.ROOT)
    }

    fun same(a: String?, b: String?): Boolean =
        !a.isNullOrBlank() && !b.isNullOrBlank() && a.equals(b, ignoreCase = true)

    fun isFresh(sensor: AidexSensor, nowMs: Long): Boolean =
        sensor.lastAdvertisedAtMs > 0 && nowMs - sensor.lastAdvertisedAtMs in 0..MAX_SIGNAL_AGE_MS

    fun signalBars(rssi: Int): Int = when {
        rssi >= -60 -> 4
        rssi >= -75 -> 3
        rssi >= -90 -> 2
        else -> 1
    }

    fun exactMatch(serial: String, nearby: List<AidexSensor>, nowMs: Long): AidexSensor? =
        nearby.filter { same(it.serial, serial) && isFresh(it, nowMs) }.singleOrNull()

    fun hasUsage(sensor: AidexSensor?): Boolean =
        sensor?.reading?.let { it.crcValid && it.sensorMinute > 0 } == true

    fun blockReason(
        target: AidexSensor,
        primary: String?,
        replacement: String?,
        primaryAddress: String?,
        replacementAddress: String?,
        previouslyUsed: Boolean,
        repairSerial: String? = null
    ): String? {
        val isPrimary = same(target.serial, primary) || same(target.address, primaryAddress)
        val isReplacement = same(target.serial, replacement) || same(target.address, replacementAddress)
        if (isReplacement) return "Replacement sensor already configured"
        if (repairSerial != null) {
            return if (same(target.serial, repairSerial) && same(target.serial, primary)) null
            else "Only the selected uninitialized sensor can be repaired"
        }
        if (isPrimary) return "Current sensor is protected"
        if (!replacement.isNullOrBlank()) return "A replacement is already configured"
        if (previouslyUsed || hasUsage(target)) return "Previously used sensor; use Existing Sensor instead"
        return null
    }
}
