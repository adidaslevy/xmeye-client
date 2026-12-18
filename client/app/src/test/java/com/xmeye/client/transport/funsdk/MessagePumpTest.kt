package com.xmeye.client.transport.funsdk

import android.os.Message
import com.lib.MsgContent
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Synthetic msg id the tests listen on (the pump routes by seq alone; msg id is session bookkeeping). */
private const val MSG_ID = 5131

class MessagePumpTest {

    @Test
    fun awaitsMatchingSeq() = runTest {
        val api = FakeFunSdkApi()
        val pump = FunSdkMessagePump(api, StandardTestDispatcher(testScheduler))
        val hUser = pump.start()
        val delivered = mutableListOf<Int>()
        val session = pump.session(hUser, MSG_ID) { msg, content ->
            delivered += requireNotNull(content).seq
            "${msg.what}/${msg.arg1}/${content?.seq}"
        }
        val awaited = async { session.await(seq = 7, timeoutMs = 5_000) }

        // Callbacks arrive from the vendor's thread, not the caller's.
        thread(name = "emit") { api.listener(message(what = MSG_ID, arg1 = 100), content(seq = 7)) }.join()
        runCurrent()

        val result = awaited.await()
        assertTrue("await must complete on the matching seq, got $result", result.isSuccess)
        assertEquals("5131/100/7", result.getOrNull())
        assertEquals(listOf(7), delivered)
    }

    @Test
    fun ignoresForeignSeq() = runTest {
        val api = FakeFunSdkApi()
        val pump = FunSdkMessagePump(api, StandardTestDispatcher(testScheduler))
        val hUser = pump.start()
        val delivered = mutableListOf<Int>()
        val session = pump.session(hUser, MSG_ID) { _, content ->
            delivered += requireNotNull(content).seq
            "ok"
        }
        val awaited = async { session.await(seq = 7, timeoutMs = 5_000) }

        thread(name = "emit") { api.listener(message(MSG_ID, 1), content(seq = 8)) }.join()
        runCurrent()

        assertTrue("foreign seq must leave the await suspended", awaited.isActive)
        assertTrue(awaited.isCompleted.not())

        thread(name = "emit") { api.listener(message(MSG_ID, 2), content(seq = 7)) }.join()
        runCurrent()

        val result = awaited.await()
        assertTrue(result.isSuccess)
        assertEquals("matching seq is the only one mapped", listOf(7), delivered)
    }

    @Test
    fun timesOut() = runTest {
        val api = FakeFunSdkApi()
        val pump = FunSdkMessagePump(api, StandardTestDispatcher(testScheduler))
        val hUser = pump.start()
        val session = pump.session(hUser, MSG_ID) { _, _ -> "unreachable" }
        val awaited = async { session.await(seq = 7, timeoutMs = 1_000) }

        advanceTimeBy(1_000)
        runCurrent()

        val result = awaited.await()
        assertTrue("no callback must fail the await, got $result", result.isFailure)
        assertTrue(
            "timeout must surface as TimeoutException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is TimeoutException,
        )
        assertEquals("timed-out request must not leak its seq registration", 0, pump.pendingCount)
    }

    @Test
    fun dropsLateCallback() = runTest {
        val api = FakeFunSdkApi()
        val pump = FunSdkMessagePump(api, StandardTestDispatcher(testScheduler))
        val hUser = pump.start()
        val delivered = mutableListOf<Int>()
        val session = pump.session(hUser, MSG_ID) { _, content ->
            delivered += requireNotNull(content).seq
            "ok"
        }
        val awaited = async { session.await(seq = 7, timeoutMs = 5_000) }

        thread(name = "emit") { api.listener(message(MSG_ID, 1), content(seq = 7)) }.join()
        runCurrent()
        assertTrue(awaited.await().isSuccess)
        assertFalse("completed request must not leak its seq registration", pump.pendingCount > 0)

        // The device answers twice; the late callback lands on a completed request.
        thread(name = "emit") { api.listener(message(MSG_ID, 2), content(seq = 7)) }.join()
        runCurrent()

        assertEquals("late callback must not map a second completion", listOf(7), delivered)
    }

    @Test
    fun startIsIdempotent() = runTest {
        val api = FakeFunSdkApi()
        val pump = FunSdkMessagePump(api, StandardTestDispatcher(testScheduler))

        val first = pump.start()
        val second = pump.start()

        assertEquals("a second start must hand back the same handle, not refuse it", first, second)
        assertEquals(
            "the listener is registered once, however many logins come through it",
            1,
            api.calls.count { it == "addUser" },
        )
    }

