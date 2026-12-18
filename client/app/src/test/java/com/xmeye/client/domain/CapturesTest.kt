package com.xmeye.client.domain

import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The scratch half of a capture: what the engine's file has to look like before it is worth
 * publishing, and what happens when it never gets there.
 *
 * The "engine" is the test itself writing bytes into the path [Captures.newFile] handed back, on the
 * scheduler's own turns — the same stand-in the thumb tests use for the device's arrival lag. The
 * saver is a recorder: whatever reaches it is what the capture published.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CapturesTest {

    @get:Rule val tempFolder = TemporaryFolder()

    private val saved = mutableListOf<Pair<CaptureKind, ByteArray>>()
    private val saver = CaptureSaver { kind, bytes ->
        saved += kind to bytes
        "content://saved/${saved.lastIndex}"
    }

    /** One poll of the capture watcher, on virtual time. */
    private val poll = Captures.POLL_INTERVAL

    private val workDir: Path get() = tempFolder.root.toPath()

    private fun TestScope.captures() = Captures(workDir, saver, StandardTestDispatcher(testScheduler))

    /** The publish that runs beside the test, whose answer the test can wait for. */
    private fun TestScope.publishing(captures: Captures, file: Path, kind: CaptureKind): Deferred<String?> =
        async { captures.publish(file, kind) }

    @Test
    fun aSnapshotPublishesOnlyOnceItsJpegIsComplete() = runTest {
        val captures = captures()
        val file = captures.newFile(CaptureKind.SNAPSHOT)!!
        val publishing = publishing(captures, file, CaptureKind.SNAPSHOT)
        runCurrent()

        Files.write(file, ONE_BY_ONE_JPEG.copyOf(ONE_BY_ONE_JPEG.size - 2)) // mid-write: no end marker
        advanceTimeBy(poll * 3)
        runCurrent()
        assertTrue("a half-written JPEG is not a snapshot: the engine is still writing it", saved.isEmpty())

        Files.write(file, ONE_BY_ONE_JPEG) // the engine's last bytes land
        advanceTimeBy(poll)
        runCurrent()

        assertEquals(CaptureKind.SNAPSHOT, saved.single().first)
        assertTrue("the published bytes are the whole file", saved.single().second.contentEquals(ONE_BY_ONE_JPEG))
        assertEquals("content://saved/0", publishing.await())
    }

    @Test
    fun aSnapshotThatNeverCompletesAnswersNullAndSavesNothing() = runTest {
        val captures = captures()
        val file = captures.newFile(CaptureKind.SNAPSHOT)!!
        Files.write(file, ONE_BY_ONE_JPEG.copyOf(3)) // the engine opened the file and stalled there

        val publishing = publishing(captures, file, CaptureKind.SNAPSHOT)
        advanceTimeBy(Captures.ARRIVAL_TIMEOUT)
        runCurrent()

        assertNull("a device that never finished writing is a capture that did not happen", publishing.await())
        assertTrue("nothing was published either way", saved.isEmpty())
    }

    @Test
    fun aClipPublishesOnceItsSizeStopsGrowing() = runTest {
        val captures = captures()
        val file = captures.newFile(CaptureKind.CLIP)!!
        val publishing = publishing(captures, file, CaptureKind.CLIP)
        runCurrent() // the first poll: the muxer has not opened the file yet

        Files.write(file, byteArrayOf(1, 2, 3)) // the muxer opened the clip and is writing it
        advanceTimeBy(poll)
        runCurrent()
        assertTrue("a first sighting is not a finished clip: it has to hold still", saved.isEmpty())

        advanceTimeBy(poll) // one whole poll with no new bytes: the engine closed it
        runCurrent()

        assertEquals(CaptureKind.CLIP, saved.singleOrNull()?.first)
        assertEquals("the published bytes are the whole clip", 3, saved.single().second.size)
        assertEquals("content://saved/0", publishing.await())
    }

    @Test
    fun aClipThatGrowsThroughTheWholeCeilingAnswersNull() = runTest {
        val captures = captures()
        val file = captures.newFile(CaptureKind.CLIP)!!
        Files.write(file, byteArrayOf(1)) // the muxer's first frame

        val publishing = publishing(captures, file, CaptureKind.CLIP)
        // The muxer never stops writing: every poll finds a bigger file than the one before it.
        repeat((Captures.ARRIVAL_TIMEOUT / poll).toInt() + 2) {
            Files.write(file, Files.readAllBytes(file) + byteArrayOf(1))
            advanceTimeBy(poll)
        }
        runCurrent()

        assertNull("a clip that never closed is not a clip to publish", publishing.await())
        assertTrue(saved.isEmpty())
    }

    @Test
    fun aSaverThatRefusesAnswersNull() = runTest {
        val refusing = Captures(workDir, { _, _ -> error("media store refused") }, StandardTestDispatcher(testScheduler))
        val file = refusing.newFile(CaptureKind.SNAPSHOT)!!
        Files.write(file, ONE_BY_ONE_JPEG)

        assertEquals(null, refusing.publish(file, CaptureKind.SNAPSHOT))
    }

    @Test
    fun theScratchFilesAreFreshAndNamedAfterTheirKind() = runTest {
        val captures = captures()

        val snapshot = captures.newFile(CaptureKind.SNAPSHOT)!!
        val clip = captures.newFile(CaptureKind.CLIP)!!

        assertTrue("the engine needs the directory to exist", Files.isDirectory(workDir))
        assertTrue("the engine picks its container from the name's extension", snapshot.fileName.toString().endsWith(".jpg"))
        assertTrue(clip.fileName.toString().endsWith(".mp4"))
        assertFalse("two captures must never write into one file", snapshot == clip)
    }

    @Test
    fun discardRemovesTheScratchFileWhateverBecameOfTheCapture() = runTest {
        val captures = captures()
        val published = captures.newFile(CaptureKind.SNAPSHOT)!!
        val abandoned = captures.newFile(CaptureKind.CLIP)!!
        Files.write(published, ONE_BY_ONE_JPEG)
        Files.write(abandoned, byteArrayOf(1))

        captures.discard(published)
        captures.discard(abandoned)

        assertTrue("a published capture keeps its bytes in the gallery, not in the cache", Files.notExists(published))
        assertTrue("an abandoned clip leaves nothing either", Files.notExists(abandoned))
    }

    @Test
    fun aScratchDirectoryThatCannotBeMadeAnswersNull() = runTest {
        // A file where the captures directory belongs: nothing can be created through it.
        val blocked = Files.createFile(workDir.resolve("not-a-directory"))
        val captures = Captures(blocked, saver, StandardTestDispatcher(testScheduler))

        assertEquals(null, captures.newFile(CaptureKind.SNAPSHOT))
        assertTrue("and nothing was asked of the saver", saved.isEmpty())
    }
}
