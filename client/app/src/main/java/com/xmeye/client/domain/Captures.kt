package com.xmeye.client.domain

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What a capture *is* to the code that names it, files it, and can tell it is finished: the media
 * type the user's gallery records it under, the directory of that gallery it belongs in, and the
 * file name suffix the vendor engine writes.
 */
enum class CaptureKind(val mime: String, val directory: String, val extension: String, val title: String) {
    /** One frame, as the vendor's own snapshot path writes it: a JPEG. */
    SNAPSHOT("image/jpeg", "Pictures/Xmeye", "jpg", "Snapshot"),

    /** The stream, from the toggle's start to its stop, as the vendor's clip path writes it: an mp4. */
    CLIP("video/mp4", "Movies/Xmeye", "mp4", "Clip"),
}

/**
 * The publishing step of a capture, injected because the real one is [android.provider.MediaStore]
 * — which does not exist on the JVM, the same reason [ThumbCache] injects its decode step. The
 * production implementation is `MediaStoreCaptureSaver`; unit tests record the bytes instead.
 */
fun interface CaptureSaver {

    /**
     * Files [bytes] away as a [kind] capture and returns where the user finds it, as text (the
     * content `Uri`'s string in production). A failure throws; the caller owns the message.
     */
    suspend fun save(kind: CaptureKind, bytes: ByteArray): String
}

/**
 * The scratch half of a capture: the file the vendor engine writes into, the wait for it to be
 * *finished*, and the hand-over to a [CaptureSaver].
 *
 * **The engine writes the file, and it tells nobody.** `MediaSnapImage`/`MediaStartRecord` take an
 * absolute path and write it themselves — the vendor's own app builds one (`I5/b.java:680`, `:870`)
 * and then waits for the engine's callback. Rather than key on a vendor message the playback handle
 * deliberately does not wait for, this class watches the file: a capture is done when its bytes say
 * so — a JPEG ends in its end-of-image marker, exactly the completeness rule
 * [ThumbCache] applies to brief images — and an mp4 when its size has stopped growing across one
 * poll (the muxer's own close is the only thing that stops it growing). Nothing arrives within
 * [ARRIVAL_TIMEOUT], [publish] answers null: a device that never wrote is a capture that did not
 * happen, not one worth waiting for.
 *
 * The scratch files live in [workDir] — the app's own `cacheDir`, the one place the engine is
 * guaranteed to be able to write without storage permissions — and are the caller's to remove:
 * [discard] does it, whether the capture published or not.
 */
class Captures(
    private val workDir: Path,
    private val saver: CaptureSaver,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    /** Uniqueness past the second the stamp formats: two captures in the same second do not collide. */
    private val sequence = AtomicInteger()

    /**
     * A fresh absolute path for the engine to write [kind] into — the directory created, the name
     * carrying the kind's extension so the vendor's own writer picks the right container — or null
     * when the directory could not be made: a capture nobody has room for is one that did not
     * happen, and it is the asker's turn to say so.
     */
    suspend fun newFile(kind: CaptureKind): Path? = withContext(ioDispatcher) {
        try {
            Files.createDirectories(workDir)
            workDir.resolve("${kind.title.uppercase()}-${STAMP.format(LocalDateTime.now())}-${sequence.incrementAndGet()}.${kind.extension}")
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }
    }

    /**
     * Waits for the engine to finish writing [file] and hands its bytes to the saver, answering
     * where it was published — or null when the engine never produced a finished [kind] inside the
     * ceiling, or the saver refused. The scratch file stays either way: [discard] is the caller's.
     */
    suspend fun publish(file: Path, kind: CaptureKind): String? {
        val bytes = awaitFinished(file, kind) ?: return null
        return try {
            saver.save(kind, bytes)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }
    }

    /** The scratch file is ours and temporary: it goes away whatever became of the capture. */
    suspend fun discard(file: Path) = withContext(ioDispatcher) {
        runCatching { Files.deleteIfExists(file) }
        Unit
    }

    /**
     * [file]'s finished bytes, or null if it never got there. Size and the JPEG's tail are the
     * observers; the mp4's bytes are read once, at the end, because a clip can be megabytes and
     * polling it byte-for-byte would be a copy per poll.
     */
    private suspend fun awaitFinished(file: Path, kind: CaptureKind): ByteArray? =
        withTimeoutOrNull(ARRIVAL_TIMEOUT) {
            var lastSize = NO_FILE
            while (true) {
                val size = sizeOf(file)
                val finished = when (kind) {
                    CaptureKind.SNAPSHOT -> size > 0 && endsWithJpegMarker(file)
                    CaptureKind.CLIP -> size > 0 && size == lastSize
                }
                if (finished) break
                lastSize = size
                delay(POLL_INTERVAL)
            }
            read(file)
        }

    /** [file]'s size, or [NO_FILE] when it is not there yet — the engine may not have opened it. */
    private suspend fun sizeOf(file: Path): Long = withContext(ioDispatcher) {
        runCatching { Files.size(file) }.getOrDefault(NO_FILE)
    }

    /** [file]'s bytes, or null when reading it failed — an unreadable capture is not a capture. */
    private suspend fun read(file: Path): ByteArray? = withContext(ioDispatcher) {
        runCatching { Files.readAllBytes(file) }.getOrNull()
    }

    /**
     * The last two bytes of a complete JPEG: the end-of-image marker. A file that merely exists is
     * not a snapshot — the engine is still writing it, and a half-written JPEG in the gallery is
     * worse than no snapshot at all. Only the tail is read, because this runs every poll: the
     * snapshot itself is read whole once, at the end, by [read].
     */
    private suspend fun endsWithJpegMarker(file: Path): Boolean = withContext(ioDispatcher) {
        try {
            FileChannel.open(file, StandardOpenOption.READ).use { channel ->
                val size = channel.size()
                if (size < 2) return@use false
                val tail = ByteBuffer.allocate(2)
                channel.read(tail, size - 2)
                tail.array()[0] == JPEG_END.first && tail.array()[1] == JPEG_END.second
            }
        } catch (failure: Exception) {
            false // no file yet, or one the engine is still creating — never a finished JPEG
        }
    }

    companion object {
        /** How long the engine may take to finish writing before the capture is called a failure. */
        internal val ARRIVAL_TIMEOUT = 8.seconds

        /** How often the file is checked while waiting — the capture button's latency, at worst. */
        internal val POLL_INTERVAL = 50.milliseconds

        /** What [sizeOf] answers when there is no file yet. */
        const val NO_FILE = -1L

        /** The last two bytes of any complete JPEG, as [ThumbCache] reads them. */
        val JPEG_END = 0xFF.toByte() to 0xD9.toByte()

        /** `20261218-143022`: the stamp that keeps two captures of one kind readable apart. */
        val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}
