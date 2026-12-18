package com.xmeye.client.transport

import android.os.Message
import android.view.Surface
import com.lib.MsgContent
import com.xmeye.client.domain.model.RecordType
import com.xmeye.client.transport.funsdk.FunSdkApi
import com.xmeye.client.transport.funsdk.FunSdkMessagePump
import com.xmeye.client.transport.funsdk.FunSdkTransport
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vendor command and message ids, pinned here so the tests speak the wire protocol, not our constants. */
private const val CMD_CALENDAR = 1446 // EDEV_JSON_ID.CALENDAR_MONTH_REQ
private const val CMD_CHANNEL_TITLE = 1048 // EDEV_JSON_ID.Dev_Get_Chn_Name_REQ
private const val MSG_DEV_CMD_EN = 5131 // EUIMSG.DEV_CMD_EN
private const val MSG_FIND_FILE = 5101 // EUIMSG.DEV_FIND_FILE
private const val MSG_FIND_FILE_BY_TIME = 5102 // EUIMSG.DEV_FIND_FILE_BY_TIME

private const val FILES_DIR = "/data/user/0/com.xmeye.client/files"
private const val SERIAL = "XR30C0FAKE0001"
private const val PASSWORD = "device-secret"

/** A vendor engine that refuses to initialise answers its own negative code. */
private const val INIT_FAILED = -20014

/** Wire sizes measured off the vendor packer (`com.basic.b`) — see Structs.kt. */
private const val SEARCH_BY_TIME_SIZE = 88
private const val SEARCH_BY_TIME_INFO_SIZE = 724 // i32 channel + 720-byte bitmap
private const val FIND_INFO_SIZE = 100
private const val FILE_DATA_SIZE = 192

@OptIn(ExperimentalCoroutinesApi::class)
class FunSdkTransportTest {

    private val api = FakeApi()

    /** Wires the fake to answer the commands [login] issues: a calendar reply plus channel names. */
    private fun answerLogin(
        days: Int = 0,
        channelNames: List<String> = listOf("Garage", "Yard"),
        channelQuerySupported: Boolean = true,
    ) {
        api.onDevCmdGeneral = { cmdId, _, seq ->
            when (cmdId) {
                CMD_CALENDAR -> api.reply(MSG_DEV_CMD_EN, arg1 = 0, seq = seq, json = """{"Ret":100,"Mask":$days}""")
                CMD_CHANNEL_TITLE ->
                    if (channelQuerySupported) {
                        api.reply(MSG_DEV_CMD_EN, arg1 = 0, seq = seq, json = channelTitleJson(channelNames))
                    } else {
                        api.reply(MSG_DEV_CMD_EN, arg1 = -1, seq = seq, json = null)
                    }
                else -> error("unexpected devCmdGeneral cmd $cmdId")
            }
        }
    }

    @Test
    fun loginHappyPath() = runTest {
        answerLogin()
        val transport = transport(this)

        val channels = transport.login(DeviceCredentials(serial = SERIAL, password = PASSWORD))

        assertEquals(listOf(Channel(0, "Garage"), Channel(1, "Yard")), channels)
        val added = api.addedDevices.single()
        assertEquals(SERIAL, added.serial)
        assertEquals("admin", added.user)
        assertEquals(PASSWORD, added.password)
        assertEquals("login must initialise the vendor engine with our files dir", FILES_DIR, api.initialisedDirs.single())
        assertFalse("credentials must never reach a log or error string", api.calls.any { it.contains(PASSWORD) })
    }

    @Test
    fun loginSurfacesAFailedEngineInit() = runTest {
        answerLogin()
        api.initErrorCode = INIT_FAILED
        val transport = transport(this)

        val failure = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue("a refused engine init must surface, got $failure", failure is TransportException)
        val refused = failure as TransportException
        assertEquals("the init stage's own code is what surfaces, not a registration one", INIT_FAILED, refused.errorCode)
        assertTrue(
            "the message must name the stage that failed, was: ${refused.message}",
            refused.message!!.contains("device init failed"),
        )
        assertTrue("no device may be registered on an engine that never initialised", api.addedDevices.isEmpty())
        assertFalse("credentials must never reach a log or error string", api.calls.any { it.contains(PASSWORD) })
    }

