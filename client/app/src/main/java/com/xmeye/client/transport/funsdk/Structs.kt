package com.xmeye.client.transport.funsdk

import java.time.LocalDateTime

/**
 * Hand-rolled codec for the vendor's device structs and the two JSON payloads we exchange.
 *
 * Why hand-rolled instead of the bridge's own machinery: the vendor serializer `com.basic.b` fails
 * JVM verification (`VerifyError` in its ASM-rewritten stack frames), and `H264_DVR_FILE_DATA`
 * cannot be constructed on a JVM at all (its initializer needs `p191r3`, which the jar filter
 * dropped). Both directions are therefore written here, following `com.basic.b`'s rules exactly:
 * public `st_` fields in lexicographic name order, little-endian integers, arrays inline, nested
 * structs contiguous with no alignment padding.
 *
 * Every layout below was cross-checked against the real packer's output (`com.basic.b.m`, run with
 * `-Xverify:none`), so the byte counts are measured, not inferred:
 *  - `SDK_SearchByTime` 88 B — 3×i32, two nested `SDK_SYSTEM_TIME` (8×i32 = 32 B each), 3×i32.
 *  - `SDK_SearchByTimeResult` reply — i32 count, then per channel `SDK_SearchByTimeInfo`:
 *    i32 channel + 720-byte record bitmap (724 B).
 *  - `H264_DVR_FINDINFO` 100 B — 2×i32, two nested `H264_DVR_TIME` (6×i32 = 24 B each),
 *    32-byte file name, i64 window handle, i32 stream type.
 *  - `H264_DVR_FILE_DATA` 192 B — 2×i32, 108-byte file name, two nested `SDK_SYSTEM_TIME`,
 *    i64 window handle, i32 stream type. (The only layout not directly measurable on a JVM: it
 *    follows from the same contiguous field walk. First suspect if on-device file lists decode
 *    wrongly.)
 */
internal object Structs {

    // ---- Requests ----------------------------------------------------------

    /**
     * `SDK_SearchByTime`: one day's recording bitmap for [channel], whole-day window, no record
     * type or stream type filter (both the vendor's `J5/b.M0` and the plan's payload rule).
     * Channels below 32 go into the low mask, the rest into the high one.
     */
    fun searchByTimeRequest(channel: Int, begin: LocalDateTime, end: LocalDateTime): ByteArray {
        require(channel in 0 until CHANNELS_PER_DEVICE) { "channel must be in 0..${CHANNELS_PER_DEVICE - 1}, was $channel" }
        val out = ByteWriter(SEARCH_BY_TIME_SIZE)
        out.i32(if (channel < 32) 0 else 1 shl (channel - 32)) // st_0_nHighChannel
        out.i32(if (channel < 32) 1 shl channel else 0) // st_1_nLowChannel
        out.i32(0) // st_2_nFileType — no record-type filter
        out.systemTime(begin) // st_3_stBeginTime
        out.systemTime(end) // st_4_stEndTime
        out.i32(0) // st_5_iSync
        out.i32(0) // st_6_nHighStreamType — no stream-type filter
        out.i32(0) // st_7_nLowStreamType
        return out.toByteArray()
    }

    /**
     * `H264_DVR_FINDINFO`: the file-list query for one [channel] between [begin] and [end].
     * Note the channel goes in as an *index* here (`st_0_nChannelN0`), not a bitmask — that is how
     * the vendor's `J5/b` fills it. Stream type keeps the vendor's default (2 = all streams).
     */
    fun findInfoRequest(channel: Int, begin: LocalDateTime, end: LocalDateTime): ByteArray {
        require(channel in 0 until CHANNELS_PER_DEVICE) { "channel must be in 0..${CHANNELS_PER_DEVICE - 1}, was $channel" }
        val out = ByteWriter(FIND_INFO_SIZE)
        out.i32(channel) // st_0_nChannelN0
        out.i32(0) // st_1_nFileType — no record-type filter
        out.dvrTime(begin) // st_2_startTime
        out.dvrTime(end) // st_3_endTime
        out.bytes(ByteArray(FIND_INFO_NAME_SIZE)) // st_4_fileName
        out.i64(0) // st_5_hWnd
        out.i32(STREAM_TYPE_ALL) // st_6_StreamType
        return out.toByteArray()
    }

    // ---- Replies -----------------------------------------------------------

    /** One channel's day bitmap as the device sent it (720 bytes, see [MinuteMap]). */
    class ChannelDayBitmap(val channel: Int, val bitmap: ByteArray)

