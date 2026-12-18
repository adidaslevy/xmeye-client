package com.xmeye.client.transport.funsdk

import android.os.Message
import com.lib.MsgContent

/**
 * The seam between our code and the vendor's static [com.lib.FunSDK] JNI entry points.
 *
 * Every method maps 1:1 onto a vendor static (vendor name in the KDoc); argument order is the
 * vendor's, verified against `javap` of funsdk-bridge.jar. [FunSdkBridge] is the real
 * implementation; unit tests substitute a fake and never touch the vendor classes' behaviour.
 *
 * Returns follow the vendor's convention: a request id / handle on success, a negative error code
 * on immediate failure. Callbacks arrive later on the registered user's listener.
 */
interface FunSdkApi {

    /** [FunSDK.SysInitLocal]: initialise the vendor engine with our files dir for its caches. */
    fun initLocal(filesDir: String): Int

    /**
     * [FunSDK.RegUser]: register the single callback listener the vendor dispatches all
     * request replies and events to. Returns the hUser handle to pass to [removeUser] and to
     * every request method.
     */
    fun addUser(listener: (Message, MsgContent?) -> Unit): Int

    /** [FunSDK.UnRegUser]: drop a previously registered listener handle. */
    fun removeUser(hUser: Int)

    /** [FunSDK.DevCmdGeneral]: generic device command (OpCmd / OpUser style JSON payloads). */
    fun devCmdGeneral(
        hUser: Int,
        devId: String,
        cmdId: Int,
        name: String,
        arg1: Int,
        timeoutMs: Int,
        payload: ByteArray,
        arg2: Int,
        seq: Int,
    ): Int

    /** [FunSDK.DevFindFileByTime]: one shot, time-bounded search for recordings in a window. */
    fun devFindFileByTime(hUser: Int, devId: String, bytes: ByteArray, timeoutMs: Int, seq: Int): Int

    /** [FunSDK.DevFindFile]: two-phase recording search (query then results). */
    fun devFindFile(hUser: Int, devId: String, bytes: ByteArray, timeout1: Int, timeout2: Int, seq: Int): Int

    /**
     * [FunSDK.SysAddDevice]: bind a device to the account. Note the vendor takes the device id as
     * a `byte[]` (its own encoding), not a `String`.
     */
    fun sysAddDevice(hUser: Int, sn: ByteArray, user: String, pwd: String, seq: Int): Int

    /** [FunSDK.MediaNetRecordPlayByTime]: start playback by time into a Surface. */
    fun mediaNetRecordPlayByTime(hUser: Int, devId: String, bytes: ByteArray, surface: Any, streamType: Int): Int

    /** [FunSDK.MediaSeekToTime]: seek the player handle to a packed time. */
    fun mediaSeekToTime(hPlayer: Int, arg1: Int, packedTime: Int, arg2: Int): Int

    /** [FunSDK.MediaPause]: pause/resume the player handle. */
    fun mediaPause(hPlayer: Int, pause: Int, arg: Int): Int

    /** [FunSDK.MediaSetPlaySpeed]: set the player's playback rate. */
    fun mediaSetPlaySpeed(hPlayer: Int, speed: Int, arg: Int): Int

    /** [FunSDK.MediaStop]: stop and release the player handle. */
    fun mediaStop(hPlayer: Int): Int

    /** [FunSDK.MediaSnapImage]: ask the player to write the frame it renders into [path] as a JPEG. */
    fun mediaSnapImage(hPlayer: Int, path: String, arg: Int): Int

    /** [FunSDK.MediaStartRecord]: ask the player to start writing its stream into [path] as an mp4. */
    fun mediaStartRecord(hPlayer: Int, path: String, arg: Int): Int

    /** [FunSDK.MediaStopRecord]: close the mp4 [mediaStartRecord] opened on [hPlayer]. */
    fun mediaStopRecord(hPlayer: Int, arg: Int): Int

    /** [FunSDK.MediaSetPlayView]: bind a player handle to a rendering Surface for a channel. */
    fun mediaSetPlayView(hPlayer: Int, surface: Any, channel: Int): Int

    /** [FunSDK.DownloadRecordBImage]: fetch one by-time thumbnail to [path]. */
    fun downloadRecordBImage(hUser: Int, devId: String, channel: Int, secOfDay: Int, path: String, arg: Int, seq: Int): Int

    /** [FunSDK.ToTimeType]: pack a wall clock into the device's integer time base. */
    fun toTimeType(time: IntArray): Int
}
