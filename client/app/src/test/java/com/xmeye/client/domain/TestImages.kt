package com.xmeye.client.domain

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.colorspace.ColorSpace
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import com.xmeye.client.transport.funsdk.FunSdkApi
import java.io.File
import java.util.Base64

/** Shared stand-ins for thumbnails: the fake device and the images it decodes into. */

/** A real 1x1 JPEG — what the device actually writes is a JPEG, so the cache stores real ones. */
internal val ONE_BY_ONE_JPEG: ByteArray = Base64.getDecoder().decode(
    "/9j/4AAQSkZJRgABAQAASABIAAD/4QBMRXhpZgAATU0AKgAAAAgAAYdpAAQAAAABAAAAGgAAAAAAA6ABAAMAAAABAAEA" +
        "AKACAAQAAAABAAAAAaADAAQAAAABAAAAAQAAAAD/7QA4UGhvdG9zaG9wIDMuMAA4QklNBAQAAAAAAAA4QklNBCUA" +
        "AAAAABDUHYzZjwCyBOmACZjs+EJ+/8AAEQgAAQABAwEiAAIRAQMRAf/EAB8AAAEFAQEBAQEBAAAAAAAAAAABAgME" +
        "BQYHCAkKC//EALUQAAIBAwMCBAMFBQQEAAABfQECAwAEEQUSITFBBhNRYQcicRQygZGhCCNCscEVUtHwJDNicoIJ" +
        "ChYXGBkaJSYnKCkqNDU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3eHl6g4SFhoeIiYqSk5SVlpeY" +
        "mZqio6Slpqeoqaqys7S1tre4ubrCw8TFxsfIycrS09TV1tfY2drh4uPk5ebn6Onq8fLz9PX29/j5+v/EAB8BAAMB" +
        "AQEBAQEBAQEAAAAAAAABAgMEBQYHCAkKC//EALURAAIBAwMCBAMFBQQEAAABfQECAwAEEQUSITFBBhNRYQcicRQy" +
        "gZGhCCNCscEVUtHwJDNicoIJChYXGBkaJSYnKCkqNDU2Nzg5OkNERUZHSElKU1RVVldYWVpjZGVmZ2hpanN0dXZ3" +
        "eHl6g4SFhoeIiYqSk5SVlpeYmZqio6Slpqeoqaqys7S1tre4ubrCw8TFxsfIycrS09TV1tfY2drh4uPk5ebn6Onq" +
        "8fLz9PX29/j5+v/bAEMAAgICAgICAwICAwUDAwMFBgUFBQUGCAYGBgYGCAoICAgICAgKCgoKCgoKCgwMDAwMDA4O" +
        "Dg4ODw8PDw8PD//bAEMBAgICBAQEBwQEBxALCQsQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ" +
        "EBAQEBAQEBAQEP/dAAQAAf/aAAwDAQACEQMRAD8AKKKKAP/Z",
)

/**
 * The decode step's product, standing in for a real decoded bitmap: it carries the bytes it was
 * decoded from, so images served by different tiers (memory, disk) can be compared by content.
 * [ImageBitmap] is an interface in compose-ui-graphics, so no android.graphics is needed for one.
 */
internal class FakeImage(val bytes: ByteArray) : ImageBitmap {
    override val width: Int get() = 1
    override val height: Int get() = 1
    override val colorSpace: ColorSpace get() = ColorSpaces.Srgb
    override val hasAlpha: Boolean get() = false
    override val config: ImageBitmapConfig get() = ImageBitmapConfig.Argb8888

    override fun readPixels(
        buffer: IntArray,
        startX: Int,
        startY: Int,
        width: Int,
        height: Int,
        bufferOffset: Int,
        stride: Int,
    ) = Unit

    override fun prepareToDraw() = Unit

