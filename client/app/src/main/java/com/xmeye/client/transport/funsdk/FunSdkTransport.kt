package com.xmeye.client.transport.funsdk

import android.os.Message
import android.view.Surface
import com.lib.MsgContent
import com.xmeye.client.domain.model.MinuteMap
import com.xmeye.client.domain.model.TimePacker
import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.DayMask
import com.xmeye.client.transport.PlaybackHandle
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.transport.RecordingSegment
import com.xmeye.client.transport.Transport
import com.xmeye.client.transport.TransportException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

/**
 * The vendor identity a logged-in [FunSdkTransport] speaks for: the [hUser] handle every request is
 * attributed to, and the [devId] every request addresses. Vendor-scoped on purpose —
 * [com.xmeye.client.transport.Transport] stays vendor-neutral, so this lives next to the class that
 * owns the values.
 */
data class FunSdkSession(val hUser: Int, val devId: String)

/**
 * The vendor implementation of [Transport]: one FunSDK device, spoken to through the
 * [FunSdkMessagePump] coroutine seam.
 *
 * Every query is a register-then-send round trip: the seq is registered with the pump *before* the
 * request goes out, so a device that answers fast cannot outrun its own reply handler. Payloads are
 * built and decoded by [Structs]. The device's own result codes surface as [TransportException]
 * (carrying the FunSDK code); a device that never answers surfaces the pump's
 * [java.util.concurrent.TimeoutException]; a reply that decodes wrongly is also a
 * [TransportException], so a truncated bitmap can never be mistaken for an empty day. Nothing from
 * [DeviceCredentials] ever reaches a message: errors are reported by code and operation name only.
 *
 * FunSDK calls run on [ioDispatcher] (the app injects its IO dispatcher; tests inject a test one),
 * exactly like the pump's callback dispatcher.
 *
 * [login] is repeatable, on the same instance or a fresh one: a failed attempt (a wrong password,
 * the usual onboarding mistake) leaves the pump running and usable, so retrying connects without
 * restarting anything.
 */
