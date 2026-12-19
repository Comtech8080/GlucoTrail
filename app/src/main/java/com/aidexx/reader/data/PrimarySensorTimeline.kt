package com.aidexx.reader.data

import com.aidexx.reader.protocol.AidexReading

/** Each change marks the beginning of a primary-sensor interval (inclusive). */
internal data class PrimarySensorChange(val sinceMs: Long, val serial: String?)

internal object PrimarySensorTimeline {
    const val PREF_KEY = "primary_sensor_timeline_v1"

    fun restore(encoded: String?, selected: String?): List<PrimarySensorChange> {
        val changes = encoded.orEmpty().lineSequence().mapNotNull { line ->
            val fields = line.split('\t', limit = 2)
            val time = fields.firstOrNull()?.toLongOrNull() ?: return@mapNotNull null
            if (fields.size != 2 || time < 0L) return@mapNotNull null
            PrimarySensorChange(time, normalize(fields[1]))
        }.toList()
        // Older installs have no recorded handover time. Only the currently
        // selected sensor can safely be assumed primary for existing history.
        return changes.takeIf { it.isNotEmpty() && it.zipWithNext().all { (a, b) ->
            a.sinceMs <= b.sinceMs
        } && it.last().serial == normalize(selected) }
            ?: listOf(PrimarySensorChange(0L, normalize(selected)))
    }

    fun encode(changes: List<PrimarySensorChange>): String =
        changes.joinToString("\n") { "${it.sinceMs}\t${it.serial.orEmpty()}" }

    fun change(
        encoded: String?, previous: String?, next: String?, nowMs: Long
    ): String {
        val target = normalize(next)
        val changes = restore(encoded, previous)
        if (changes.last().serial == target) return encode(changes)
        // A first-ever selection may use that sensor's existing backfill;
        // a later handover or re-selection must not backdate the switch.
        val startMs = if (encoded == null && previous == null) 0L
            else maxOf(nowMs, changes.last().sinceMs)
        return encode(changes + PrimarySensorChange(startMs, target))
    }

    fun filter(
        readings: List<AidexReading>,
        changes: List<PrimarySensorChange>,
        selected: String?
    ): List<AidexReading> {
        // Compose can briefly observe the two preference updates separately.
        // Never present a standby stream while the selection is inconsistent.
        val primary = normalize(selected) ?: return emptyList()
        if (changes.lastOrNull()?.serial != primary) return emptyList()
        return readings.filter { reading ->
            val interval = changes.lastOrNull { it.sinceMs <= reading.receivedAtMs }
            interval?.serial?.equals(reading.serial, ignoreCase = true) == true
        }
    }

    private fun normalize(serial: String?): String? =
        serial?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
}