    @Test
    fun monthMaskParsesCalendarJson() = runTest {
        answerLogin(days = 7)
        val transport = transport(this).also { it.login(credentials()) }

        val mask = transport.monthMask(YearMonth.of(2026, 12))

        assertEquals(DayMask(YearMonth.of(2026, 12), setOf(1, 2, 3)), mask)
        val calendarRequests = api.devCmdRequests.filter { it.cmdId == CMD_CALENDAR }
        assertEquals("login verifies with the current month, monthMask adds its own query", 2, calendarRequests.size)
        val payload = String(calendarRequests.last().payload)
        assertTrue("payload must address the requested month, was: $payload", payload.contains("\"Month\":12,\"Year\":2026"))
    }

    @Test
    fun minuteMapParsesBitmap() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        val bitmap = ByteArray(720)
        bitmap[0] = 0x21 // minute 0 = ALARM (low nibble 1), minute 1 = MOTION (high nibble 2)
        api.onFindFileByTime = { bytes, seq ->
            api.reply(MSG_FIND_FILE_BY_TIME, arg1 = 0, seq = seq, json = null, pData = searchByTimeResultReply(channel = 2, bitmap))
            api.findFileByTimeRequests += bytes
        }

        val map = transport.minuteMap(channel = 2, day = LocalDate.of(2026, 12, 15))

        assertEquals("low nibble is the even minute", RecordType.ALARM, map[0])
        assertEquals("high nibble is the odd minute", RecordType.MOTION, map[1])

