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
}
