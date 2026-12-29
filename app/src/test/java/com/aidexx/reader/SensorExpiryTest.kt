package com.aidexx.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorExpiryTest {
    private val lifetime = 15 * 24 * 60

    @Test fun noWarningAtOrAbove48Hours() {
        for (remaining in listOf(2881, 2880, lifetime)) {
            val expiry = SensorExpiry.fromSensorMinute(lifetime - remaining)
            assertFalse(expiry.showWarning)
            assertNull(expiry.bannerText)
        }
    }

    @Test fun warningStartsOneMinuteBelow48Hours() {
        val expiry = SensorExpiry.fromSensorMinute(lifetime - 2879)
        assertTrue(expiry.showWarning)
        assertEquals("1d 23h remaining", expiry.remainingText)
        assertEquals("Sensor expires soon · 1d 23h left", expiry.bannerText)
    }

    @Test fun matchesSelectedDashboardDesign() {
        val expiry = SensorExpiry.fromSensorMinute(lifetime - 1800)
        assertEquals("1d 6h remaining", expiry.remainingText)
        assertEquals("Sensor expires soon · 1d 6h left", expiry.bannerText)
    }

    @Test fun warningShowsMinutesInFinalHour() {
        val expiry = SensorExpiry.fromSensorMinute(lifetime - 59)
        assertEquals("59m remaining", expiry.remainingText)
        assertEquals("Sensor expires soon · 59m left", expiry.bannerText)
    }

    @Test fun expiredSensorRemainsWarnedWithoutNegativeTime() {
        for (minute in listOf(lifetime, lifetime + 1, Int.MAX_VALUE)) {
            val expiry = SensorExpiry.fromSensorMinute(minute)
            assertTrue(expiry.showWarning)
            assertEquals(0, expiry.remainingMinutes)
            assertEquals("Expired", expiry.remainingText)
            assertEquals("Sensor expired", expiry.bannerText)
        }
    }

    @Test fun warningClearsForNewPrimarySensor() {
        assertTrue(SensorExpiry.fromSensorMinute(lifetime - 60).showWarning)
        assertFalse(SensorExpiry.fromSensorMinute(60).showWarning)
        assertNull(SensorExpiry.fromSensorMinute(60).bannerText)
    }

    @Test fun readyReplacementSuppressesWarningButKeepsPrimaryCountdown() {
        val expiry = SensorExpiry.fromSensorMinute(lifetime - 1800, replacementReady = true)
        assertFalse(expiry.showWarning)
        assertNull(expiry.bannerText)
        assertEquals("1d 6h remaining", expiry.remainingText)
    }

    @Test fun readyReplacementSuppressesExpiredPrimaryBanner() {
        val expiry = SensorExpiry.fromSensorMinute(lifetime, replacementReady = true)
        assertFalse(expiry.showWarning)
        assertNull(expiry.bannerText)
        assertEquals("Expired", expiry.remainingText)
    }

    @Test fun lostOrRemovedReplacementRestoresWarning() {
        val primaryMinute = lifetime - 1800
        assertFalse(SensorExpiry.fromSensorMinute(primaryMinute, replacementReady = true).showWarning)
        val expiry = SensorExpiry.fromSensorMinute(primaryMinute, replacementReady = false)
        assertTrue(expiry.showWarning)
        assertEquals("Sensor expires soon · 1d 6h left", expiry.bannerText)
        assertEquals("Sensor expired", SensorExpiry.fromSensorMinute(lifetime, false).bannerText)
    }

    @Test fun invalidNegativeMinuteCannotTriggerWarning() {
        val expiry = SensorExpiry.fromSensorMinute(Int.MIN_VALUE)
        assertEquals(lifetime, expiry.remainingMinutes)
        assertFalse(expiry.showWarning)
    }
}