        val request = api.findFileByTimeRequests.single()
        assertEquals("request must be a whole SDK_SearchByTime struct", SEARCH_BY_TIME_SIZE, request.size)
        assertEquals("channel 2 must be set in the low channel mask", 1 shl 2, i32At(request, offset = 4))
        assertEquals("no record-type filter", 0, i32At(request, offset = 8))
        assertEquals(2026, i32At(request, offset = 12)) // begin year
        assertEquals(12, i32At(request, offset = 16)) // begin month
        assertEquals(15, i32At(request, offset = 20)) // begin day
        assertEquals("window opens at midnight", 0, i32At(request, offset = 28))
        assertEquals(23, i32At(request, offset = 60)) // end hour
        assertEquals(59, i32At(request, offset = 64)) // end minute
        assertEquals(59, i32At(request, offset = 68)) // end second
        // st_0_nHighChannel leads the struct: wire order is field-name order, so the high mask sits
        // in front of the low one the brief talks about. A packer that used declaration-style
        // channel-first layout would fail this line.
        assertEquals("offset 0 is the high channel mask", 0, i32At(request, offset = 0))
    }

    @Test
    fun emptyMinuteMap() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        api.onFindFileByTime = { bytes, seq ->
            api.reply(MSG_FIND_FILE_BY_TIME, arg1 = 0, seq = seq, pData = searchByTimeResultReply(channel = 0, ByteArray(720)))
            api.findFileByTimeRequests += bytes
        }

        val map = transport.minuteMap(channel = 0, day = LocalDate.of(2026, 12, 15))

        assertEquals(RecordType.NONE, map[0])
        assertEquals(RecordType.NONE, map[600])
        assertEquals(RecordType.NONE, map[1439])
        assertNull("a day with no recordings must not report a recorded range", map.recordedMinutes)
    }

    @Test
    fun segmentsSortedByStart() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        val files = listOf(
            fileEntry(channel = 1, name = "ch01_20261215090000.dav", begin = at(9, 0), end = at(9, 30)),
            fileEntry(channel = 1, name = "ch01_20261215080000.dav", begin = at(8, 0), end = at(8, 30)),
        )
        api.onFindFile = { bytes, seq ->
            api.reply(MSG_FIND_FILE, arg1 = files.size, seq = seq, pData = fileDataReply(files))
            api.findFileRequests += bytes
        }

        val segments = transport.segments(channel = 1, day = LocalDate.of(2026, 12, 15))

        assertEquals(
            "files must come back in device order, oldest first",
            listOf(at(8, 0), at(9, 0)),
            segments.map { it.start },
        )
        assertEquals("ch01_20261215080000.dav", segments.first().name)
        assertEquals(1, segments.first().channel)
        assertEquals(at(8, 30), segments.first().end)

        val request = api.findFileRequests.single()
        assertEquals("request must be a whole H264_DVR_FINDINFO struct", FIND_INFO_SIZE, request.size)
        assertEquals("file search addresses the channel by index, not bitmask", 1, i32At(request, offset = 0))
        // st_1_nFileType comes right after the channel; pinning it keeps the 24-byte H264_DVR_TIME
        // blocks from drifting into its slot.
        assertEquals("offset 4 is the record-type filter", 0, i32At(request, offset = 4))
    }

    @Test
    fun minuteMapWithoutBitmapIsAnEmptyDay() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        api.onFindFileByTime = { bytes, seq ->
            api.reply(MSG_FIND_FILE_BY_TIME, arg1 = 0, seq = seq, pData = null)
            api.findFileByTimeRequests += bytes
        }

        val map = transport.minuteMap(channel = 0, day = LocalDate.of(2026, 12, 15))

        assertEquals("a success without a payload means nothing recorded, not a fault", RecordType.NONE, map[0])
        assertNull(map.recordedMinutes)
    }

    @Test
    fun segmentsOnAnEmptyDayReturnNothing() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        api.onFindFile = { _, seq -> api.reply(MSG_FIND_FILE, arg1 = 0, seq = seq, pData = null) }

        val segments = transport.segments(channel = 3, day = LocalDate.of(2026, 12, 15))

        assertTrue("zero file count with no data must decode to an empty day", segments.isEmpty())
    }

    @Test
    fun monthMaskCarriesTheVendorRetCode() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        api.onDevCmdGeneral = { cmdId, _, seq ->
            if (cmdId == CMD_CALENDAR) api.reply(MSG_DEV_CMD_EN, arg1 = 0, seq = seq, json = """{"Ret":-113,"Mask":0}""")
        }

        val failure = runCatching { transport.monthMask(YearMonth.of(2026, 12)) }.exceptionOrNull()

        assertTrue("a negative Ret must surface the vendor's code, got $failure", failure is TransportException)
        assertEquals(-113, (failure as TransportException).errorCode)
        assertFalse("the error must not leak the password", failure.message.orEmpty().contains(PASSWORD))
    }

    @Test
    fun immediateNegativeReturnSurfacesVendorCode() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        api.immediateErrorCode = -22

        val failure = runCatching { transport.minuteMap(0, LocalDate.of(2026, 12, 15)) }.exceptionOrNull()

        assertTrue(
            "FunSDK rejecting the dispatch outright must surface, got $failure",
            failure is TransportException,
        )
        assertEquals(-22, (failure as TransportException).errorCode)
    }

    @Test
    fun segmentsRejectUnusableTimestamps() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        val entry = fileEntry(channel = 1, name = "ch01_20261215080000.dav", begin = at(8, 0), end = at(8, 30))
        putI32(entry, at = 116 + 4, value = 0) // begin month 0 — no such month
        api.onFindFile = { bytes, seq ->
            api.reply(MSG_FIND_FILE, arg1 = 1, seq = seq, pData = entry)
            api.findFileRequests += bytes
        }

        val failure = runCatching { transport.segments(1, LocalDate.of(2026, 12, 15)) }.exceptionOrNull()

        assertTrue(
            "a device timestamp that cannot be decoded must be a transport fault, got ${failure?.javaClass?.simpleName}",
            failure is TransportException,
        )
    }

    @Test
    fun channelQueryTimeoutSurfacesInsteadOfProbing() = runTest {
        // The calendar is answered; the channel-title query never comes back.
        api.onDevCmdGeneral = { cmdId, _, seq ->
            if (cmdId == CMD_CALENDAR) api.reply(MSG_DEV_CMD_EN, arg1 = 0, seq = seq, json = """{"Ret":100,"Mask":0}""")
        }
        val transport = transport(this)

        val failure = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue(
            "a dead channel query must surface, not silently fall through to probes, got $failure",
            failure is java.util.concurrent.TimeoutException,
        )
    }

    @Test
    fun loginSucceedsAgainAfterAFailedLogin() = runTest {
        answerLogin()
        val transport = transport(this)
        // The wrong-password story: the device refuses the registration outright.
        api.immediateErrorCode = -22
        val first = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue("the failed login must surface its vendor code, got $first", first is TransportException)
        assertEquals(-22, (first as TransportException).errorCode)

        // The user corrects the password and connects again — same transport instance, same pump.
        api.immediateErrorCode = 0

        val channels = transport.login(credentials())

        assertEquals(listOf(Channel(0, "Garage"), Channel(1, "Yard")), channels)
        assertEquals("the retry must reuse the pump listener, not register another", 1, api.calls.count { it == "addUser" })
    }

    /**
     * The usual wrong-password shape is not a registration refusal but a late one: SysAddDevice
     * answers, and the credential check fails at the calendar verification. The retry must still
     * connect — registration goes out a second time and the pump keeps its single listener.
     */
    @Test
    fun loginRetriesAfterACalendarStageCredentialFailure() = runTest {
        answerLogin()
        val transport = transport(this)
        api.onDevCmdGeneral = { cmdId, _, seq ->
            if (cmdId == CMD_CALENDAR) api.reply(MSG_DEV_CMD_EN, arg1 = -113, seq = seq, json = null)
        }
        val first = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue("the late refusal must surface, got $first", first is TransportException)
        assertEquals(-113, (first as TransportException).errorCode)

        // The password is corrected and the vendor accepts the second registration.
        answerLogin()

        val channels = transport.login(credentials())

        assertEquals(listOf(Channel(0, "Garage"), Channel(1, "Yard")), channels)
        assertEquals("each attempt registers the device", 2, api.addedDevices.size)
        assertEquals("the pump survived the failed login", 1, api.calls.count { it == "addUser" })
    }

    /**
     * Documents today's behaviour for the pessimistic vendor answer: the second registration is
     * refused because the serial is already registered, and the transport throws before it can
     * query anything, so the retry is a dead end for the user.
     *
     * KNOWN UNKNOWN for the T4 device spike: whether FunSDK's SysAddDevice really answers <0 for a
     * serial it already holds. If it does, the fix is ours to make (skip re-registration when the
     * transport is already registered); if it does not, this shape never occurs and the test only
     * records how a negative return is handled. No production change without device evidence.
     */
    @Test
    fun retryWhenTheDeviceRefusesASecondRegistrationSurfacesTheRefusal() = runTest {
        answerLogin()
        val transport = transport(this)
        api.onDevCmdGeneral = { cmdId, _, seq ->
            if (cmdId == CMD_CALENDAR) api.reply(MSG_DEV_CMD_EN, arg1 = -113, seq = seq, json = null)
        }
        runCatching { transport.login(credentials()) }

        api.addDeviceErrorCode = -5 // the vendor's "already registered" answer, assumed for the spike

        val failure = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue("the refusal must be a TransportException, got $failure", failure is TransportException)
        assertEquals(-5, (failure as TransportException).errorCode)
        assertFalse("still no password in the message", failure.message.orEmpty().contains(PASSWORD))
        assertEquals("the registration went out twice", 2, api.calls.count { it.startsWith("sysAddDevice") })
        assertEquals("the refusal answers before the retry queries anything — only login 1's calendar ran", 1, api.devCmdRequests.size)
    }

    @Test
    fun credentialsToStringNeverCarriesThePassword() {
        val shown = DeviceCredentials(serial = SERIAL, password = PASSWORD).toString()

        assertTrue("the serial may be shown, was: $shown", shown.contains(SERIAL))
        assertFalse("a \"\$device\" interpolation must not leak the password, was: $shown", shown.contains(PASSWORD))
    }

    @Test
    fun loginFailureSurfacesErrorCodeWithoutCredentials() = runTest {
        api.onDevCmdGeneral = { cmdId, _, seq ->
            if (cmdId == CMD_CALENDAR) {
                api.reply(MSG_DEV_CMD_EN, arg1 = -113, seq = seq, json = null)
            }
        }
        val transport = transport(this)

        val failure = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue("login failure must surface as TransportException, got $failure", failure is TransportException)
        assertEquals(-113, (failure as TransportException).errorCode)
        assertFalse("the error must not leak the password", failure.message.orEmpty().contains(PASSWORD))
    }

    @Test
    fun minuteMapRejectsTruncatedBitmap() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }
        api.onFindFileByTime = { bytes, seq ->
            api.reply(MSG_FIND_FILE_BY_TIME, arg1 = 0, seq = seq, pData = ByteArray(SEARCH_BY_TIME_INFO_SIZE - 24))
            api.findFileByTimeRequests += bytes
        }

        val failure = runCatching { transport.minuteMap(0, LocalDate.of(2026, 12, 15)) }.exceptionOrNull()

        assertTrue("a truncated reply must be refused, not decoded as an empty day, got $failure", failure is TransportException)
    }

    @Test
    fun loginWithoutChannelNamesFallsBackToProbes() = runTest {
        answerLogin(channelQuerySupported = false)
        val transport = transport(this)
        // The title query is unsupported; probing answers for two channels, then stops.
        val probesAnswered = AtomicInteger(0)
        api.onFindFileByTime = { bytes, seq ->
            val answered = probesAnswered.incrementAndGet() <= 2
            api.reply(
                MSG_FIND_FILE_BY_TIME,
                arg1 = if (answered) 0 else -1,
                seq = seq,
                pData = if (answered) searchByTimeResultReply(channel = 0, ByteArray(720)) else null,
            )
            api.findFileByTimeRequests += bytes
        }

        val channels = transport.login(credentials())

        assertEquals(listOf(Channel(0, "Camera 1"), Channel(1, "Camera 2")), channels)
        assertEquals("probing must stop at the first channel that does not answer", 3, probesAnswered.get())
    }

    @Test
    fun openPlaybackStartsTheChannelAndPacksSeeksThroughToTimeType() = runTest {
        answerLogin()
        val transport = transport(this).also { it.login(credentials()) }

        val handle = transport.openPlayback(3, LocalDate.of(2026, 12, 15), LocalTime.of(9, 5, 30), surface(), PlaybackStream.SUB)

        val start = api.playRequests.single()
        assertEquals("playback addresses the logged-in device", SERIAL, start.devId)
        assertEquals("the channel goes into FINDINFO as an index", 3, i32At(start.bytes, offset = 0))
        assertEquals("the window opens at the requested time", 9, i32At(start.bytes, offset = 20))
        assertEquals("SUB plays the vendor's sub stream", 1, start.streamType)

        handle.seekTo(LocalDateTime.of(2026, 12, 15, 14, 32, 7))

        assertTrue(
            "seek packing is the vendor's ToTimeType on midnight, was ${api.toTimeTypeCalls.single().contentToString()}",
            api.toTimeTypeCalls.single().contentEquals(intArrayOf(2026, 12, 15, 0, 0, 0)),
        )
        val expected = api.toTimeTypeResults.single() + (14 * 3600 + 32 * 60 + 7)
        assertEquals("packed seek time is ToTimeType(midnight) + seconds of day", expected, api.seekCalls.single().packedTime)
    }

    @Test
    fun malformedChannelTitlesSurfaceInsteadOfProbing() = runTest {
        // The device answers the title query, but not with the array the protocol promises.
        api.onDevCmdGeneral = { cmdId, _, seq ->
            when (cmdId) {
                CMD_CALENDAR -> api.reply(MSG_DEV_CMD_EN, arg1 = 0, seq = seq, json = """{"Ret":100,"Mask":0}""")
                CMD_CHANNEL_TITLE -> api.reply(MSG_DEV_CMD_EN, arg1 = 0, seq = seq, json = """{"ChannelTitle":"Garage"}""")
                else -> error("unexpected devCmdGeneral cmd $cmdId")
            }
        }
        val transport = transport(this)

        val failure = runCatching { transport.login(credentials()) }.exceptionOrNull()

        assertTrue(
            "a ChannelTitle that is not an array is a malformed reply, not an empty grid, got $failure",
            failure is TransportException,
        )
        assertTrue("a malformed title reply must not fall through to probes", api.findFileByTimeRequests.isEmpty())
    }

    // ---- helpers -----------------------------------------------------------

    private fun credentials() = DeviceCredentials(serial = SERIAL, password = PASSWORD)

    /**
     * An opaque surface for [Transport.openPlayback]: the stub android.jar cannot build a real one
     * on the JVM, and the transport never touches it — the vendor does, on the device.
     */
    private fun surface(): Surface {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val allocate = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocate.invoke(unsafe, Surface::class.java) as Surface
    }

    private fun transport(scope: TestScope): FunSdkTransport = FunSdkTransport(
        api,
        FunSdkMessagePump(api, StandardTestDispatcher(scope.testScheduler)),
        StandardTestDispatcher(scope.testScheduler),
        FILES_DIR,
    )

    /** Device time is 1-based month/day and zero-padded hours; the tests build it through java.time. */
    private fun at(hour: Int, minute: Int) = LocalDateTime.of(2026, 12, 15, hour, minute, 0)

    private fun channelTitleJson(names: List<String>): String =
        names.joinToString(prefix = "{\"ChannelTitle\":[", separator = ",", postfix = "]}") { "\"$it\"" }

    /** i32 at [offset], little-endian — how every struct field below is checked. */
    private fun i32At(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    /** `SDK_SearchByTimeResult` wire bytes: i32 info count, then one channel's 724-byte entry. */
    private fun searchByTimeResultReply(channel: Int, bitmap: ByteArray): ByteArray {
        val out = ByteArray(4 + SEARCH_BY_TIME_INFO_SIZE)
        putI32(out, 0, 1)
        putI32(out, 4, channel)
        bitmap.copyInto(out, 8)
        return out
    }

    /** A packed `H264_DVR_FILE_DATA` entry (192 bytes), as the device sends them back to back. */
    private fun fileEntry(channel: Int, name: String, begin: LocalDateTime, end: LocalDateTime): ByteArray {
        val out = ByteArray(FILE_DATA_SIZE)
        putI32(out, 0, channel)
        putI32(out, 4, 0) // st_1_size — unused by the transport
        name.toByteArray(Charsets.UTF_8).copyInto(out, 8)
        putSystemTime(out, 8 + 108, begin)
        putSystemTime(out, 8 + 108 + 32, end)
        // st_5_wnd (8 bytes) and st_6_StreamType (4 bytes) stay zero
        return out
    }

    private fun fileDataReply(entries: List<ByteArray>): ByteArray = entries.reduce { all, entry -> all + entry }

    private fun putI32(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = value.toByte()
        bytes[at + 1] = (value shr 8).toByte()
        bytes[at + 2] = (value shr 16).toByte()
        bytes[at + 3] = (value shr 24).toByte()
    }

    /** `SDK_SYSTEM_TIME`: year, month, day, wday, hour, minute, second, isdst. */
    private fun putSystemTime(bytes: ByteArray, at: Int, t: LocalDateTime) {
        putI32(bytes, at, t.year)
        putI32(bytes, at + 4, t.monthValue)
        putI32(bytes, at + 8, t.dayOfMonth)
        putI32(bytes, at + 12, 0) // wday
        putI32(bytes, at + 16, t.hour)
        putI32(bytes, at + 20, t.minute)
        putI32(bytes, at + 24, t.second)
        putI32(bytes, at + 28, 0) // isdst
    }
}