    @Test
    fun rejectsDuplicateInFlightSeq() = runTest {
        val api = FakeFunSdkApi()
        val pump = FunSdkMessagePump(api, StandardTestDispatcher(testScheduler))
        val hUser = pump.start()
        val first = pump.session(hUser, MSG_ID) { _, _ -> "first" }
        val second = pump.session(hUser, MSG_ID) { _, _ -> "second" }

        val awaited = async { first.await(seq = 7, timeoutMs = 5_000) }
        // async on the test scheduler is queued; yield so `first` registers seq 7 first.
        yield()

        var duplicate: IllegalStateException? = null
        try {
            second.await(seq = 7, timeoutMs = 5_000)
        } catch (e: IllegalStateException) {
            duplicate = e
        }

        assertTrue("a duplicate in-flight seq must be rejected, got $duplicate", duplicate != null)
        assertEquals("the rejected await must not evict the registration that owns the seq", 1, pump.pendingCount)

        thread(name = "emit") { api.listener(message(MSG_ID, 1), content(seq = 7)) }.join()
        runCurrent()
        assertTrue("the original await must still be served by its own callback", awaited.await().isSuccess)
    }

    /** android.os.Message fields are public and mutable; only construction needs the default-values test jar. */
    private fun message(what: Int, arg1: Int): Message = Message().apply {
        this.what = what
        this.arg1 = arg1
    }

    private fun content(seq: Int): MsgContent = MsgContent().apply { this.seq = seq }
}

/**
 * Test double that records every [FunSdkApi] call and hands back the listener the pump registered,
 * so tests play the vendor's side directly instead of going through the SDK.
 */
private class FakeFunSdkApi : FunSdkApi {

    /** Invoked methods in call order, as "name(arg1,arg2,…)" strings. */
    val calls = mutableListOf<String>()

    /** The listener registered via [FunSdkApi.addUser]; tests invoke it to emit callbacks. */
    lateinit var listener: (Message, MsgContent?) -> Unit

    override fun initLocal(filesDir: String): Int = record("initLocal($filesDir)", 0)

    override fun addUser(listener: (Message, MsgContent?) -> Unit): Int {
        this.listener = listener
        return record("addUser", 1)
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
    ): Int = record("devCmdGeneral($hUser,$devId,$cmdId,$name,$arg1,$timeoutMs,${payload.size}b,$arg2,$seq)", seq)

    override fun devFindFileByTime(hUser: Int, devId: String, bytes: ByteArray, timeoutMs: Int, seq: Int): Int =
        record("devFindFileByTime($hUser,$devId,${bytes.size}b,$timeoutMs,$seq)", seq)

    override fun devFindFile(hUser: Int, devId: String, bytes: ByteArray, timeout1: Int, timeout2: Int, seq: Int): Int =
        record("devFindFile($hUser,$devId,${bytes.size}b,$timeout1,$timeout2,$seq)", seq)

    override fun sysAddDevice(hUser: Int, sn: ByteArray, user: String, pwd: String, seq: Int): Int =
        record("sysAddDevice($hUser,${sn.size}b,$user,***,$seq)", seq)

    override fun mediaNetRecordPlayByTime(hUser: Int, devId: String, bytes: ByteArray, surface: Any, streamType: Int): Int =
        record("mediaNetRecordPlayByTime($hUser,$devId,${bytes.size}b,$streamType)", streamType)

    override fun mediaSeekToTime(hPlayer: Int, arg1: Int, packedTime: Int, arg2: Int): Int =
        record("mediaSeekToTime($hPlayer,$arg1,$packedTime,$arg2)", hPlayer)

    override fun mediaPause(hPlayer: Int, pause: Int, arg: Int): Int =
        record("mediaPause($hPlayer,$pause,$arg)", hPlayer)

    override fun mediaSetPlaySpeed(hPlayer: Int, speed: Int, arg: Int): Int =
        record("mediaSetPlaySpeed($hPlayer,$speed,$arg)", hPlayer)

    override fun mediaStop(hPlayer: Int): Int = record("mediaStop($hPlayer)", hPlayer)

    override fun mediaSetPlayView(hPlayer: Int, surface: Any, channel: Int): Int =
        record("mediaSetPlayView($hPlayer,$channel)", hPlayer)

    override fun downloadRecordBImage(hUser: Int, devId: String, channel: Int, secOfDay: Int, path: String, arg: Int, seq: Int): Int =
        record("downloadRecordBImage($hUser,$devId,$channel,$secOfDay,$path,$arg,$seq)", seq)

    override fun toTimeType(time: IntArray): Int = record("toTimeType(${time.joinToString(",")})", 0)
    override fun mediaSnapImage(hPlayer: Int, path: String, arg: Int): Int = record("mediaSnapImage($hPlayer, $path, $arg)", 0)
    override fun mediaStartRecord(hPlayer: Int, path: String, arg: Int): Int = record("mediaStartRecord($hPlayer, $path, $arg)", 0)
    override fun mediaStopRecord(hPlayer: Int, arg: Int): Int = record("mediaStopRecord($hPlayer, $arg)", 0)

    /** Never log credentials: passwords are masked before entering [calls]. */
    private fun <T> record(call: String, result: T): T {
        calls += call
        return result
    }
}

