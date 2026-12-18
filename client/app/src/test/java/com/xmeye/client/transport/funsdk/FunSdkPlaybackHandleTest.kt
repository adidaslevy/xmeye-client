package com.xmeye.client.transport.funsdk

import android.os.Message
import com.lib.MsgContent
import com.xmeye.client.domain.model.TimePacker
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.transport.TransportException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** EUIMSG ids the device reports playback progress with (notes/playback-protocol.md §4). */
private const val MSG_ON_PLAY_INFO = 5508
private const val MSG_ON_PLAY_END = 5509

private const val DEV_ID = "XR30C0FAKE0001"
private val DAY = LocalDate.of(2026, 12, 15)

class FunSdkPlaybackHandleTest {

    private val api = FakeApi()

    /** The vendor's own midnight packer stand-in: any deterministic day -> int rule will do. */
    private val packer = TimePacker { it.toEpochDay().toInt() }

    @Test
    fun playbackStartCarriesFindInfoRequest() {
        handle(startAt = LocalTime.of(9, 5, 30))
        val sub = handle(startAt = LocalTime.of(9, 5, 30), stream = PlaybackStream.SUB)

        val main = api.playRequests[0]
        assertEquals("playback goes out on the handle's own user", api.registeredUsers[0], main.hUser)
        assertEquals(DEV_ID, main.devId)
        assertEquals("MAIN stream is the vendor's 0", 0, main.streamType)
        assertEquals("request must be a whole H264_DVR_FINDINFO struct", 100, main.bytes.size)
        assertEquals("file search addresses the channel by index", 2, i32At(main.bytes, offset = 0))
        assertEquals("the window opens at the requested time", 2026, i32At(main.bytes, offset = 8))
        assertEquals(12, i32At(main.bytes, offset = 12))
        assertEquals(15, i32At(main.bytes, offset = 16))
        assertEquals(9, i32At(main.bytes, offset = 20))
        assertEquals(5, i32At(main.bytes, offset = 24))
        assertEquals(30, i32At(main.bytes, offset = 28))
        assertEquals("the window runs to the end of the day", 23, i32At(main.bytes, offset = 44))
        assertEquals(59, i32At(main.bytes, offset = 48))
        assertEquals(59, i32At(main.bytes, offset = 52))
        assertEquals("SUB stream is the vendor's 1", 1, api.playRequests[1].streamType)
    }

    @Test
    fun positionUpdatesFromPlayInfo() {
        val player = handle()

        assertNull("no frame rendered yet, so no position", player.devicePosition.value)

        api.deliver(MSG_ON_PLAY_INFO, arg1 = 0, str = "not a device timestamp")
        assertNull("an unparsable report must not invent a position", player.devicePosition.value)

        api.deliver(MSG_ON_PLAY_INFO, arg1 = 0, str = "2026-12-15 14:32:07")

        assertEquals(LocalDateTime.of(2026, 12, 15, 14, 32, 7), player.devicePosition.value)
    }

