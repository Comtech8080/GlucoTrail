package com.aidexx.reader.ble

import com.aidexx.reader.protocol.AidexProtocol

internal object ReplacementMonitorPolicy {
    enum class Action { START, RESTART, WAIT }
    private val addressPattern = Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")

    fun target(primary: String?, primaryAddress: String?, serial: String?, address: String?): Pair<String, String>? {
        if (primary.isNullOrBlank() || serial.isNullOrBlank() || address.isNullOrBlank()) return null
        if (!AidexProtocol.isValidSerial(serial) || !addressPattern.matches(address)) return null
        if (serial.equals(primary, true) || address.equals(primaryAddress, true)) return null
        return serial to address
    }

    fun action(stage: LiveGattStage, streaming: Boolean, lastPacketMs: Long, now: Long): Action = when {
        stage == LiveGattStage.ACTIVATION_REQUIRED -> Action.WAIT
        streaming && (lastPacketMs <= 0L || now - lastPacketMs > 120_000L) -> Action.RESTART
        stage == LiveGattStage.IDLE || stage == LiveGattStage.FAILED -> Action.START
        else -> Action.WAIT
    }
}
