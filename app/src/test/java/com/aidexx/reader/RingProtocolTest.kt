package com.aidexx.reader

import com.aidexx.reader.data.GlucoseNote
import org.junit.Assert.*
import org.junit.Test

class RingProtocolTest {
    private fun u16(p: ByteArray, i: Int) = (p[i].toInt() and 255) or ((p[i+1].toInt() and 255) shl 8)
    @Test fun configWire() {
        val p = RingProfile(day=1, night=5, autoNight=true, rotation=30).wire(0x12345678)
        assertArrayEquals(byteArrayOf(3,0x78,0x56,0x34,0x12,105,80,15,88,28,30,0), p)
    }
    @Test fun overlappingDosesAndMissingDuration() {
        val now = 100000000L
        val notes = listOf(
            GlucoseNote(serial="A",timestampMs=now-60*60_000L,fastInsulinUnits=10.0,fastInsulinActionMinutes=120),
            GlucoseNote(serial="B",timestampMs=now-30*60_000L,fastInsulinUnits=10.0,fastInsulinActionMinutes=120)
        )
        val p = ringInsulinPacket(notes, now, true)
        assertEquals(1, p[1].toInt()); assertEquals(125,u16(p,2)); assertEquals(90,u16(p,4))
        assertEquals(0,ringInsulinPacket(notes, now, false)[1].toInt())
        assertEquals(0,ringInsulinPacket(notes+notes[0].copy(fastInsulinActionMinutes=null), now, true)[1].toInt())
        assertEquals(0,ringInsulinPacket(null, now, true)[1].toInt())
    }
}
