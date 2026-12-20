package com.aidexx.reader.ble

import android.content.Context
import com.aidexx.reader.data.AidexHistoryDatabase
import com.aidexx.reader.data.SensorHandover

/** Shared evaluator used by the replacement GATT client and wake-scan receiver. */
internal object ReplacementHandover {
    fun consider(
        context: Context, database: AidexHistoryDatabase,
        selectedSerial: String, replacementSerial: String
    ) {
        val prefs = context.getSharedPreferences("aidexx_reader", Context.MODE_PRIVATE)
        if (!prefs.getString("selected_sensor_serial", null).equals(selectedSerial, true) ||
            !prefs.getString("replacement_sensor_serial", null).equals(replacementSerial, true)) return
        SensorHandover.evaluate(context, database)
    }
}
