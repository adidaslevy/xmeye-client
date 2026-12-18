package com.xmeye.client.transport.funsdk

import android.os.Message
import com.lib.MsgContent
import com.xmeye.client.domain.model.PackedTime
import com.xmeye.client.domain.model.PlayInfoParser
import com.xmeye.client.domain.model.TimePacker
import com.xmeye.client.transport.PlaybackHandle
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.transport.TransportException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/**
 * The live player of one channel — what the vendor's own app builds one of per playback cell.
 *
 * The handle owns its hUser ([FunSdkApi.addUser]) and starts playback with it, because the vendor
 * attributes every media message to the user the player was started with: ON_PLAY_INFO carries no
 * channel number, only the frame's timestamp. That is also why it bypasses [FunSdkMessagePump] —
 * the pump correlates by seq, and media messages carry no seq of ours to wait on (see [seekTo]).
 *
 * The start call happens in the constructor: [com.xmeye.client.transport.Transport.openPlayback] is
 * deliberately non-suspending, and it must carry this handle's freshly registered hUser, so it
 * cannot precede construction. A device that refuses it fails loudly ([TransportException]) and the
 * just-registered listener is released — whether the call refuses (negative return) or explodes.
 *
 * Control calls report the vendor's immediate negative returns but do not wait for their result
 * messages (START_PLAY 5501 / SEEK_TO_TIME 5511): the vendor's own app never waits for them, and no
 * device has confirmed it answers them at all — blocking on an unconfirmed callback would turn
 * every working seek into an error. The T4 spike can revisit; ON_PLAY_INFO and ON_PLAY_END are the
 * events the UI consumes either way.
 *
 * `surface` is the seam's `Any` (as in [FunSdkApi]) so JVM tests can stand in for the vendor's
 * `Surface`.
 */
