package com.aidexx.reader.data

import android.content.Context
import com.aidexx.reader.alarm.AlarmMonitorController
import com.aidexx.reader.alarm.GlucoseAlarmEvaluator
import com.aidexx.reader.protocol.AidexReading

/**
 * Same-process serialization for the receiver, service and activity. Only direct
 * current packets (not history recovery or embedded previous values) contribute.
 */
object SensorHandover {
    private const val PREFS = "aidexx_reader"
    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun key(serial: String) = "handover_live_${serial.uppercase()}"
    private fun decode(raw: String?): List<SensorHandoverPolicy.Sample> =
        raw.orEmpty().split(",").mapNotNull {
            val parts = it.split(":")
            val minute = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val at = parts.getOrNull(1)?.toLongOrNull() ?: return@mapNotNull null
            SensorHandoverPolicy.Sample(minute, at)
        }

    @Synchronized
    fun observe(context: Context, reading: AidexReading, address: String, previousMinute: Int?) {
        val p = prefs(context)
        val serial = reading.serial.uppercase()
        val primary = p.getString("selected_sensor_serial", null)
        val replacement = p.getString("replacement_sensor_serial", null)
        if (serial != primary && serial != replacement) return
        if (serial == replacement && !address.equals(p.getString("replacement_sensor_address", null), true)) return
        if (serial == primary && p.getString("background_scan_serial", null) == primary &&
            !address.equals(p.getString("background_scan_address", null), true)) return
        val now = System.currentTimeMillis()
        if (!SensorOverlapComparison.eligible(reading, now)) return
        val samples = decode(p.getString(key(serial), null))
        if (reading.sensorMinute <= (previousMinute ?: -1) ||
            reading.sensorMinute <= (samples.maxOfOrNull { it.minute } ?: -1)) return
        val recent = (samples + SensorHandoverPolicy.Sample(reading.sensorMinute, reading.receivedAtMs))
            .takeLast(12)
        p.edit().putString(key(serial), recent.joinToString(",") { "${it.minute}:${it.atMs}" }).apply()
    }

    @Synchronized
    fun resetReplacement(context: Context, serial: String) {
        prefs(context).edit().remove(key(serial)).remove("handover_status")
            .remove("handover_completed_at_ms").apply()
    }

    fun diagnostic(context: Context): String = prefs(context).getString("handover_status", null)
        ?: "Waiting for the monitoring service to evaluate handover"

    @Synchronized
    fun evaluate(context: Context, database: AidexHistoryDatabase): Boolean {
        val p = prefs(context)
        val primary = p.getString("selected_sensor_serial", null) ?: return false
        val next = p.getString("replacement_sensor_serial", null) ?: return false
        val address = p.getString("replacement_sensor_address", null)
        fun blocked(reason: String): Boolean {
            if (p.getString("handover_status", null) != reason)
                p.edit().putString("handover_status", reason).apply()
            return false
        }
        if (!p.getBoolean("replacement_auto_handover", false)) return blocked("Automatic handover disabled")
        val sensors = database.loadSavedSensors()
        val oldAddress = sensors.firstOrNull { it.serial.equals(primary, true) }?.address
        if (primary.equals(next, true) || address.isNullOrBlank() || oldAddress.isNullOrBlank() ||
            address.equals(oldAddress, true) ||
            !address.equals(sensors.firstOrNull { it.serial.equals(next, true) }?.address, true))
            return blocked("Replacement identity not verified")
        val now = System.currentTimeMillis()
        val oldLast = database.loadLatestVerifiedReading(primary)?.receivedAtMs
        val oldDirect = decode(p.getString(key(primary), null)).maxOfOrNull { it.atMs }
        val oldAt = listOfNotNull(oldLast, oldDirect).maxOrNull()
        val candidates = decode(p.getString(key(next), null))
        val decision = SensorHandoverPolicy.evaluate(now, oldAt, candidates)
        val oldAge = oldAt?.let { ((now - it) / 60_000L).toString() } ?: "unknown"
        val newAge = candidates.maxOfOrNull { it.atMs }?.let { ((now - it) / 60_000L).toString() } ?: "unknown"
        if (!decision.ready) return blocked("${decision.reason} • primary age: $oldAge min • replacement age: $newAge min • verified: ${decision.sampleCount}/3")
        val latest = database.loadLatestVerifiedReading(next)
            ?: return blocked("Replacement history unavailable")
        if (!SensorOverlapComparison.eligible(latest, now) ||
            candidates.none { it.minute == latest.sensorMinute && it.atMs in (now - SensorHandoverPolicy.REPLACEMENT_MAX_AGE_MS)..now })
            return blocked("Waiting for current verified replacement reading")
        // Check the configuration again before publishing the new primary.
        if (p.getString("selected_sensor_serial", null) != primary ||
            p.getString("replacement_sensor_serial", null) != next ||
            p.getString("replacement_sensor_address", null) != address ||
            !p.getBoolean("replacement_auto_handover", false)) return false
        p.edit().putString("overlap_old_serial", primary)
            .putString("overlap_new_serial", next)
            .putString(PrimarySensorTimeline.PREF_KEY, PrimarySensorTimeline.change(
                p.getString(PrimarySensorTimeline.PREF_KEY, null), primary, next, latest.receivedAtMs))
            .putString("selected_sensor_serial", next)
            .remove("replacement_sensor_serial").remove("replacement_sensor_address")
            .putBoolean("replacement_auto_handover", false)
            .putLong("handover_completed_at_ms", now)
            .putString("handover_status", decision.reason)
            .apply()
        // Route a current verified replacement reading immediately, without waiting for GATT.
        GlucoseAlarmEvaluator.evaluateReading(context, latest, CalibrationTimeline.applyMgDl(
            latest.glucoseMgDl.toDouble(), latest.receivedAtMs, database.loadCalibrations(next)))
        AlarmMonitorController.sync(context, reason = "overlap_primary_handover")
        return true
    }
}
