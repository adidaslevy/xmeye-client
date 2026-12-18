package com.xmeye.client.domain.model

import java.time.LocalDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayInfoParserTest {

    @Test
    fun parsesAsciiTimestampsUnderAnyDeviceLocale() {
        val original = Locale.getDefault(Locale.Category.FORMAT)
        try {
            // A phone locale whose digits are not ASCII: the device's own timestamps are ASCII
            // whatever the phone is set to, so the format must not adopt the locale's digits.
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG"))

            assertEquals(
                LocalDateTime.of(2026, 12, 15, 8, 30, 5),
                PlayInfoParser.parse("2026-12-15 08:30:05"),
            )
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, original)
        }
    }

    @Test
    fun parsesValid() {
        assertEquals(
            LocalDateTime.of(2026, 12, 15, 8, 30, 5),
            PlayInfoParser.parse("2026-12-15 08:30:05"),
        )
    }

    @Test
    fun returnsNullOnGarbage() {
        assertNull(PlayInfoParser.parse("not a date"))
        assertNull(PlayInfoParser.parse(""))
    }

    @Test
    fun handlesMidnightRollover() {
        assertEquals(
            LocalDateTime.of(2026, 12, 15, 0, 0, 0),
            PlayInfoParser.parse("2026-12-15 00:00:00"),
        )
    }
}