/**
 * Test double that records every [FunSdkApi] call and lets each test play the device's side by
 * answering through the listener the pump registered — the same shape as MessagePumpTest's fake,
 * plus canned replies.
 */
private class FakeApi : FunSdkApi {

    class DevCmdRequest(
        val cmdId: Int,
        val name: String,
        val payload: ByteArray,
        val seq: Int,
    )

    class AddedDevice(val serial: String, val user: String, val password: String)

    /** Invoked methods in call order, with credentials masked. */
    val calls = mutableListOf<String>()

    val initialisedDirs = mutableListOf<String>()
    val addedDevices = mutableListOf<AddedDevice>()
    val devCmdRequests = mutableListOf<DevCmdRequest>()
    val findFileByTimeRequests = mutableListOf<ByteArray>()
    val findFileRequests = mutableListOf<ByteArray>()
    val playRequests = mutableListOf<PlayRequest>()
    val seekCalls = mutableListOf<SeekCall>()
    val toTimeTypeCalls = mutableListOf<IntArray>()

    /** What the vendor's ToTimeType answers, so the seek packing rule is observable. */
    val toTimeTypeResults = mutableListOf<Int>()

    class PlayRequest(val hUser: Int, val devId: String, val bytes: ByteArray, val surface: Any, val streamType: Int)
    class SeekCall(val hPlayer: Int, val arg1: Int, val packedTime: Int, val arg2: Int)