class FunSdkTransport(
    private val api: FunSdkApi,
    private val pump: FunSdkMessagePump,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val filesDir: String,
) : Transport {

    /** Set once by [login]; the handle every request is attributed to. */
    private var hUserHandle: Int = NO_USER

    /** The device id every request addresses — the serial we logged in with. */
    private var deviceId: String? = null

    /** Seqs for the non-calendar requests. Starts high so it can never collide with a month index. */
    private val seqCounter = AtomicInteger(SEQ_BASE)

    private fun nextSeq(): Int = seqCounter.incrementAndGet()

    override suspend fun login(device: DeviceCredentials): List<Channel> {
        val initialised = withContext(ioDispatcher) { api.initLocal(filesDir) }
        if (initialised < 0) {
            // The engine coming up is the first stage of a login, and a refusal there carries its
            // own code — one that says nothing about the credentials, so it must not surface as a
            // registration error (its negative is SysInitLocal's, not SysAddDevice's).
            throw TransportException(initialised, "device init failed with FunSDK error $initialised")
        }
        hUserHandle = pump.start()
        deviceId = device.serial

        val added = withContext(ioDispatcher) {
            // The vendor takes the device id as bytes (see FunSdkApi.sysAddDevice).
            api.sysAddDevice(hUser(), device.serial.toByteArray(Charsets.UTF_8), device.user, device.password, nextSeq())
        }
        if (added < 0) {
            throw TransportException(added, "device registration failed with FunSDK error $added")
        }

        // Verification is the calendar round trip: it is the smallest query that proves the device
        // accepted these credentials, and its failure carries the vendor's error code.
        monthMask(YearMonth.now())
        return channels()
    }

    override suspend fun monthMask(month: YearMonth): DayMask {
        val seq = monthIndex(month)
        val payload = calendarRequest(month)
        return request(
            msgId = MSG_DEV_CMD_EN,
            seq = seq,
            timeoutMs = QUERY_TIMEOUT_MS,
            operation = "calendar ${month.year}-" + "%02d".format(month.monthValue),
            send = {
                api.devCmdGeneral(hUser(), devId(), CMD_CALENDAR, NAME_OPS_CALENDAR, -1, QUERY_TIMEOUT_MS.toInt(), payload, -1, seq)
            },
        ) { msg, content ->
            requireOk(msg, "calendar query")
            jsonBody(content, "calendar query") { json ->
                decode("calendar query") {
                    val ret = Structs.jsonInt(json, KEY_RET)
                        ?: throw TransportException(0, "calendar reply has no $KEY_RET")
                    if (ret != RET_OK) {
                        // Ret carries the vendor's own code (same numbers as arg1 failures).
                        throw TransportException(ret, "calendar query answered Ret=$ret for ${month.year}-${month.monthValue}")
                    }
                    val mask = Structs.jsonInt(json, KEY_MASK)
                        ?: throw TransportException(0, "calendar reply for ${month.year}-${month.monthValue} has no $KEY_MASK")
                    DayMask(month, daysIn(mask))
                }
            }
        }
    }

    override suspend fun minuteMap(channel: Int, day: LocalDate): MinuteMap {
        val seq = nextSeq()
        val request = Structs.searchByTimeRequest(channel, day.atStartOfDay(), day.atTime(END_OF_DAY))
        return request(
            msgId = MSG_FIND_FILE_BY_TIME,
            seq = seq,
            timeoutMs = SEARCH_TIMEOUT_MS,
            operation = "minute map ch$channel $day",
            send = { api.devFindFileByTime(hUser(), devId(), request, SEARCH_TIMEOUT_MS.toInt(), seq) },
        ) { msg, content ->
            requireOk(msg, "minute map ch$channel")
            val data = content.pData
            if (data == null || data.isEmpty()) {
                // A success with no payload is the device's "nothing recorded that day" (the vendor
                // treats it the same); only a reply that is present but short is a fault.
                MinuteMap.empty()
            } else {
                decode("minute map ch$channel") {
                    Structs.parseSearchByTimeResult(data)
                        .firstOrNull() // the vendor reads ByTimeInfo[0]; we asked for exactly one channel
                        ?.let { MinuteMap.fromDeviceBytes(it.bitmap) }
                        ?: throw TransportException(0, "minute map ch$channel: reply carries no channel bitmap")
                }
            }
        }
    }

    override suspend fun segments(channel: Int, day: LocalDate): List<RecordingSegment> {
        val seq = nextSeq()
        val request = Structs.findInfoRequest(channel, day.atStartOfDay(), day.atTime(END_OF_DAY))
        return request(
            msgId = MSG_FIND_FILE,
            seq = seq,
            timeoutMs = FILE_LIST_TIMEOUT_MS,
            operation = "segments ch$channel $day",
            send = {
                api.devFindFile(hUser(), devId(), request, FILE_QUERY_TIMEOUT_MS, FILE_LIST_TIMEOUT_MS.toInt(), seq)
            },
        ) { msg, content ->
            requireOk(msg, "segments ch$channel")
            if (msg.arg1 <= 0) {
                emptyList() // a day with no recordings answers with a zero count and no data
            } else {
                decode("segments ch$channel") {
                    val data = requireNotNull(content.pData) { "reply declares ${msg.arg1} files but carries no data" }
                    Structs.parseFileEntries(data, msg.arg1)
                        .map { RecordingSegment(it.channel, it.begin, it.end, it.name) }
                        .sortedBy { it.start } // stable: files reported in the same second keep their order
                }
            }
        }
    }

    /**
     * Builds the handle, which starts playback itself: it registers its own hUser (the vendor
     * attributes media messages per user, and ON_PLAY_INFO carries no channel number) and calls
     * [FunSdkApi.mediaNetRecordPlayByTime] with it, so a device that refuses the start surfaces here
     * as a [TransportException]. Non-suspending because the vendor starts playback synchronously and
     * reports progress through the handle's events.
     */
    override fun openPlayback(
        channel: Int,
        day: LocalDate,
        startAt: LocalTime,
        surface: Surface,
        stream: PlaybackStream,
    ): PlaybackHandle = FunSdkPlaybackHandle(
        api = api,
        devId = devId(),
        channel = channel,
        day = day,
        startAt = startAt,
        surface = surface,
        stream = stream,
        packer = deviceTimePacker(),
        ioDispatcher = ioDispatcher,
    )

    /** Midnight in the device's integer time base, via the vendor's own [FunSdkApi.toTimeType]. */
    private fun deviceTimePacker(): TimePacker = TimePacker { date ->
        api.toTimeType(intArrayOf(date.year, date.monthValue, date.dayOfMonth, 0, 0, 0))
    }

    // ---- channel list ------------------------------------------------------

    /**
     * The device's channel names (`Dev_Get_Chn_Name_REQ`). Devices that give us no names are probed
     * channel by channel instead ([probeChannels]).
     */
    private suspend fun channels(): List<Channel> {
        val names = channelTitles()
            ?.let { json -> decode("channel names") { Structs.jsonStringArray(json, KEY_CHANNEL_TITLE) } }
            .orEmpty()
        if (names.isEmpty()) {
            return probeChannels()
        }
        return names.mapIndexed { index, name -> Channel(index, name.ifBlank { "Camera ${index + 1}" }) }
    }

    /**
     * The channel-title reply as JSON, or null when the device has no names for us — a refusal
     * (negative `arg1`) or an OK answer with no payload. Only those two mean "unknown channels";
     * a timeout or an unreadable reply is a real failure and propagates, so login cannot quietly
     * spend eight probe timeouts before returning an empty grid.
     */
    private suspend fun channelTitles(): String? {
        val seq = nextSeq()
        return request(
            msgId = MSG_DEV_CMD_EN,
            seq = seq,
            timeoutMs = QUERY_TIMEOUT_MS,
            operation = "channel names",
            send = {
                // The vendor's own query sends no payload (DevMenuSettingActivity's get).
                api.devCmdGeneral(hUser(), devId(), CMD_CHANNEL_TITLE, NAME_CHANNEL_TITLE, 0, QUERY_TIMEOUT_MS.toInt(), ByteArray(0), -1, seq)
            },
        ) { msg, content ->
            when {
                msg.arg1 < 0 -> null // refused: the config query is unsupported here
                else -> jsonBodyOrNull(content)
            }
        }
    }

    /**
     * Finds the channels one at a time: a channel that answers the whole-day bitmap query exists,
     * the first silence ends the search. Capped at [MAX_PROBED_CHANNELS] — the plan default until
     * the device spike pins the real cap (Task 14's wiring replaces it).
     */
    private suspend fun probeChannels(): List<Channel> {
        val day = LocalDate.now()
        val channels = mutableListOf<Channel>()
        for (id in 0 until MAX_PROBED_CHANNELS) {
            if (!channelAnswers(id, day)) break
            channels += Channel(id, "Camera ${id + 1}")
        }
        return channels
    }

    /** Whether [channel] answers a query at all (a day with no recordings still answers). */
    private suspend fun channelAnswers(channel: Int, day: LocalDate): Boolean {
        val seq = nextSeq()
        val request = Structs.searchByTimeRequest(channel, day.atStartOfDay(), day.atTime(END_OF_DAY))
        return try {
            request(
                msgId = MSG_FIND_FILE_BY_TIME,
                seq = seq,
                timeoutMs = SEARCH_TIMEOUT_MS,
                operation = "channel probe ch$channel",
                send = { api.devFindFileByTime(hUser(), devId(), request, SEARCH_TIMEOUT_MS.toInt(), seq) },
            ) { msg, content ->
                requireOk(msg, "channel probe ch$channel")
                val data = content.pData
                if (data != null && data.isNotEmpty()) {
                    // An answer is what matters here; a body that does not decode still means the
                    // channel exists, so a malformed one is not treated as absence.
                    decode("channel probe ch$channel") { Structs.parseSearchByTimeResult(data) }
                }
                true
            }
        } catch (e: TransportException) {
            false
        }
    }

    // ---- request plumbing --------------------------------------------------

    /**
     * One request/response conversation: [send] dispatches the vendor call and returns its request
     * id (or a negative immediate error), the reply arrives on the pump with [seq], and the mapping
     * lambda turns it into [T].
     *
     * The seq is registered before [send] runs — the [yield] hands the coroutine over to the pump's
     * `await`, which owns the registration, so a reply landing as soon as the request is dispatched
     * cannot be dropped as foreign. On a multi-threaded dispatcher [yield] is a queue hint rather
     * than a guarantee; in practice the network round trip closes that gap.
     */
    private suspend fun <T> request(
        msgId: Int,
        seq: Int,
        timeoutMs: Long,
        operation: String,
        send: () -> Int,
        map: (Message, MsgContent) -> T,
    ): T {
        val session = pump.session(hUser(), msgId) { msg, content ->
            map(msg, content ?: throw TransportException(0, "$operation: reply without content"))
        }
        return coroutineScope {
            val reply = async { session.await(seq, timeoutMs) }
            yield()
            val accepted = withContext(ioDispatcher) { send() }
            // FunSDK rejects some requests before any callback can exist (its convention: negative
            // return = immediate failure). Waiting would only end in a timeout that hides the code.
            if (accepted < 0) {
                throw TransportException(accepted, "$operation: FunSDK rejected the request with error $accepted")
            }
            reply.await().getOrThrow()
        }
    }

    /** The device reports failure as a negative result code in `arg1`. */
    private fun requireOk(msg: Message, operation: String) {
        if (msg.arg1 < 0) {
            throw TransportException(msg.arg1, "$operation failed with FunSDK error ${msg.arg1}")
        }
    }

    /** The JSON payload of a `DEV_CMD_EN` reply, from `pData` (the vendor's source) or `str`; null when none. */
    private fun jsonBodyOrNull(content: MsgContent): String? {
        val bytes = content.pData
        val json = when {
            bytes != null && bytes.isNotEmpty() -> String(bytes, Charsets.UTF_8)
            else -> content.str.orEmpty()
        }
        return json.ifBlank { null }
    }

    /** [jsonBodyOrNull] for a caller that must have a payload. */
    private inline fun <T> jsonBody(content: MsgContent, operation: String, body: (String) -> T): T {
        val json = jsonBodyOrNull(content) ?: throw TransportException(0, "$operation returned no payload")
        return body(json)
    }

    /**
     * A reply that does not decode is a device fault — [TransportException], never a raw parse
     * exception (struct truncation, a timestamp no month exists for, a malformed escape).
     */
    private inline fun <T> decode(operation: String, decode: () -> T): T =
        try {
            decode()
        } catch (e: TransportException) {
            throw e
        } catch (e: DateTimeException) {
            throw TransportException(0, "$operation: unusable device timestamp (${e.message})")
        } catch (e: IllegalArgumentException) {
            throw TransportException(0, "$operation: ${e.message}")
        }

    private fun hUser(): Int {
        check(hUserHandle != NO_USER) { "login() must succeed before the device can be queried" }
        return hUserHandle
    }

    private fun devId(): String = checkNotNull(deviceId) {
        "login() must succeed before the device can be queried"
    }

    /**
     * The logged-in session's vendor handles, for callers that speak raw FunSDK rather than
     * [Transport] — today only the thumbnail fetcher. Null until [login]; a re-login replaces both,
     * which is why this is read at the moment of wiring (post-login, when playback becomes
     * reachable). Not a live view: the composition root keeps the snapshot it read, so a re-login's
     * new handles reach the thumbnail fetcher on the next playback entry, not mid-session.
     */
    val session: FunSdkSession?
        get() = if (hUserHandle == NO_USER || deviceId == null) {
            null
        } else {
            FunSdkSession(hUserHandle, requireNotNull(deviceId))
        }

    /**
     * `{"Name":"OPSCalendar","SessionID":"0x00000001","OPSCalendar":{"Event":".*","FileType":"h264",
     * "Month":M,"Year":Y,"Rev":""}}` — the vendor's OPSCalendarMonth.sendMsg verbatim (Month and
     * Year adjacent; JSON key order is meaningless to the device, and this is what the brief pins).
     * `"Event":".*"` matches every recording, `"FileType":"h264"` is the vendor's default filter.
     */
    private fun calendarRequest(month: YearMonth): ByteArray {
        val monthValue = month.monthValue
        val year = month.year
        return (
            """{"Name":"$NAME_OPS_CALENDAR","SessionID":"$SESSION_ID","$NAME_OPS_CALENDAR":{""" +
                """"Event":"$EVENT_ANY","FileType":"$FILE_TYPE_H264","Month":$monthValue,"Year":$year,"Rev":""}}"""
            ).toByteArray(Charsets.UTF_8)
    }

    private fun daysIn(mask: Int): Set<Int> = buildSet {
        for (bit in 0 until MAX_DAYS_PER_MONTH) {
            if (mask and (1 shl bit) != 0) add(bit + 1) // bit i = day i+1
        }
    }

    /** The calendar seq is the month's index from year 0, so each month owns its own correlation id. */
    private fun monthIndex(month: YearMonth): Int = month.year * MONTHS_PER_YEAR + (month.monthValue - 1)

    private companion object {
        const val CMD_CALENDAR = 1446 // EDEV_JSON_ID.CALENDAR_MONTH_REQ
        const val CMD_CHANNEL_TITLE = 1048 // EDEV_JSON_ID.Dev_Get_Chn_Name_REQ
        const val MSG_DEV_CMD_EN = 5131 // EUIMSG.DEV_CMD_EN
        const val MSG_FIND_FILE = 5101 // EUIMSG.DEV_FIND_FILE
        const val MSG_FIND_FILE_BY_TIME = 5102 // EUIMSG.DEV_FIND_FILE_BY_TIME

        const val NAME_OPS_CALENDAR = "OPSCalendar"
        const val NAME_CHANNEL_TITLE = "ChannelTitle"
        const val KEY_RET = "Ret"
        const val KEY_MASK = "Mask"
        const val KEY_CHANNEL_TITLE = "ChannelTitle"
        const val RET_OK = 100
        const val SESSION_ID = "0x00000001"
        const val EVENT_ANY = ".*"
        const val FILE_TYPE_H264 = "h264"

        const val QUERY_TIMEOUT_MS = 10_000L // vendor: DevCmdGeneral(..., 10000, ...)
        const val SEARCH_TIMEOUT_MS = 10_000L // vendor: DevFindFileByTime(..., 10000, ...)
        const val FILE_QUERY_TIMEOUT_MS = 1_000 // vendor: DevFindFile(..., 1000, 10000) — phase 1
        const val FILE_LIST_TIMEOUT_MS = 12_000L // and phase 2; we await both

        val END_OF_DAY = LocalTime.of(23, 59, 59)
        const val MAX_DAYS_PER_MONTH = 31
        const val MAX_PROBED_CHANNELS = 8
        const val MONTHS_PER_YEAR = 12

        const val NO_USER = -1
        const val SEQ_BASE = 1_000_000
    }
}
