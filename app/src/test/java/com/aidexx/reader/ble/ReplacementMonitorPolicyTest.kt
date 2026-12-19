package com.aidexx.reader.ble

import org.junit.Assert.*
import org.junit.Test

class ReplacementMonitorPolicyTest {
    private val old = "22222J43QG"
    private val next = "22222J622Z"
    private val primaryAddress = "AA:BB:CC:DD:EE:01"
    private val replacementAddress = "AA:BB:CC:DD:EE:02"

    @Test fun independentTargetOnly() {
        assertEquals(next to replacementAddress, ReplacementMonitorPolicy.target(old, primaryAddress, next, replacementAddress))
        assertNull(ReplacementMonitorPolicy.target(old, primaryAddress, old, replacementAddress))
        assertNull(ReplacementMonitorPolicy.target(old, primaryAddress, next, primaryAddress))
        assertNull(ReplacementMonitorPolicy.target(old, primaryAddress, null, null))
        assertNull(ReplacementMonitorPolicy.target(null, primaryAddress, next, replacementAddress))
        assertNull(ReplacementMonitorPolicy.target(old, primaryAddress, next, "bad"))
    }

    @Test fun noRestartDuringHandshakeOrWarmup() {
        val now = 200_000L
        for (stage in listOf(LiveGattStage.CONNECTING, LiveGattStage.INITIALIZING_PROTOCOL,
            LiveGattStage.WAITING_FOR_CURRENT, LiveGattStage.RETRY_WAIT, LiveGattStage.ACTIVATION_REQUIRED)) {
            assertEquals(ReplacementMonitorPolicy.Action.WAIT, ReplacementMonitorPolicy.action(stage, false, 0, now))
        }
    }

    @Test fun restartOnlyStaleStreamAndFailedConnection() {
        val now = 200_000L
        assertEquals(ReplacementMonitorPolicy.Action.WAIT, ReplacementMonitorPolicy.action(LiveGattStage.STREAMING, true, now - 60_000, now))
        assertEquals(ReplacementMonitorPolicy.Action.RESTART, ReplacementMonitorPolicy.action(LiveGattStage.STREAMING, true, now - 121_000, now))
        assertEquals(ReplacementMonitorPolicy.Action.START, ReplacementMonitorPolicy.action(LiveGattStage.FAILED, false, 0, now))
    }
}