    lateinit var listener: (Message, MsgContent?) -> Unit

    var onDevCmdGeneral: ((cmdId: Int, payload: ByteArray, seq: Int) -> Unit)? = null
    var onFindFileByTime: ((bytes: ByteArray, seq: Int) -> Unit)? = null
    var onFindFile: ((bytes: ByteArray, seq: Int) -> Unit)? = null

    /** When negative, every vendor call fails outright instead of accepting the request. */
    var immediateErrorCode = 0

    /**
     * When negative, only SysAddDevice fails — the vendor's "this serial is already registered"
     * answer, which a retry after a calendar-stage failure would provoke.
     */
    var addDeviceErrorCode = 0

    /** When negative, SysInitLocal itself fails — an engine that never came up. */
    var initErrorCode = 0

    /** What a vendor call returns when the request is accepted: the request id. */
    private fun accept(seq: Int): Int = if (immediateErrorCode < 0) immediateErrorCode else seq

    override fun initLocal(filesDir: String): Int {
        calls += "initLocal($filesDir)"
        initialisedDirs += filesDir
        return initErrorCode
    }

    override fun addUser(listener: (Message, MsgContent?) -> Unit): Int {
        this.listener = listener
        calls += "addUser"
        return 1
    }

    override fun removeUser(hUser: Int) {
        calls += "removeUser($hUser)"
    }

