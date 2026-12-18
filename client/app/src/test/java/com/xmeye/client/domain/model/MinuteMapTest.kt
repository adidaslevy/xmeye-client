package com.xmeye.client.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MinuteMapTest {

    /** A 720-byte day buffer with the given bytes copied at the front, rest zeroed. */
    private fun dayBytes(vararg prefix: Byte): ByteArray {
        val bytes = ByteArray(720)
        prefix.copyInto(bytes)
        return bytes
    }

    @Test
    fun decodesNibbles() {
        // byte i covers minute 2i (LOW nibble) and minute 2i+1 (HIGH nibble)
        val map = MinuteMap.fromDeviceBytes(dayBytes(0x21.toByte(), 0x43.toByte()))

        assertEquals(RecordType.ALARM, map[0])
        assertEquals(RecordType.MOTION, map[1])
        assertEquals(RecordType.CONTINUOUS, map[2])
        assertEquals(RecordType.MANUAL, map[3])
        assertEquals(RecordType.NONE, map[4])
        assertEquals(RecordType.NONE, map[1439])
    }

    @Test
    fun nibbleAboveFourIsOther() {
        val map = MinuteMap.fromDeviceBytes(dayBytes(0xFF.toByte()))

        assertEquals(RecordType.OTHER, map[0])
        assertEquals(RecordType.OTHER, map[1])
    }

    @Test
    fun emptyDay() {
        val map = MinuteMap.fromDeviceBytes(ByteArray(720))

        assertNull(map.recordedMinutes)
        assertEquals(RecordType.NONE, map[720])
    }

    @Test
    fun recordedMinutesSpansFirstToLastRecordedMinute() {
        val bytes = dayBytes(0x01.toByte()) // minute 0 = ALARM
        bytes[10] = 0x02 // minute 20 = MOTION, minutes 1..19 stay NONE
        val map = MinuteMap.fromDeviceBytes(bytes)

        assertEquals(0..20, map.recordedMinutes)
    }
}