    /**
     * Parses a `SDK_SearchByTimeResult` reply into its per-channel bitmaps. The reply must hold
     * whole channel entries: a truncated one is malformed, not empty — dropping a trailing partial
     * entry would hide the very recordings the bitmap exists to report.
     */
    fun parseSearchByTimeResult(pData: ByteArray): List<ChannelDayBitmap> {
        val data = ByteReader(pData, "DEV_FIND_FILE_BY_TIME reply")
        val count = data.i32()
        val bitmaps = mutableListOf<ChannelDayBitmap>()
        while (data.remaining() >= SEARCH_BY_TIME_INFO_SIZE) {
            val channel = data.i32()
            bitmaps += ChannelDayBitmap(channel, data.bytes(RECORD_BITMAP_SIZE))
        }
        require(bitmaps.isNotEmpty() && data.remaining() == 0) {
            "reply declares $count channels but carries ${pData.size} bytes: " +
                "${bitmaps.size} whole entries and ${data.remaining()} leftover bytes, " +
                "expected 4 + $count × $SEARCH_BY_TIME_INFO_SIZE bytes"
        }
        return bitmaps
    }

    /** One recording file as the device reported it. */
    class FileEntry(
        val channel: Int,
        val size: Int,
        val name: String,
        val begin: LocalDateTime,
        val end: LocalDateTime,
    )

    /**
     * Parses a packed `H264_DVR_FILE_DATA[]` reply into [count] entries — the device reports the
     * count in the message's `arg1` and packs exactly that many entries back to back.
     */
    fun parseFileEntries(pData: ByteArray, count: Int): List<FileEntry> {
        require(count >= 0) { "file count must not be negative, was $count" }
        val data = ByteReader(pData, "DEV_FIND_FILE reply")
        require(pData.size >= count * FILE_DATA_SIZE) {
            "reply declares $count files but carries only ${pData.size} bytes; " +
                "expected ${count * FILE_DATA_SIZE} ($count × $FILE_DATA_SIZE)"
        }
        return List(count) {
            val channel = data.i32()
            val size = data.i32()
            val name = data.nullTerminatedString(FILE_NAME_SIZE)
            val begin = data.systemTime()
            val end = data.systemTime()
            data.i64() // st_5_wnd — unused
            data.i32() // st_6_StreamType — unused
            FileEntry(channel, size, name, begin, end)
        }
    }

    // ---- JSON payloads -----------------------------------------------------
    // The two JSON payloads are fixed-shape device documents and we have no JSON dependency, so
    // extraction is a targeted scan: find a key, then read the scalar that follows it. That also
    // tolerates both nesting styles the devices use ("Mask" at the top level or inside
    // "OPSCalendar").

    /** The integer value of [key] anywhere in the document, or null when absent/malformed. */
    fun jsonInt(json: String, key: String): Int? {
        var at = indexOfKey(json, key)
        while (at >= 0) {
            val value = json.substring(at).trimStart { it.isWhitespace() }
            if (value.startsWith('-') || value.isNotEmpty() && value[0].isDigit()) {
                // '-' must survive the scan: devices report failure codes as negative numbers.
                return value.takeWhile { it == '-' || it.isDigit() }.toIntOrNull()
            }
            at = indexOfKey(json, key, at + 1)
        }
        return null
    }

    /**
     * The string array value of [key] anywhere in the document, or an empty list when the key is
     * absent. A key that is present but does not carry an array is a malformed reply, not an empty
     * one — that is a fault, so it throws and the caller's [decode] turns it into a
     * [TransportException] instead of quietly probing every channel.
     */
    fun jsonStringArray(json: String, key: String): List<String> {
        val at = indexOfKey(json, key)
        if (at < 0) return emptyList() // the key is absent: nothing named
        var i = at
        while (i < json.length && json[i].isWhitespace()) i++
        if (i >= json.length || json[i] != '[') {
            throw IllegalArgumentException(
                "reply carries \"$key\" but not as an array: ${json.substring(at, minOf(at + 40, json.length))}",
            )
        }

        val names = mutableListOf<String>()
        i++
        while (i < json.length) {
            when (json[i]) {
                '"' -> {
                    val (text, next) = readJsonString(json, i) ?: return names
                    names += text
                    i = next
                }
                ']' -> return names
                else -> i++
            }
        }
        return names
    }

    /** Index just past the ':' that follows [key], or -1. [from] bounds the search. */
    private fun indexOfKey(json: String, key: String, from: Int = 0): Int {
        val needle = "\"$key\""
        var at = json.indexOf(needle, from)
        while (at >= 0) {
            var i = at + needle.length
            while (i < json.length && json[i].isWhitespace()) i++
            if (i < json.length && json[i] == ':') {
                return i + 1
            }
            at = json.indexOf(needle, at + needle.length)
        }
        return -1
    }

    /** Reads a quoted string starting at [openQuote]; returns the text and the index past it. */
    private fun readJsonString(json: String, openQuote: Int): Pair<String, Int>? {
        val text = StringBuilder()
        var i = openQuote + 1
        while (i < json.length) {
            when (val c = json[i]) {
                '"' -> return text.toString() to i + 1
                '\\' -> {
                    i++
                    if (i >= json.length) return null
                    when (val escape = json[i]) {
                        'n' -> text.append('\n')
                        't' -> text.append('\t')
                        'u' -> {
                            if (i + 4 >= json.length) return null
                            text.append(json.substring(i + 1, i + 5).toInt(16).toChar())
                            i += 4
                        }
                        else -> text.append(escape) // \\ and \" and anything the device invents
                    }
                }
                else -> text.append(c)
            }
            i++
        }
        return null
    }