    @Test
    fun seekSendsPackedTime() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))
        val target = LocalDateTime.of(2026, 12, 15, 14, 32, 7)

        player.seekTo(target)

        val call = api.seekCalls.single()
        val expected = packer.packMidnight(target.toLocalDate()) + target.toLocalTime().toSecondOfDay()
        assertEquals("seek addresses this handle's player", api.player, call.hPlayer)
        assertEquals("vendor arg order is (hPlayer, 0, packedTime, 0)", 0, call.arg1)
        assertEquals("packed time is midnight + seconds of day", expected, call.packedTime)
        assertEquals(0, call.arg2)
    }

    @Test
    fun endedEmitsOnPlayEnd() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))
        val seen = mutableListOf<Unit>()
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { player.ended.collect { seen += it } }

        api.deliver(MSG_ON_PLAY_END, arg1 = 0)
        runCurrent()

        assertEquals("ON_PLAY_END must surface as `ended`", listOf(Unit), seen)
        collector.cancel()
    }

    @Test
    fun pauseResumeSpeedAndStopReachThePlayer() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))

        player.pause()
        player.resume()
        player.setSpeed(2)
        player.stop()

        assertEquals(listOf(api.player to 1, api.player to 0), api.pauseCalls.map { it.hPlayer to it.pause })
        assertEquals("speed keeps the vendor's (hPlayer, speed, 0) order", api.player to 2, api.speedCalls.single().let { it.hPlayer to it.speed })
        assertEquals("stop releases the player", listOf(api.player), api.stopCalls)
        assertEquals("stop must unregister the listener, no matter how many cells are open", listOf(api.registeredUsers.single()), api.removedUsers)
    }

    @Test
    fun capturesReachThePlayerWithTheVendorsOwnArguments() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))

        player.snapshotTo("/data/captures/snapshot-1.jpg")
        player.recordStartTo("/data/captures/clip-1.mp4")
        player.recordStop()

        assertEquals("the snapshot names the file the engine writes", "/data/captures/snapshot-1.jpg", api.snapCalls.single().path)
        assertEquals("the clip names the file the engine writes", "/data/captures/clip-1.mp4", api.recordCalls.single().path)
        assertEquals(api.player, api.snapCalls.single().hPlayer)
        assertEquals(0, api.snapCalls.single().arg)
        assertEquals(api.player, api.recordCalls.single().hPlayer)
        assertEquals(0, api.recordCalls.single().arg)
        assertEquals("the stop says keep what was written", api.player to 0, api.recordStopCalls.single())
    }

    @Test
    fun aRefusedCaptureSurfacesVendorCode() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))
        api.snapErrorCode = -13

        val failure = runCatching { player.snapshotTo("/data/captures/snapshot-1.jpg") }.exceptionOrNull()

        assertTrue("a rejected snapshot must surface, got $failure", failure is TransportException)
        assertEquals(-13, (failure as TransportException).errorCode)
    }

    @Test
    fun aStoppedHandleTakesNoCapture() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))
        player.stop()

        player.snapshotTo("/data/captures/snapshot-1.jpg")
        player.recordStartTo("/data/captures/clip-1.mp4")
        player.recordStop()

        assertTrue(
            "captures after stop must not reach the vendor on a released player",
            api.snapCalls.isEmpty() && api.recordCalls.isEmpty() && api.recordStopCalls.isEmpty(),
        )
    }

    @Test
    fun startFailureSurfacesVendorCode() {
        api.playStartErrorCode = -7

        val failure = runCatching { handle() }.exceptionOrNull()

        assertTrue("a rejected start must surface, got $failure", failure is TransportException)
        assertEquals(-7, (failure as TransportException).errorCode)
        assertEquals("a handle that never started must not leak its listener", api.registeredUsers, api.removedUsers)
    }

    @Test
    fun startThrowStillUnregistersTheListener() {
        // The vendor call itself explodes rather than returning a negative code (a JNI/class fault),
        // the other way a start can go wrong without ever reaching the negative-return path.
        api.playStartThrows = IllegalStateException("bridge fault")

        val failure = runCatching { handle() }.exceptionOrNull()

        assertEquals("bridge fault", failure?.message)
        assertEquals("the registered listener must not outlive a start that exploded", api.registeredUsers, api.removedUsers)
    }

    @Test
    fun cancelledStopStillReleasesTheListener() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))
        val stopping = launch(start = CoroutineStart.UNDISPATCHED) { player.stop() }

        stopping.cancel() // the caller gives up while the stop is in flight
        runCurrent()

        assertEquals("a cancelled stop must still stop the player", listOf(api.player), api.stopCalls)
        assertEquals("and it must still release the listener", listOf(api.registeredUsers.single()), api.removedUsers)
    }

    @Test
    fun stoppedHandleIsQuietAndStopIsIdempotent() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))

        player.stop()
        player.stop() // a cancelled-then-retried stop, or a grid racing two stops, must stay single
        player.seekTo(LocalDateTime.of(2026, 12, 15, 14, 32, 7))
        player.pause()
        player.resume()
        player.setSpeed(2)

        assertEquals("exactly one MediaStop however many times the caller stops", listOf(api.player), api.stopCalls)
        assertEquals("exactly one listener release", listOf(api.registeredUsers.single()), api.removedUsers)
        assertTrue(
            "controls after stop must not reach the vendor on a released player",
            api.seekCalls.isEmpty() && api.pauseCalls.isEmpty() && api.speedCalls.isEmpty(),
        )
    }

    @Test
    fun seekFailureSurfacesVendorCode() = runTest {
        val player = handle(ioDispatcher = StandardTestDispatcher(testScheduler))
        api.seekErrorCode = -22

        val failure = runCatching { player.seekTo(LocalDateTime.of(2026, 12, 15, 14, 32, 7)) }.exceptionOrNull()

        assertTrue("a rejected seek must surface, got $failure", failure is TransportException)
        assertEquals(-22, (failure as TransportException).errorCode)
    }

    // ---- helpers -----------------------------------------------------------

    /** A handle for channel 2 starting at [startAt]; virtual-time tests pass their own scheduler. */
    private fun handle(
        startAt: LocalTime = LocalTime.of(8, 0),
        stream: PlaybackStream = PlaybackStream.MAIN,
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): FunSdkPlaybackHandle = FunSdkPlaybackHandle(
        api = api,
        devId = DEV_ID,
        channel = 2,
        day = DAY,
        startAt = startAt,
        surface = Any(),
        stream = stream,
        packer = packer,
        ioDispatcher = ioDispatcher,
    )

    /** i32 at [offset], little-endian — how the FINDINFO struct fields are checked. */
    private fun i32At(bytes: ByteArray, offset: Int): Int = (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

/**
 * Test double that records the media calls the handle makes; playback events are played back through
 * the listener the handle registered — the same shape as FunSdkTransportTest's fake.
 */
private class FakeApi : FunSdkApi {

    class PlayRequest(val hUser: Int, val devId: String, val bytes: ByteArray, val streamType: Int)
    class SeekCall(val hPlayer: Int, val arg1: Int, val packedTime: Int, val arg2: Int)
    class PauseCall(val hPlayer: Int, val pause: Int, val arg: Int)
    class SpeedCall(val hPlayer: Int, val speed: Int, val arg: Int)
    class SnapCall(val hPlayer: Int, val path: String, val arg: Int)
    class RecordCall(val hPlayer: Int, val path: String, val arg: Int)

    val registeredUsers = mutableListOf<Int>()
    val removedUsers = mutableListOf<Int>()
    val playRequests = mutableListOf<PlayRequest>()
    val seekCalls = mutableListOf<SeekCall>()
    val pauseCalls = mutableListOf<PauseCall>()
    val speedCalls = mutableListOf<SpeedCall>()
    val stopCalls = mutableListOf<Int>()
    val snapCalls = mutableListOf<SnapCall>()
    val recordCalls = mutableListOf<RecordCall>()

    /** The (hPlayer, arg) of every MediaStopRecord — the arg is the vendor's keep/delete flag. */
    val recordStopCalls = mutableListOf<Pair<Int, Int>>()

    lateinit var listener: (Message, MsgContent?) -> Unit

    /** The player id the vendor hands back for a start (or the negative code that refuses it). */
    var playStartErrorCode = 0

    /** When set, the start call itself explodes instead of answering — the other way a start fails. */
    var playStartThrows: Throwable? = null
    var seekErrorCode = 0
    var snapErrorCode = 0
    val player = 4242

    override fun addUser(listener: (Message, MsgContent?) -> Unit): Int {
        this.listener = listener
        return 7.also { registeredUsers += it }
    }

    override fun removeUser(hUser: Int) {
        removedUsers += hUser
    }

    override fun mediaNetRecordPlayByTime(hUser: Int, devId: String, bytes: ByteArray, surface: Any, streamType: Int): Int {
        playStartThrows?.let { throw it }
        playRequests += PlayRequest(hUser, devId, bytes, streamType)
        return if (playStartErrorCode < 0) playStartErrorCode else player
    }

    override fun mediaSeekToTime(hPlayer: Int, arg1: Int, packedTime: Int, arg2: Int): Int {
        seekCalls += SeekCall(hPlayer, arg1, packedTime, arg2)
        return seekErrorCode
    }

    override fun mediaPause(hPlayer: Int, pause: Int, arg: Int): Int {
        pauseCalls += PauseCall(hPlayer, pause, arg)
        return 0
    }

    override fun mediaSetPlaySpeed(hPlayer: Int, speed: Int, arg: Int): Int {
        speedCalls += SpeedCall(hPlayer, speed, arg)
        return 0
    }

    override fun mediaStop(hPlayer: Int): Int {
        stopCalls += hPlayer
        return 0
    }

    override fun mediaSnapImage(hPlayer: Int, path: String, arg: Int): Int {
        snapCalls += SnapCall(hPlayer, path, arg)
        return snapErrorCode
    }

    override fun mediaStartRecord(hPlayer: Int, path: String, arg: Int): Int {
        recordCalls += RecordCall(hPlayer, path, arg)
        return 0
    }

    override fun mediaStopRecord(hPlayer: Int, arg: Int): Int {
        recordStopCalls += hPlayer to arg
        return 0
    }

    /** Plays a device event back through the listener the handle registered. */
    fun deliver(msgWhat: Int, arg1: Int = 0, str: String? = null) {
        listener(
            Message().apply {
                this.what = msgWhat
                this.arg1 = arg1
            },
            MsgContent().apply {
                this.str = str
            },
        )
    }

    override fun initLocal(filesDir: String): Int = error("not used by the handle")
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
    ): Int = error("not used by the handle")
    override fun devFindFileByTime(hUser: Int, devId: String, bytes: ByteArray, timeoutMs: Int, seq: Int): Int =
        error("not used by the handle")
    override fun devFindFile(hUser: Int, devId: String, bytes: ByteArray, timeout1: Int, timeout2: Int, seq: Int): Int =
        error("not used by the handle")
    override fun sysAddDevice(hUser: Int, sn: ByteArray, user: String, pwd: String, seq: Int): Int =
        error("not used by the handle")
    override fun mediaSetPlayView(hPlayer: Int, surface: Any, channel: Int): Int = error("not used by the handle")
    override fun downloadRecordBImage(hUser: Int, devId: String, channel: Int, secOfDay: Int, path: String, arg: Int, seq: Int): Int =
        error("not used by the handle")
    override fun toTimeType(time: IntArray): Int = error("not used by the handle")
}
