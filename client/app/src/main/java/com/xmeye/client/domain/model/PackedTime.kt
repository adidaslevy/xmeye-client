package com.xmeye.client.domain.model

import java.time.LocalDate
import java.time.LocalDateTime

/** Packs a day into the device's integer time base (the vendor's FunSDK.ToTimeType). */
fun interface TimePacker {
    fun packMidnight(date: LocalDate): Int
}

/**
 * Vendor seek-time packing rule: packedTime = packMidnight(date) + secondsOfDay.
 */
class PackedTime(private val packer: TimePacker) {

    fun pack(dateTime: LocalDateTime): Int =
        packer.packMidnight(dateTime.toLocalDate()) + dateTime.toLocalTime().toSecondOfDay()
}
