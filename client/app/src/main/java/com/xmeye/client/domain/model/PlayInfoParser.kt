package com.xmeye.client.domain.model

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** Parses the device's playback position strings, e.g. "2026-12-15 08:30:05". */
object PlayInfoParser {
    // Locale.ROOT: the device writes ASCII digits whatever the phone is set to, so the format is
    // pinned to ASCII rather than to the format locale of whatever JVM reads it.
    private val format: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

    /** Returns the parsed timestamp, or null when [s] is not in device format. */
    fun parse(s: String): LocalDateTime? =
        try {
            LocalDateTime.parse(s.trim(), format)
        } catch (_: DateTimeParseException) {
            null
        }
}
