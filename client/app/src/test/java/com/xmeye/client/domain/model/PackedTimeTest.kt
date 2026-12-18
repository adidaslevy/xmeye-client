package com.xmeye.client.domain.model

import java.time.LocalDate
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Test

class PackedTimeTest {

    @Test
    fun addsSecondsOfDay() {
        val packedTime = PackedTime(TimePacker { 1_000 })

        assertEquals(1_000 + 3_661, packedTime.pack(LocalDateTime.of(2026, 12, 15, 1, 1, 1)))
    }

    @Test
    fun forwardsDateToPacker() {
        var received: LocalDate? = null
        val packedTime = PackedTime(TimePacker { date -> received = date; 0 })

        packedTime.pack(LocalDateTime.of(2026, 12, 15, 23, 59, 59))

        assertEquals(LocalDate.of(2026, 12, 15), received)
    }
}
