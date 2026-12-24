package com.aidexx.reader.data

import com.aidexx.reader.protocol.AidexReading
import org.junit.Assert.assertEquals
import org.junit.Test

class PrimarySensorTimelineTest {
    private fun reading(serial: String, time: Long) = AidexReading(
        serial, 60, 100, 0, 0, true, null, null, true, -50, time
    )

    private val readings = listOf(
        reading("OLD", 100), reading("NEW", 150), reading("OLD", 199),
        reading("OLD", 200), reading("NEW", 200),
        reading("OLD", 250), reading("NEW", 250), reading("OTHER", 300)
    )

    @Test fun standbyAndUnrelatedSensorsNeverEnterPrimaryHistory() {
        val timeline = PrimarySensorTimeline.restore(null, "old")
        assertEquals(readings.filter { it.serial == "OLD" },
            PrimarySensorTimeline.filter(readings, timeline, "OLD"))
    }

    @Test fun handoverPreservesOldHistoryButRejectsBothOverlapStreams() {
        val encoded = PrimarySensorTimeline.change(null, "OLD", "NEW", 200)
        val restored = PrimarySensorTimeline.restore(encoded, "NEW")
        assertEquals(listOf(readings[0], readings[2], readings[4], readings[6]),
            PrimarySensorTimeline.filter(readings, restored, "NEW"))
        assertEquals(encoded, PrimarySensorTimeline.encode(restored))
    }

    @Test fun repeatedHandoverAndForgetKeepOnlyPrimaryIntervals() {
        var encoded = PrimarySensorTimeline.change(null, "OLD", "NEW", 200)
        encoded = PrimarySensorTimeline.change(encoded, "NEW", null, 230)
        encoded = PrimarySensorTimeline.change(encoded, null, "OLD", 245)
        val restored = PrimarySensorTimeline.restore(encoded, "OLD")
        assertEquals(listOf(readings[0], readings[2], readings[4], readings[5]),
            PrimarySensorTimeline.filter(readings, restored, "OLD"))
    }

    @Test fun inconsistentSelectionDoesNotShowStandbyReadings() {
        assertEquals(emptyList<AidexReading>(), PrimarySensorTimeline.filter(
            readings, PrimarySensorTimeline.restore(null, "OLD"), "NEW"))
    }

    private fun sample(serial: String, minute: Int, atMinute: Long) =
        reading(serial, atMinute * 60_000).copy(sensorMinute = minute)

    @Test fun standbyFillsOnlyBoundedHolesAndNeverReplacesPrimary() {
        val old = listOf(sample("OLD", 60, 10), sample("OLD", 61, 11), sample("OLD", 66, 16))
        val new = (9L..18L).map { sample("NEW", it.toInt() + 60, it) }
        val unrelated = sample("OTHER", 60, 13)
        val changes = PrimarySensorTimeline.restore(null, "OLD")
        val merged = PrimarySensorTimeline.chartHistory(old + new + unrelated, changes, "OLD", "NEW", 20 * 60_000L)
        assertEquals(listOf(10L, 11, 12, 13, 14, 15, 16), merged.map { it.receivedAtMs / 60_000 })
        assertEquals(listOf("OLD", "OLD", "NEW", "NEW", "NEW", "NEW", "OLD"), merged.map { it.serial })
        assertEquals(old, PrimarySensorTimeline.filter(old + new, changes, "OLD"))
    }

    @Test fun completedHandoverRecoversPreviouslyHiddenReplacementHistory() {
        val old = listOf(sample("OLD", 60, 10), sample("OLD", 61, 11))
        val new = (9L..18L).map { sample("NEW", it.toInt() + 60, it) }
        val changes = PrimarySensorTimeline.restore(
            PrimarySensorTimeline.change(null, "OLD", "NEW", 16 * 60_000L), "NEW")
        val merged = PrimarySensorTimeline.chartHistory(old + new, changes, "NEW", null, 20 * 60_000L)
        assertEquals((10L..18L).toList(), merged.map { it.receivedAtMs / 60_000 })
        assertEquals(listOf(false, false, true, true, true, true, false, false, false),
            merged.map { !PrimarySensorTimeline.isPrimaryAt(it, changes) })
    }

    @Test fun invalidWarmupUnverifiedFutureAndUnrelatedCannotFill() {
        val old = listOf(sample("OLD", 60, 10), sample("OLD", 68, 18))
        val bad = listOf(sample("NEW", 61, 11).copy(valid = false),
            sample("NEW", 62, 12).copy(crcValid = false),
            sample("NEW", 59, 13), sample("OTHER", 63, 14),
            sample("NEW", 64, 21))
        val changes = PrimarySensorTimeline.restore(null, "OLD")
        assertEquals(old, PrimarySensorTimeline.chartHistory(old + bad, changes, "OLD", "NEW", 20 * 60_000L))
    }

    @Test fun noReplacementOrUnboundedGapDoesNotDisplayStandby() {
        val old = listOf(sample("OLD", 60, 10))
        val new = listOf(sample("NEW", 60, 11), sample("NEW", 61, 12))
        val changes = PrimarySensorTimeline.restore(null, "OLD")
        assertEquals(old, PrimarySensorTimeline.chartHistory(old + new, changes, "OLD", "NEW", 20 * 60_000L))
        assertEquals(old, PrimarySensorTimeline.chartHistory(old + new, changes, "OLD", null, 20 * 60_000L))
    }

    @Test fun trueMissingSamplesRemainMissing() {
        val old = listOf(sample("OLD", 60, 10), sample("OLD", 69, 19))
        val new = listOf(sample("NEW", 60, 13), sample("NEW", 61, 14))
        val changes = PrimarySensorTimeline.restore(null, "OLD")
        assertEquals(listOf(10L, 13L, 14L, 19L),
            PrimarySensorTimeline.chartHistory(old + new, changes, "OLD", "NEW", 20 * 60_000L)
                .map { it.receivedAtMs / 60_000 })
    }

    @Test fun explicitlyUnselectedIntervalIsNotFilled() {
        val old = listOf(sample("OLD", 60, 10), sample("OLD", 61, 11))
        val new = (12L..20L).map { sample("NEW", it.toInt() + 60, it) }
        val changes = PrimarySensorTimeline.restore(
            PrimarySensorTimeline.change(
                PrimarySensorTimeline.change(null, "OLD", null, 12 * 60_000L),
                null, "NEW", 18 * 60_000L), "NEW")
        assertEquals(listOf(10L, 11L, 18L, 19L, 20L),
            PrimarySensorTimeline.chartHistory(old + new, changes, "NEW", null, 21 * 60_000L)
                .map { it.receivedAtMs / 60_000 })
    }
}
