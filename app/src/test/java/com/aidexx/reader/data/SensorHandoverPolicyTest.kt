package com.aidexx.reader.data

import org.junit.Assert.*
import org.junit.Test

class SensorHandoverPolicyTest {
    private val now = 10_000_000L
    private fun samples() = listOf(
        SensorHandoverPolicy.Sample(60, now - 120_000),
        SensorHandoverPolicy.Sample(61, now - 60_000),
        SensorHandoverPolicy.Sample(62, now)
    )
    @Test fun expiredPrimaryWithThreeLiveSamplesPromotes() {
        assertTrue(SensorHandoverPolicy.evaluate(now, now - 24 * 60_000, samples()).ready)
    }
    @Test fun timeoutBoundary() {
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 15 * 60_000 + 1, samples()).ready)
        assertTrue(SensorHandoverPolicy.evaluate(now, now - 15 * 60_000, samples()).ready)
    }
    @Test fun primaryStillReportingMustNotPromote() {
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 60_000, samples()).ready)
    }
    @Test fun unknownOrFuturePrimaryTimestampBlocks() {
        assertFalse(SensorHandoverPolicy.evaluate(now, null, samples()).ready)
        assertFalse(SensorHandoverPolicy.evaluate(now, now + 1, samples()).ready)
    }
    @Test fun duplicateSensorMinuteDoesNotCountAsThree() {
        val repeated = samples().map { it.copy(minute = 60) }
        assertEquals(1, SensorHandoverPolicy.evaluate(now, now - 900_000, repeated).sampleCount)
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 900_000, repeated).ready)
    }
    @Test fun warmupStaleAndFutureReplacementSamplesBlock() {
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 900_000,
            samples().map { it.copy(minute = it.minute - 3) }).ready)
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 900_000,
            samples().map { it.copy(atMs = it.atMs - 600_000) }).ready)
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 900_000,
            samples().map { it.copy(atMs = it.atMs + 180_000) }).ready)
    }
    @Test fun batchedSamplesCannotPromote() {
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 900_000,
            samples().map { it.copy(atMs = now) }).ready)
    }
    @Test fun verifiedStandbyCanBeReadyBeforePrimaryStops() {
        assertTrue(SensorHandoverPolicy.replacementReadiness(now, samples()).ready)
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 60_000, samples()).ready)
        assertTrue(SensorHandoverPolicy.evaluate(now, now - 900_000, samples()).ready)
    }

    @Test fun replacementLosesReadinessAsLiveSamplesBecomeStale() {
        assertTrue(SensorHandoverPolicy.replacementReadiness(now, samples()).ready)
        assertFalse(SensorHandoverPolicy.replacementReadiness(now + 5 * 60_000, samples()).ready)
        assertFalse(SensorHandoverPolicy.replacementReadiness(now, samples().take(2)).ready)
        assertFalse(SensorHandoverPolicy.replacementReadiness(now,
            samples().map { it.copy(atMs = now) }).ready)
    }

    @Test fun twoSamplesCannotPromote() {
        assertFalse(SensorHandoverPolicy.evaluate(now, now - 900_000, samples().take(2)).ready)
    }
}