    override fun equals(other: Any?): Boolean = other is FakeImage && other.bytes.contentEquals(bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
    override fun toString(): String = "FakeImage(${bytes.size} bytes)"
}

/**
 * The device the thumbnail tests speak to: it records every brief-image download and writes the JPEG
 * the real vendor engine writes — immediately, or only when the test decides the device has answered.
 */
internal class ThumbApi : FunSdkApi {

    /** One `DownloadRecordBImage` the cache issued. [answered] says whether the JPEG was written. */
    class Download(val channel: Int, val secOfDay: Int, val path: String, val seq: Int, val answered: Boolean)

    val downloads = mutableListOf<Download>()

    /** When negative, the vendor call is refused outright — the immediate-failure convention. */
    var errorCode = 0

    /** When false, the JPEG arrives only when the test writes it — the device's own arrival lag. */
    var answersOnCall = true

    override fun downloadRecordBImage(
        hUser: Int,
        devId: String,
        channel: Int,
        secOfDay: Int,
        path: String,
        arg: Int,
        seq: Int,
    ): Int {
        val answered = errorCode >= 0 && answersOnCall
        downloads += Download(channel, secOfDay, path, seq, answered)
        if (errorCode < 0) return errorCode
        if (answered) write(path)
        return seq
    }

    /** The JPEG the device was always going to write for the download that is still outstanding. */
    fun writeLast() = write(downloads.last().path)

    /** The same file, mid-write: everything but the JPEG's end-of-image marker. */
    fun writePartialLast() {
        File(downloads.last().path).writeBytes(ONE_BY_ONE_JPEG.copyOf(ONE_BY_ONE_JPEG.size - 2))
    }

    private fun write(path: String) {
        File(path).writeBytes(ONE_BY_ONE_JPEG)
    }

    override fun initLocal(filesDir: String): Int = error("not used by the thumbnail tests")
    override fun addUser(listener: (android.os.Message, com.lib.MsgContent?) -> Unit): Int =
        error("not used by the thumbnail tests")
    override fun removeUser(hUser: Int) = error("not used by the thumbnail tests")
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
    ): Int = error("not used by the thumbnail tests")
    override fun devFindFileByTime(hUser: Int, devId: String, bytes: ByteArray, timeoutMs: Int, seq: Int): Int =
        error("not used by the thumbnail tests")
    override fun devFindFile(hUser: Int, devId: String, bytes: ByteArray, timeout1: Int, timeout2: Int, seq: Int): Int =
        error("not used by the thumbnail tests")
    override fun sysAddDevice(hUser: Int, sn: ByteArray, user: String, pwd: String, seq: Int): Int =
        error("not used by the thumbnail tests")
    override fun mediaNetRecordPlayByTime(hUser: Int, devId: String, bytes: ByteArray, surface: Any, streamType: Int): Int =
        error("not used by the thumbnail tests")
    override fun mediaSeekToTime(hPlayer: Int, arg1: Int, packedTime: Int, arg2: Int): Int =
        error("not used by the thumbnail tests")
    override fun mediaPause(hPlayer: Int, pause: Int, arg: Int): Int = error("not used by the thumbnail tests")
    override fun mediaSetPlaySpeed(hPlayer: Int, speed: Int, arg: Int): Int = error("not used by the thumbnail tests")
    override fun mediaStop(hPlayer: Int): Int = error("not used by the thumbnail tests")
    override fun mediaSetPlayView(hPlayer: Int, surface: Any, channel: Int): Int = error("not used by the thumbnail tests")
    override fun toTimeType(time: IntArray): Int = error("not used by the thumbnail tests")
    override fun mediaSnapImage(hPlayer: Int, path: String, arg: Int): Int = error("not used by the thumbnail tests")
    override fun mediaStartRecord(hPlayer: Int, path: String, arg: Int): Int = error("not used by the thumbnail tests")
    override fun mediaStopRecord(hPlayer: Int, arg: Int): Int = error("not used by the thumbnail tests")
}
