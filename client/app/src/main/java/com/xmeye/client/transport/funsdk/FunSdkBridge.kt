package com.xmeye.client.transport.funsdk

import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import com.lib.FunSDK
import com.lib.IFunSDKResult
import com.lib.MsgContent
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * The real [FunSdkApi]: pure delegation to the vendor's static [FunSDK] entry points, with no
 * branching of our own.
 *
 * The one structural concern is [addUser]: [FunSDK.RegUser] must be called from a thread with a
 * Looper, because the vendor posts every later callback to it (their own code ran one
 * HandlerThread per controller). This bridge owns that thread; request methods stay on the
 * caller's thread since the JNI calls are plain native invocations.
 *
 * Untestable by design — this class only exists at the edge of the app and is never constructed in
 * unit tests, which substitute a fake [FunSdkApi].
 */
class FunSdkBridge : FunSdkApi {

    private val looperThread = HandlerThread(THREAD_NAME).apply { start() }
    private val handler = Handler(looperThread.looper)

    override fun initLocal(filesDir: String): Int = FunSDK.SysInitLocal(filesDir)

    override fun addUser(listener: (Message, MsgContent?) -> Unit): Int {
        val hUser = CompletableFuture<Int>()
        handler.post {
            hUser.complete(
                FunSDK.RegUser(
                    object : IFunSDKResult {
                        override fun OnFunSDKResult(msg: Message, content: MsgContent?): Int {
                            listener(msg, content)
                            return HANDLED
                        }
                    },
                ),
            )
        }
        // RegUser is a local registration and answers immediately; if it doesn't, the pump thread
        // is gone (shutdown ran, or the Looper died) and waiting forever would just hang the caller.
        return try {
            hUser.get(REGUSER_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            throw IllegalStateException(
                "FunSDK.RegUser did not return within ${REGUSER_TIMEOUT_MS}ms — is the '$THREAD_NAME' Looper thread alive?",
                e,
            )
        }
    }

    override fun removeUser(hUser: Int) = FunSDK.UnRegUser(hUser)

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
    ): Int = FunSDK.DevCmdGeneral(hUser, devId, cmdId, name, arg1, timeoutMs, payload, arg2, seq)

    override fun devFindFileByTime(hUser: Int, devId: String, bytes: ByteArray, timeoutMs: Int, seq: Int): Int =
        FunSDK.DevFindFileByTime(hUser, devId, bytes, timeoutMs, seq)

    override fun devFindFile(hUser: Int, devId: String, bytes: ByteArray, timeout1: Int, timeout2: Int, seq: Int): Int =
        FunSDK.DevFindFile(hUser, devId, bytes, timeout1, timeout2, seq)

    override fun sysAddDevice(hUser: Int, sn: ByteArray, user: String, pwd: String, seq: Int): Int =
        FunSDK.SysAddDevice(hUser, sn, user, pwd, seq)

    override fun mediaNetRecordPlayByTime(hUser: Int, devId: String, bytes: ByteArray, surface: Any, streamType: Int): Int =
        FunSDK.MediaNetRecordPlayByTime(hUser, devId, bytes, surface, streamType)

    override fun mediaSeekToTime(hPlayer: Int, arg1: Int, packedTime: Int, arg2: Int): Int =
        FunSDK.MediaSeekToTime(hPlayer, arg1, packedTime, arg2)

    override fun mediaPause(hPlayer: Int, pause: Int, arg: Int): Int =
        FunSDK.MediaPause(hPlayer, pause, arg)

    override fun mediaSetPlaySpeed(hPlayer: Int, speed: Int, arg: Int): Int =
        FunSDK.MediaSetPlaySpeed(hPlayer, speed, arg)

    override fun mediaStop(hPlayer: Int): Int = FunSDK.MediaStop(hPlayer)

    override fun mediaSnapImage(hPlayer: Int, path: String, arg: Int): Int =
        FunSDK.MediaSnapImage(hPlayer, path, arg)

    override fun mediaStartRecord(hPlayer: Int, path: String, arg: Int): Int =
        FunSDK.MediaStartRecord(hPlayer, path, arg)

    override fun mediaStopRecord(hPlayer: Int, arg: Int): Int = FunSDK.MediaStopRecord(hPlayer, arg)

    override fun mediaSetPlayView(hPlayer: Int, surface: Any, channel: Int): Int =
        FunSDK.MediaSetPlayView(hPlayer, surface, channel)

    override fun downloadRecordBImage(hUser: Int, devId: String, channel: Int, secOfDay: Int, path: String, arg: Int, seq: Int): Int =
        FunSDK.DownloadRecordBImage(hUser, devId, channel, secOfDay, path, arg, seq)

    override fun toTimeType(time: IntArray): Int = FunSDK.ToTimeType(time)

    /** Releases the Looper thread. The vendor engine itself keeps running until the process dies. */
    fun shutdown() {
        looperThread.quitSafely()
    }

    private companion object {
        const val THREAD_NAME = "funsdk-pump"
        const val HANDLED = 0
        const val REGUSER_TIMEOUT_MS = 5_000L
    }
}