    override fun devCmdGeneral(
        hUser: Int,
        devId: String,
        cmdId: Int,
        name: String,
        arg1: Int,
        timeoutMs: Int,
        payload: ByteArray,
        arg2: Int,
        seq: Int,
    ): Int {
        calls += "devCmdGeneral($devId,$cmdId,$name,${payload.size}b,$seq)"
        devCmdRequests += DevCmdRequest(cmdId, name, payload, seq)
        onDevCmdGeneral?.invoke(cmdId, payload, seq)
        return accept(seq)
    }

    override fun devFindFileByTime(hUser: Int, devId: String, bytes: ByteArray, timeoutMs: Int, seq: Int): Int {
        calls += "devFindFileByTime($devId,${bytes.size}b,$seq)"
        onFindFileByTime?.invoke(bytes, seq)
        return accept(seq)
    }

    override fun devFindFile(hUser: Int, devId: String, bytes: ByteArray, timeout1: Int, timeout2: Int, seq: Int): Int {
        calls += "devFindFile($devId,${bytes.size}b,$seq)"
        onFindFile?.invoke(bytes, seq)
        return accept(seq)
    }

    override fun sysAddDevice(hUser: Int, sn: ByteArray, user: String, pwd: String, seq: Int): Int {
        calls += "sysAddDevice($hUser,${sn.size}b,$user,***,$seq)"
        addedDevices += AddedDevice(serial = String(sn, Charsets.UTF_8), user = user, password = pwd)
        return if (addDeviceErrorCode < 0) addDeviceErrorCode else accept(seq)
    }