class FunSdkPlaybackHandle(
    private val api: FunSdkApi,
    private val devId: String,
    override val channel: Int,
    day: LocalDate,
    startAt: LocalTime,
    surface: Any,
    stream: PlaybackStream,
    packer: TimePacker,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : PlaybackHandle {

    private val hUser = api.addUser(::onDeviceMessage)
    private val hPlayer: Int
    private val stopped = AtomicBoolean(false)

    /** Midnight in the device's time base plus seconds of day; the packing JNI runs on [ioDispatcher]. */
    private val packedTime = PackedTime(packer)

    private val positionFlow = MutableStateFlow<LocalDateTime?>(null)
    override val devicePosition: StateFlow<LocalDateTime?> = positionFlow

    private val endedFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val ended: SharedFlow<Unit> = endedFlow

    init {
        // The vendor's own fill (notes/playback-protocol.md §4): FINDINFO opens the day at the
        // requested time and runs to its end, then MediaNetRecordPlayByTime starts the player.
        val request = Structs.findInfoRequest(channel, day.atTime(startAt), day.atTime(END_OF_DAY))
        val started = try {
            api.mediaNetRecordPlayByTime(hUser, devId, request, surface, streamType(stream))
        } catch (failure: Throwable) {
            // No exit from here may leave the listener registered (rethrow included), or a device
            // would keep delivering this cell's events for a player that never existed.
            api.removeUser(hUser)
            throw failure
        }
        hPlayer = started
        if (hPlayer < 0) {
            api.removeUser(hUser)
            throw TransportException(hPlayer, "playback ch$channel: FunSDK rejected the start with error $hPlayer")
        }
    }

    override suspend fun seekTo(t: LocalDateTime) {
        control("seek ch$channel") { api.mediaSeekToTime(hPlayer, UNUSED, packedTime.pack(t), UNUSED) }
    }

    override suspend fun pause() {
        control("pause ch$channel") { api.mediaPause(hPlayer, PAUSE, UNUSED) }
    }

    override suspend fun resume() {
        control("resume ch$channel") { api.mediaPause(hPlayer, RESUME, UNUSED) }
    }

    /** [speed] is the vendor's scale, -2..2 (the device renders it as 4x/2x/1x). */
    override suspend fun setSpeed(speed: Int) {
        require(speed in SPEED_MIN..SPEED_MAX) { "speed must be in $SPEED_MIN..$SPEED_MAX, was $speed" }
        control("speed ch$channel") { api.mediaSetPlaySpeed(hPlayer, speed, UNUSED) }
    }

    /** The vendor's own call sites pass `0` in every capture's trailing argument (`I5/b.java:680/870/956`). */
    override suspend fun snapshotTo(path: String) {
        control("snapshot ch$channel") { api.mediaSnapImage(hPlayer, path, UNUSED) }
    }

    override suspend fun recordStartTo(path: String) {
        control("record start ch$channel") { api.mediaStartRecord(hPlayer, path, UNUSED) }
    }

    override suspend fun recordStop() {
        // The vendor's own toggle passes `0` to keep the file and `1` to have the engine delete it
        // (I5/b.java:974) — ours is always written, then published or discarded by the caller.
        control("record stop ch$channel") { api.mediaStopRecord(hPlayer, KEEP_FILE) }
    }

    /**
     * Stops the player and drops this handle's listener, so a stopped cell reports nothing.
     * Idempotent. Both steps run non-cancellably: a caller cancelled mid-stop must not skip them
     * (the `stopped` flag above would then make the retry a no-op and the hUser would leak), and
     * the release happens even if [FunSdkApi.mediaStop] throws.
     */
    override suspend fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        withContext(NonCancellable + ioDispatcher) {
            val result = try {
                api.mediaStop(hPlayer)
            } finally {
                api.removeUser(hUser)
            }
            if (result < 0) {
                throw TransportException(result, "stop ch$channel: FunSDK rejected it with error $result")
            }
        }
    }

    /**
     * One vendor control call, run off the caller's thread; a negative return is a transport fault.
     * A stopped handle has no player to address, so its controls become no-ops — but that guard
     * closes the stop-vs-control race only when dispatch is serialized per cell, which is the T9
     * coordinator's contract. A control that genuinely interleaves with [stop] can still reach the
     * vendor on a released player; the guard narrows the window, it does not remove it.
     */
    private suspend fun control(operation: String, call: () -> Int) {
        if (stopped.get()) return
        val result = withContext(ioDispatcher) { call() }
        if (result < 0) {
            throw TransportException(result, "$operation: FunSDK rejected it with error $result")
        }
    }

    /**
     * The vendor's callback, on its own thread. Everything here is a thread-safe, non-suspending
     * state write: a position report is one parse, an end is one emission.
     */
    private fun onDeviceMessage(msg: Message, content: MsgContent?) {
        when (msg.what) {
            MSG_ON_PLAY_INFO ->
                // arg1 carries the device's error codes (-11301 and friends) when a report is bad.
                if (msg.arg1 >= 0) {
                    PlayInfoParser.parse(content?.str.orEmpty())?.let { positionFlow.value = it }
                }
            MSG_ON_PLAY_END -> endedFlow.tryEmit(Unit) // it recurs if playback reaches the end again
        }
    }

    /** `SDKCONST.ESDCardPlayBackStreamType`: MAIN = 0, SUB = 1. */
    private fun streamType(stream: PlaybackStream): Int = when (stream) {
        PlaybackStream.MAIN -> STREAM_MAIN
        PlaybackStream.SUB -> STREAM_SUB
    }

    private companion object {
        const val MSG_ON_PLAY_INFO = 5508 // EUIMSG.ON_PLAY_INFO
        const val MSG_ON_PLAY_END = 5509 // EUIMSG.ON_PLAY_END

        const val PAUSE = 1 // vendor: MediaPause(hPlayer, 1|0, 0)
        const val RESUME = 0
        const val UNUSED = 0 // the vendor's seek/pause/speed calls carry two padding ints
        const val SPEED_MIN = -2
        const val SPEED_MAX = 2
        const val STREAM_MAIN = 0 // SDKCONST.ESDCardPlayBackStreamType
        const val STREAM_SUB = 1

        /** MediaStopRecord's "keep what was written" — its other value tells the engine to delete. */
        const val KEEP_FILE = 0

        val END_OF_DAY = LocalTime.of(23, 59, 59)
    }
}
