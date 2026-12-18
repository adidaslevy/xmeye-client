package com.xmeye.client.transport

import android.view.Surface
import com.xmeye.client.domain.model.MinuteMap
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Who we are to a device: its serial number and the password it was set up with.
 *
 * [toString] is overridden because the generated one would print the password — and any `"$device"`
 * in a log line or error message would carry the credential out with it.
 */
data class DeviceCredentials(val serial: String, val password: String, val user: String = "admin") {
    override fun toString(): String = "DeviceCredentials(serial=$serial, user=$user, password=***)"
}

/** One camera on a device: its index (the number used in every per-channel query) and display name. */
data class Channel(val id: Int, val name: String)

/** Which days of [DayMask.month] hold recordings; day numbers are 1-based. */
data class DayMask(val month: YearMonth, val days: Set<Int>)

/** One contiguous recording file on the device. */
data class RecordingSegment(val channel: Int, val start: LocalDateTime, val end: LocalDateTime, val name: String)

/** Which of the device's two encoded streams to render. */
enum class PlaybackStream { MAIN, SUB }

/** A device connection. [login] must succeed before any other method; queries run against that device. */
interface Transport {
    /** Registers the device and verifies it answers, returning its channel list. */
    suspend fun login(device: DeviceCredentials): List<Channel>

    /** Which days of [month] have recordings. */
    suspend fun monthMask(month: YearMonth): DayMask

    /** Per-minute recording types of one [channel] on [day]. */
    suspend fun minuteMap(channel: Int, day: LocalDate): MinuteMap

    /** The recording files of one [channel] covering the whole of [day], ordered by start time. */
    suspend fun segments(channel: Int, day: LocalDate): List<RecordingSegment>

    /**
     * Starts rendering [channel]'s recordings from [startAt] into [surface]. Non-suspending on
     * purpose: the vendor starts playback synchronously and reports progress through events, which
     * the returned handle exposes.
     */
    fun openPlayback(channel: Int, day: LocalDate, startAt: LocalTime, surface: Surface, stream: PlaybackStream): PlaybackHandle
}

/** The live player of one channel: position reports, controls, and end-of-recording signal. */
interface PlaybackHandle {
    val channel: Int

    /** The position of the frame currently being rendered, or null until the first report. */
    val devicePosition: StateFlow<LocalDateTime?>

    /** Emits when the device reaches the end of the recording — and again if a seek-back plays there once more. */
    val ended: SharedFlow<Unit>

    suspend fun seekTo(t: LocalDateTime)

    suspend fun pause()

    suspend fun resume()

    /** Vendor scale: -2..2. */
    suspend fun setSpeed(speed: Int)

    /**
     * Asks the device to write the frame now being rendered into [path] as a JPEG. [path] is ours to
     * choose and ours to remove: the engine writes it whole itself, and the caller publishes it.
     */
    suspend fun snapshotTo(path: String)

    /**
     * Asks the device to start writing the stream into [path] as an mp4, until [recordStop]. Like
     * every control it is a live player's call: a re-open abandons the clip, it does not hand it on.
     */
    suspend fun recordStartTo(path: String)

    /** Closes the mp4 [recordStartTo] opened; the engine finishes writing the file on the way out. */
    suspend fun recordStop()

    suspend fun stop()
}

/** A device request failed. [errorCode] is the vendor's own code when there is one, 0 otherwise. */
class TransportException(val errorCode: Int, message: String) : Exception(message)