    override fun mediaNetRecordPlayByTime(hUser: Int, devId: String, bytes: ByteArray, surface: Any, streamType: Int): Int {
        calls += "mediaNetRecordPlayByTime($devId,$streamType)"
        playRequests += PlayRequest(hUser, devId, bytes, surface, streamType)
        return accept(seq = 0)
    }

    override fun mediaSeekToTime(hPlayer: Int, arg1: Int, packedTime: Int, arg2: Int): Int {
        calls += "mediaSeekToTime($hPlayer,$packedTime)"
        seekCalls += SeekCall(hPlayer, arg1, packedTime, arg2)
        return 0
    }

    override fun mediaPause(hPlayer: Int, pause: Int, arg: Int): Int {
        calls += "mediaPause($hPlayer,$pause)"
        return 0
    }

    override fun mediaSetPlaySpeed(hPlayer: Int, speed: Int, arg: Int): Int {
        calls += "mediaSetPlaySpeed($hPlayer,$speed)"
        return 0
    }

    override fun mediaStop(hPlayer: Int): Int {
        calls += "mediaStop($hPlayer)"
        return 0
    }

    override fun mediaSetPlayView(hPlayer: Int, surface: Any, channel: Int): Int {
        calls += "mediaSetPlayView($hPlayer,$channel)"
        return 0
    }

