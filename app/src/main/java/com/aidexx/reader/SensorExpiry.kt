package com.aidexx.reader

/**
 * Dashboard-only expiry presentation, using the same nominal 15-day sensor
 * lifetime and sensor-minute clock as the existing glucose hero. No changes
 * to sensor monitoring, glucose alarms or replacement/handover policy.
 */
internal data class SensorExpiry private constructor(val remainingMinutes: Int) {
    val showWarning: Boolean get() = remainingMinutes < WARNING_MINUTES

    private val shortTime: String
        get() {
            val days = remainingMinutes / (24 * 60)
            val hours = (remainingMinutes % (24 * 60)) / 60
            return when {
                days > 0 -> "${days}d ${hours}h"
                hours > 0 -> "${hours}h"
                else -> "${remainingMinutes}m"
            }
        }

    val remainingText: String
        get() = if (remainingMinutes == 0) "Expired" else "$shortTime remaining"

    val bannerText: String?
        get() = when {
            remainingMinutes == 0 -> "Sensor expired"
            showWarning -> "Sensor expires soon · $shortTime left"
            else -> null
        }

    companion object {
        private const val LIFETIME_MINUTES = 15 * 24 * 60
        private const val WARNING_MINUTES = 2 * 24 * 60

        fun fromSensorMinute(sensorMinute: Int): SensorExpiry =
            SensorExpiry((LIFETIME_MINUTES - sensorMinute.coerceAtLeast(0)).coerceAtLeast(0))
    }
}
