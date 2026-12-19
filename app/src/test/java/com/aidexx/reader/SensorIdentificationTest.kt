package com.aidexx.reader

import com.aidexx.reader.protocol.AidexReading
import com.aidexx.reader.protocol.AidexSensor
import org.junit.Assert.*
import org.junit.Test

class SensorIdentificationTest {
    private val now = 1_000_000L
    private val sensor = AidexSensor("AiDEX X-22222J622Z", "22222J622Z", "AA:BB:CC:DD:EE:01", -86, null, now)
    private val other = sensor.copy(serial = "22222J43QG", address = "AA:BB:CC:DD:EE:02")
    @Test fun qrUsesExactSerialOnly() {
        assertEquals(sensor.serial, SensorIdentification.serialFromCode(" 22222j622z "))
        assertEquals(sensor.serial, SensorIdentification.serialFromCode("AiDEX X-22222J622Z"))
        assertNull(SensorIdentification.serialFromCode("https://example.com/22222J622Z"))
        assertNull(SensorIdentification.serialFromCode("22222J622Z 22222J43QG"))
    }
    @Test fun freshUniqueMatchOnly() {
        assertEquals(sensor, SensorIdentification.exactMatch(sensor.serial, listOf(other, sensor), now))
        assertNull(SensorIdentification.exactMatch(sensor.serial, listOf(sensor, sensor.copy(address = other.address)), now))
        assertNull(SensorIdentification.exactMatch(sensor.serial, listOf(sensor), now + 120_001))
        assertNull(SensorIdentification.exactMatch(sensor.serial, listOf(sensor.copy(lastAdvertisedAtMs = 0)), now))
    }
    @Test fun currentAndReplacementProtectedBySerialAndAddress() {
        assertNotNull(SensorIdentification.blockReason(sensor, sensor.serial, null, null, null, false))
        assertNotNull(SensorIdentification.blockReason(sensor, other.serial, null, sensor.address, null, false))
        assertNotNull(SensorIdentification.blockReason(sensor, other.serial, sensor.serial, null, null, false))
        assertNotNull(SensorIdentification.blockReason(sensor, other.serial, "22222J4S6T", null, sensor.address, false))
        assertNotNull(SensorIdentification.blockReason(sensor, other.serial, "22222J4S6T", null, null, false))
        assertNull(SensorIdentification.blockReason(sensor, other.serial, null, other.address, null, false))
    }
    @Test fun historyAndRepairRestrictions() {
        assertNotNull(SensorIdentification.blockReason(sensor, null, null, null, null, true))
        val used = sensor.copy(reading = AidexReading(sensor.serial, 61, 100, 0, 0, true, null, null, true, -86))
        assertTrue(SensorIdentification.hasUsage(used))
        assertFalse(SensorIdentification.hasUsage(used.copy(reading = used.reading!!.copy(crcValid = false))))
        assertNotNull(SensorIdentification.blockReason(used, null, null, null, null, false))
        assertNull(SensorIdentification.blockReason(sensor, sensor.serial, null, sensor.address, null, true, sensor.serial))
        assertNotNull(SensorIdentification.blockReason(other, sensor.serial, null, sensor.address, null, false, sensor.serial))
    }
    @Test fun signalBarsAreMonotonic() {
        assertEquals(4, SensorIdentification.signalBars(-50))
        assertEquals(3, SensorIdentification.signalBars(-70))
        assertEquals(2, SensorIdentification.signalBars(-86))
        assertEquals(1, SensorIdentification.signalBars(-98))
    }
}
