package com.aidexx.reader.ble

import android.content.Context
import com.aidexx.reader.alarm.AlarmMonitorController
import com.aidexx.reader.data.AidexHistoryDatabase
import com.aidexx.reader.data.PrimarySensorTimeline

internal object ReplacementHandover {
    /**
     * Fail over only after several recent, CRC-verified replacement readings
     * and a sustained absence of valid primary data. A silent disconnect is
     * NOT proof the old sensor has expired. Auto-handover is opt-in.
     */
    @Synchronized
    fun consider(
        context: Context,
        database: AidexHistoryDatabase,
        selectedSerial: String,
        replacementSerial: String
    ) {
        val prefs = context.getSharedPreferences("aidexx_reader", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("replacement_auto_handover", false)) return
        if (!prefs.getString("selected_sensor_serial", null)
                .equals(selectedSerial, ignoreCase = true)) return

        if (!prefs.getString("replacement_sensor_serial", null)
                .equals(replacementSerial, ignoreCase = true)) return

        val now = System.currentTimeMillis()
        val oldLast = database.loadRecentReadings(selectedSerial, 1)
            .asSequence()
            .filter { it.crcValid && it.valid && !it.isWarmup }
            .maxOfOrNull { it.receivedAtMs } ?: return
        if (now - oldLast < 15 * 60_000L) return

        val candidates = database.loadRecentReadings(replacementSerial, 1)
            .asSequence()
            .filter {
                it.crcValid && it.valid && !it.isWarmup &&
                    it.receivedAtMs in (now - 5 * 60_000L)..now
            }
            .distinctBy { it.sensorMinute }
            .toList()
        if (candidates.size < 3) return

        prefs.edit()
            .putString("overlap_old_serial", selectedSerial)
            .putString("overlap_new_serial", replacementSerial)
            .putString(PrimarySensorTimeline.PREF_KEY, PrimarySensorTimeline.change(
                prefs.getString(PrimarySensorTimeline.PREF_KEY, null),
                selectedSerial, replacementSerial, now
            ))
            .putString("selected_sensor_serial", replacementSerial)
            .remove("replacement_sensor_serial")
            .remove("replacement_sensor_address")
            .putBoolean("replacement_auto_handover", false)
            .apply()
        AlarmMonitorController.sync(context, reason = "overlap_primary_handover")
    }

}
