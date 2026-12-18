package com.xmeye.client.domain.model

/**
 * One channel's recording bitmap for a single day: a [RecordType] per minute.
 *
 * The device returns 720 bytes per channel per day; byte i covers minutes 2i
 * (LOW nibble) and 2i+1 (HIGH nibble), each nibble being a [RecordType.nibble].
 */
class MinuteMap private constructor(private val nibbles: ByteArray) {

    /** [RecordType] recorded at [minuteOfDay] (0..1439). */
    operator fun get(minuteOfDay: Int): RecordType {
        require(minuteOfDay in 0 until MINUTES_PER_DAY) {
            "minuteOfDay must be in 0..${MINUTES_PER_DAY - 1}, was $minuteOfDay"
        }
        return typeForNibble(nibbles[minuteOfDay].toInt())
    }

    /** first..last minute-of-day holding a type other than [RecordType.NONE], or null when nothing was recorded. */
    val recordedMinutes: IntRange? = run {
        val first = nibbles.indexOfFirst { it.toInt() != RecordType.NONE.nibble }
        if (first < 0) {
            null
        } else {
            IntRange(first, nibbles.indexOfLast { it.toInt() != RecordType.NONE.nibble })
        }
    }

    companion object {
        private const val MINUTES_PER_DAY = 24 * 60
        private const val DEVICE_BYTES_PER_DAY = MINUTES_PER_DAY / 2

        /** Decodes a channel's 720-byte day bitmap. */
        fun fromDeviceBytes(bytes: ByteArray): MinuteMap {
            require(bytes.size == DEVICE_BYTES_PER_DAY) {
                "expected $DEVICE_BYTES_PER_DAY bytes per channel-day, got ${bytes.size}"
            }
            val nibbles = ByteArray(MINUTES_PER_DAY)
            for (i in bytes.indices) {
                val byte = bytes[i].toInt() and 0xFF
                nibbles[2 * i] = (byte and 0x0F).toByte() // minute 2i = LOW nibble
                nibbles[2 * i + 1] = (byte shr 4).toByte() // minute 2i+1 = HIGH nibble
            }
            return MinuteMap(nibbles)
        }

        /** A day the device reports as having nothing at all (no bitmap sent). */
        fun empty(): MinuteMap = MinuteMap(ByteArray(MINUTES_PER_DAY))

        private fun typeForNibble(nibble: Int): RecordType =
            if (nibble > RecordType.MANUAL.nibble) {
                RecordType.OTHER
            } else {
                RecordType.entries[nibble] // NONE..MANUAL are declared in nibble order
            }
    }
}