    override fun downloadRecordBImage(hUser: Int, devId: String, channel: Int, secOfDay: Int, path: String, arg: Int, seq: Int): Int {
        calls += "downloadRecordBImage($devId,$channel,$secOfDay)"
        return seq
    }

    override fun toTimeType(time: IntArray): Int {
        calls += "toTimeType(${time.contentToString()})"
        toTimeTypeCalls += time.copyOf()
        return 7654321.also { toTimeTypeResults += it }
    }

    override fun mediaSnapImage(hPlayer: Int, path: String, arg: Int): Int {
        calls += "mediaSnapImage($hPlayer, $path, $arg)"
        return 0
    }

    override fun mediaStartRecord(hPlayer: Int, path: String, arg: Int): Int {
        calls += "mediaStartRecord($hPlayer, $path, $arg)"
        return 0
    }

    override fun mediaStopRecord(hPlayer: Int, arg: Int): Int {
        calls += "mediaStopRecord($hPlayer, $arg)"
        return 0
    }

    /** Plays the device's answer for [seq] back through the pump listener. */
    fun reply(msgId: Int, arg1: Int, seq: Int, json: String? = null, pData: ByteArray? = null) {
        listener(
            Message().apply {
                what = msgId
                this.arg1 = arg1
            },
            MsgContent().apply {
                this.seq = seq
                this.arg3 = msgId
                str = json
                this.pData = pData ?: json?.toByteArray(Charsets.UTF_8)
            },
        )
    }
}
