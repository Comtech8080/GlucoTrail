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


    fun isPrimaryAt(reading: AidexReading, changes: List<PrimarySensorChange>): Boolean =
        changes.lastOrNull { it.sinceMs <= reading.receivedAtMs }
            ?.serial?.equals(reading.serial, ignoreCase = true) == true

    /**
     * Display-only historical recovery. Primary points always win. Only the
     * configured standby (or the next recorded primary) may supply actual
     * verified measurements inside bounded primary gaps. Never fill beyond the
     * latest primary point, before the first, or across an unselected interval.
     * This function must not feed alarms, live glucose, or clinical reports.
     */
    fun chartHistory(
        readings: List<AidexReading>,
        changes: List<PrimarySensorChange>,
        selected: String?,
        replacement: String?,
        nowMs: Long
    ): List<AidexReading> {
        val primarySerial = normalize(selected) ?: return emptyList()
        if (changes.lastOrNull()?.serial != primarySerial) return emptyList()
        val verified = readings.filter {
            it.crcValid && it.valid && !it.isWarmup && it.glucoseMgDl > 0 &&
                it.receivedAtMs in 1..nowMs
        }.distinctBy { it.serial.uppercase() to it.sensorMinute }
        val primary = filter(verified, changes, selected).sortedBy { it.receivedAtMs }
        val bySerial = verified.groupBy { it.serial.uppercase() }
        val recovered = mutableListOf<AidexReading>()
        for ((index, interval) in changes.withIndex()) {
            val serial = interval.serial ?: continue
            val successor = changes.getOrNull(index + 1)
            val standby = if (successor != null) successor.serial else normalize(replacement)
            if (standby == null || standby == serial) continue
            val end = successor?.sinceMs ?: Long.MAX_VALUE
            val own = primary.filter {
                it.serial.equals(serial, true) && it.receivedAtMs >= interval.sinceMs &&
                    it.receivedAtMs < end
            }
            if (own.isEmpty()) continue
            val gaps = own.zipWithNext().map { (left, right) -> left.receivedAtMs to right.receivedAtMs }
                .filter { (left, right) -> right - left > 120_000L }.toMutableList()
            if (successor != null && primary.any {
                    it.serial.equals(standby, true) && it.receivedAtMs >= end &&
                        it.receivedAtMs < (changes.getOrNull(index + 2)?.sinceMs ?: Long.MAX_VALUE)
                } && end - own.last().receivedAtMs > 120_000L) {
                gaps += own.last().receivedAtMs to end
            }
            // Both lists are chronological, so scan them once instead of
            // rescanning a full sensor history for every missing interval.
            val standbyReadings = bySerial[standby].orEmpty().sortedBy { it.receivedAtMs }
            var gapIndex = 0
            for (sample in standbyReadings) {
                val at = sample.receivedAtMs
                while (gapIndex < gaps.size && at >= gaps[gapIndex].second - 30_000L) gapIndex++
                if (gapIndex == gaps.size) break
                val (left, right) = gaps[gapIndex]
                if (at >= left + 30_000L && at < right - 30_000L) recovered.add(sample)
            }
        }
        return (primary + recovered).distinctBy { it.serial.uppercase() to it.sensorMinute }
            .sortedBy { it.receivedAtMs }
    }

    private fun normalize(serial: String?): String? =
        serial?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
}