    // ---- Byte primitives ---------------------------------------------------

    private const val CHANNELS_PER_DEVICE = 64 // low + high channel masks of 32 bits each
    private const val SEARCH_BY_TIME_SIZE = 88
    private const val RECORD_BITMAP_SIZE = 720 // 2 minutes per byte, nibble per minute
    private const val SEARCH_BY_TIME_INFO_SIZE = 4 + RECORD_BITMAP_SIZE
    private const val FIND_INFO_SIZE = 100
    private const val FIND_INFO_NAME_SIZE = 32 // FINDINFO.st_4_fileName is byte[32]
    private const val FILE_NAME_SIZE = 108 // FILE_DATA.st_2_fileName is byte[108]
    private const val FILE_DATA_SIZE = 4 + 4 + FILE_NAME_SIZE + 32 + 32 + 8 + 4
    private const val STREAM_TYPE_ALL = 2 // vendor H264_DVR_FINDINFO default (ESDCardPlayBackStreamType.ALL_RECORD)

    /** Little-endian writer matching `com.basic.b`'s output byte for byte. */
    private class ByteWriter(size: Int) {
        private val bytes = ByteArray(size)
        private var at = 0

        fun i32(value: Int) {
            bytes[at] = value.toByte()
            bytes[at + 1] = (value shr 8).toByte()
            bytes[at + 2] = (value shr 16).toByte()
            bytes[at + 3] = (value shr 24).toByte()
            at += 4
        }

        fun i64(value: Long) {
            for (i in 0 until 8) {
                bytes[at + i] = (value shr (8 * i)).toByte()
            }
            at += 8
        }

        fun bytes(values: ByteArray) {
            check(at + values.size <= bytes.size) {
                "packing ${values.size} bytes at offset $at overruns the ${bytes.size}-byte buffer"
            }
            values.copyInto(bytes, at)
            at += values.size
        }

        /** `SDK_SYSTEM_TIME`: year, month, day, wday, hour, minute, second, isdst. */
        fun systemTime(t: LocalDateTime) {
            i32(t.year)
            i32(t.monthValue)
            i32(t.dayOfMonth)
            i32(0) // st_3_wday — the vendor leaves it 0
            i32(t.hour)
            i32(t.minute)
            i32(t.second)
            i32(0) // st_7_isdst
        }

        /** `H264_DVR_TIME`: year, month, day, hour, minute, second. */
        fun dvrTime(t: LocalDateTime) {
            i32(t.year)
            i32(t.monthValue)
            i32(t.dayOfMonth)
            i32(t.hour)
            i32(t.minute)
            i32(t.second)
        }

        fun toByteArray(): ByteArray {
            check(at == bytes.size) { "packed $at bytes into a ${bytes.size}-byte buffer" }
            return bytes
        }
    }

    /** Little-endian reader with a named source, so a malformed reply says where it came from. */
    private class ByteReader(private val bytes: ByteArray, private val source: String) {
        private var at = 0

        fun remaining(): Int = bytes.size - at

        fun i32(): Int {
            require(remaining() >= 4) { "$source truncated: need 4 bytes at offset $at, ${remaining()} left" }
            val value = (bytes[at].toInt() and 0xFF) or
                ((bytes[at + 1].toInt() and 0xFF) shl 8) or
                ((bytes[at + 2].toInt() and 0xFF) shl 16) or
                ((bytes[at + 3].toInt() and 0xFF) shl 24)
            at += 4
            return value
        }

        fun i64(): Long {
            require(remaining() >= 8) { "$source truncated: need 8 bytes at offset $at, ${remaining()} left" }
            var value = 0L
            for (i in 7 downTo 0) {
                value = (value shl 8) or (bytes[at + i].toLong() and 0xFF)
            }
            at += 8
            return value
        }

        fun bytes(count: Int): ByteArray {
            require(remaining() >= count) { "$source truncated: need $count bytes at offset $at, ${remaining()} left" }
            val value = bytes.copyOfRange(at, at + count)
            at += count
            return value
        }

        fun systemTime(): LocalDateTime {
            val year = i32()
            val month = i32()
            val day = i32()
            i32() // wday
            val hour = i32()
            val minute = i32()
            val second = i32()
            i32() // isdst
            return LocalDateTime.of(year, month, day, hour, minute, second)
        }

        /** A fixed-width UTF-8 field that ends at its first zero byte (`com.basic.b.z`). */
        fun nullTerminatedString(width: Int): String {
            val raw = bytes(width)
            val end = raw.indexOf(0)
            return String(raw, 0, if (end < 0) raw.size else end, Charsets.UTF_8)
        }
    }
}
