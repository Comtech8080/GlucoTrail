package com.aidexx.reader.data

import com.aidexx.reader.protocol.AidexReading
import org.junit.Assert.*
import org.junit.Test

class SensorComparisonAssistTest {
    private val now = 200_000_000L
    private fun reading(
        serial: String, index: Int, mgDl: Int = 120, trend: Int = 0,
        minute: Int = 2000 + index, at: Long = now - (9 - index) * 60_000L,
        valid: Boolean = true, crc: Boolean = true
    ) = AidexReading(serial, minute, mgDl, trend, 0, valid, null, null, crc, -60, at)

    private val old = (0..9).map { reading("OLD", it) }
    private val next = (0..9).map { reading("NEW", it, 138) }

    private fun compare(a: List<AidexReading> = old, b: List<AidexReading> = next, at: Long = now) =
        SensorComparisonAssist.compare(a, b, "OLD", "NEW", at)

    @Test fun signedMedianReportsReplacementHigherWithoutChangingReadings() {
        val result = compare()
        assertEquals(SensorComparisonAssist.Status.READY, result.status)
        assertEquals(10, result.sampleCount)
        assertEquals(18.0, result.medianDifferenceMgDl!!, 0.001)
        assertEquals(0.0, result.medianAbsoluteDeviationMgDl!!, 0.001)
        assertTrue(old.all { it.glucoseMgDl == 120 })
        assertTrue(next.all { it.glucoseMgDl == 138 })
    }

    @Test fun alignmentUsesOldSensorsOwnSavedMeterAdjustmentWithoutCopyingIt() {
        val oldAdjustment = CalibrationEvent("OLD", now - 10 * 60_000, now - 10 * 60_000,
            1999, 120, 126, 6)
        val unrelatedAdjustment = oldAdjustment.copy(serial = "NEW", offsetMgDl = 500)
        val result = SensorComparisonAssist.compare(old, next, "OLD", "NEW", now,
            listOf(oldAdjustment, unrelatedAdjustment))
        assertTrue(result.usedSavedPrimaryAdjustment)
        assertEquals(12.0, result.medianDifferenceMgDl!!, 0.001)
        assertTrue(old.all { it.glucoseMgDl == 120 })
        assertTrue(next.all { it.glucoseMgDl == 138 })
    }

    @Test fun newestInvalidReadingClearsEarlierEstimate() {
        val newer = next.last().copy(receivedAtMs = now + 1, sensorMinute = 2010, valid = false)
        assertEquals(SensorComparisonAssist.Status.WAITING_FOR_CURRENT,
            compare(b = next + newer, at = now + 2).status)
    }

    @Test fun replacementLowerHasNegativeMedianAndOutlierDoesNotDominate() {
        val lower = next.map { it.copy(glucoseMgDl = 102) }.toMutableList()
        lower[4] = lower[4].copy(glucoseMgDl = 260)
        assertEquals(-18.0, compare(b = lower).medianDifferenceMgDl!!, 0.001)
    }

    @Test fun requiresFreshMatchingCurrentReadingsFromDistinctConfiguredSensors() {
        assertEquals(SensorComparisonAssist.Status.WAITING_FOR_CURRENT, compare(at = now + 6 * 60_000).status)
        assertEquals(SensorComparisonAssist.Status.WAITING_FOR_CURRENT,
            compare(b = next.map { it.copy(serial = "OTHER") }).status)
        assertEquals(SensorComparisonAssist.Status.WAITING_FOR_CURRENT,
            compare(b = next.map { it.copy(receivedAtMs = it.receivedAtMs - 2 * 60_000) }).status)
        assertEquals(SensorComparisonAssist.Status.WAITING_FOR_CURRENT,
            SensorComparisonAssist.compare(old, old, "OLD", "OLD", now).status)
    }

    @Test fun skipsWarmupInvalidExpiredAndFutureSamples() {
        assertNull(compare(b = next.map { it.copy(sensorMinute = 10) }).medianDifferenceMgDl)
        assertNull(compare(b = next.map { it.copy(crcValid = false) }).medianDifferenceMgDl)
        assertNull(compare(b = next.map { it.copy(valid = false) }).medianDifferenceMgDl)
        assertNull(compare(b = next.map { it.copy(sensorMinute = 15 * 1440) }).medianDifferenceMgDl)
        assertNull(compare(b = next.map { it.copy(receivedAtMs = now + 1) }).medianDifferenceMgDl)
    }

    @Test fun rapidTrendBlocksEstimateEvenWithOlderStableSamples() {
        assertEquals(SensorComparisonAssist.Status.WAITING_FOR_STABLE,
            compare(b = next.dropLast(1) + next.last().copy(trendRaw = 12)).status)
        assertNull(compare(a = old.map { it.copy(trendRaw = -10) }).medianDifferenceMgDl)
    }

    @Test fun duplicateSamplesCannotManufactureReadiness() {
        val repeated = List(12) { next.last() }
        val result = compare(b = repeated)
        assertEquals(SensorComparisonAssist.Status.COLLECTING, result.status)
        assertEquals(1, result.sampleCount)
        assertNull(result.medianDifferenceMgDl)
    }

    @Test fun requiresSixPairsOverAtLeastFiveMinutes() {
        val result = compare(a = old.takeLast(5), b = next.takeLast(5))
        assertEquals(SensorComparisonAssist.Status.COLLECTING, result.status)
        assertNull(result.medianDifferenceMgDl)
        assertEquals(SensorComparisonAssist.Status.READY,
            compare(a = old.takeLast(6), b = next.takeLast(6)).status)
    }

    @Test fun fingerstickReviewRequiresMatureFreshStableReplacementAndNoRecentAdjustment() {
        val current = next.last()
        assertNull(SensorComparisonAssist.manualReferenceIssue(current, now, null, 130))
        assertNotNull(SensorComparisonAssist.manualReferenceIssue(current.copy(sensorMinute = 100), now, null, 130))
        assertNotNull(SensorComparisonAssist.manualReferenceIssue(current.copy(trendRaw = 20), now, null, 130))
        assertNotNull(SensorComparisonAssist.manualReferenceIssue(current.copy(glucoseMgDl = 80), now, null, 130))
        assertNotNull(SensorComparisonAssist.manualReferenceIssue(current, now, null, 80))
        assertNotNull(SensorComparisonAssist.manualReferenceIssue(current, now + 6 * 60_000, null, 130))
        assertNotNull(SensorComparisonAssist.manualReferenceIssue(current, now, now - 60_000, 130))
    }
}
