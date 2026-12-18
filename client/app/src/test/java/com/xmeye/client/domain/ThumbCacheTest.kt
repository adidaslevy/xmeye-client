package com.xmeye.client.domain

import androidx.compose.ui.graphics.ImageBitmap
import com.xmeye.client.transport.funsdk.FunSdkApi
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDate
import java.time.LocalTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private const val H_USER = 7
private const val DEV_ID = "XR30C0FAKE0001"
private const val CHANNEL = 2
private const val OTHER_CHANNEL = 3
private val TEN_OCLOCK = LocalTime.of(10, 0)

/** The day the cache plays at first, and the one a calendar tap moves it to. */
private val TODAY = LocalDate.of(2026, 12, 15)
private val TOMORROW = TODAY.plusDays(1)

/** Every file directly inside [dir] — the JPEGs a flush must not leave behind. */
private fun regularFiles(dir: Path): List<Path> =
    Files.list(dir).use { paths -> paths.filter(Files::isRegularFile).toList() }

/** The pinned memory-tier size: one more fetch than that must push the oldest image out. */
private const val LRU_CAPACITY = 200

/**
 * The thumbnail cache's three tiers and its two guards, on virtual time:
 *
 * - a second ask for a second already fetched costs no device call (memory tier);
 * - two asks for the same second that race each other cost one device call (in-flight dedup);
 * - [LRU_CAPACITY] + 1 images push the oldest out of memory (the LRU pin);
 * - `frames` returns evenly spaced, sorted, image-bearing pairs (the AI seam);
 * - firmware the spike proves unable to serve brief images answers nothing and asks nothing;
 * - a fetch the device refused is not an answer: the next ask tries again;
 * - a fresh cache over a used directory serves from disk without the device (the disk tier).
 *
 * The device here is [FakeThumbApi]: it writes the JPEG the real vendor engine writes, immediately
 * or — for the arrival race — whenever the test decides to.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ThumbCacheTest {

    @get:Rule val dir = TemporaryFolder()

    private val api = ThumbApi()

    private fun TestScope.cache(
        supported: Boolean = true,
        cacheDir: Path = dir.newFolder().toPath(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        api: ThumbApi = this@ThumbCacheTest.api,
        decode: (ByteArray) -> ImageBitmap? = ::FakeImage,
    ): ThumbCache = ThumbCache(
        api = api,
        hUser = H_USER,
        devId = DEV_ID,
        cacheDir = cacheDir,
        scope = backgroundScope,
        ioDispatcher = ioDispatcher,
        decode = decode,
        briefImagesSupported = supported,
    )

    @Test
    fun aDayChangedSecondIsRefetchedNotServed() = runTest {
        val cacheDir = dir.newFolder().toPath()
        val cache = cache(cacheDir = cacheDir)

        cache.frame(CHANNEL, TEN_OCLOCK) // the playing day's brief image, in memory and on disk
        assertEquals(1, api.downloads.size)

        cache.onPlaybackDayChanged(TOMORROW)

        assertEquals("the flush empties the memory tier", emptySet<Int>(), cache.residentSeconds(CHANNEL))
        assertEquals(
            "and deletes the day's files: a file is keyed by second-of-day alone, so keeping it " +
                "would serve yesterday's picture for tomorrow's same second",
            emptyList<Path>(),
            regularFiles(cacheDir),
        )

        cache.frame(CHANNEL, TEN_OCLOCK)
        assertEquals(
            "the same second of another day is a different picture, so it is asked for again",
            2,
            api.downloads.size,
        )
    }

    @Test
    fun aFlushAnswersDownloadsStillRunningAndFilesNothingForThem() = runTest {
        api.answersOnCall = false // the device is slow: the download parks in its arrival wait
        val cache = cache()
        val leader = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        val joiner = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        assertEquals(1, api.downloads.size)

        cache.onPlaybackDayChanged(TOMORROW)

        assertNull(
            "a twin parked on the day just left is answered at once — not held for a download " +
                "whose picture nobody is showing any more",
            joiner.await(),
        )

        api.writeLast() // the device answers the old day's download, late
        advanceTimeBy(50.milliseconds) // the leader's poll sees the complete JPEG and decodes it
        runCurrent()
        assertTrue("precondition: the late download did answer", leader.isCompleted)
        assertEquals(
            "but its answer must not be filed in the new day's memory tier",
            emptySet<Int>(),
            cache.residentSeconds(CHANNEL),
        )
        cache.frame(CHANNEL, TEN_OCLOCK)
        assertEquals("so the new day's ask for that second is a fresh download", 2, api.downloads.size)
    }

    @Test
    fun aFrameInsideTheFlushsSweepWindowCannotReadTheOldDaysFile() = runTest {
        val io = HoldOneDispatcher()
        val cacheDir = dir.newFolder().toPath()
        val cache = cache(cacheDir = cacheDir, ioDispatcher = io)

        cache.frame(CHANNEL, TEN_OCLOCK) // the playing day's brief image, resident and on disk
        assertEquals(1, api.downloads.size)
        api.answersOnCall = false // the new day's own download waits for the test to answer it

        io.holdNext() // the flush's disk sweep parks: on the device it is still running
        val flush = async { cache.onPlaybackDayChanged(TOMORROW) }
        runCurrent() // the bookkeeping is done — generation bumped, memory emptied — sweep parked

        val ask = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()

        try {
            assertEquals(
                "the sweep that deletes yesterday's JPEG is still out, so the disk tier is " +
                    "fenced shut and the ask went to the device",
                2,
                api.downloads.size,
            )
            assertEquals(
                "and yesterday's read filed nothing in the new day's memory tier",
                emptySet<Int>(),
                cache.residentSeconds(CHANNEL),
            )
        } finally {
            // A dispatcher that never releases leaves a parked coroutine runTest cannot cancel, so
            // the sweep lands even when an assertion above failed.
            io.release()
            runCurrent()
        }

        assertTrue("the flush completed", flush.isCompleted)
        assertEquals("and it still takes yesterday's files with it", emptyList<Path>(), regularFiles(cacheDir))

        api.writeLast() // the new day's own answer arrives
        advanceTimeBy(50.milliseconds) // the ask's next poll sees it
        assertEquals(
            "what the frame keeps is its own day's download, not anything read before the sweep",
            FakeImage(ONE_BY_ONE_JPEG),
            ask.await(),
        )
        assertEquals(setOf(TEN_OCLOCK.toSecondOfDay()), cache.residentSeconds(CHANNEL))
    }

    @Test
    fun aSweepThatCannotReadTheDirectoryIsLoggedNotThrown() = runTest {
        val cacheDir = dir.newFolder().toPath()
        val cache = cache(cacheDir = cacheDir)
        val stale = cache.fileFor(CHANNEL, TEN_OCLOCK.toSecondOfDay())
        Files.write(stale, ONE_BY_ONE_JPEG) // a previous session's file, in the way of the sweep
        try {
            // The cache dir loses its read permission: Files.list fails, and the sweep with it.
            Files.setPosixFilePermissions(cacheDir, PosixFilePermissions.fromString("-wx------"))

            cache.onPlaybackDayChanged(TODAY) // the first announce — must not throw past the caller

            cache.frame(CHANNEL, TEN_OCLOCK)
            assertEquals(
                "a sweep that failed leaves the fence up: the file it could not read must not " +
                    "answer the new day either",
                1,
                api.downloads.size,
            )
        } finally {
            // Hand the folder back so TemporaryFolder can list it to delete it.
            Files.setPosixFilePermissions(cacheDir, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    @Test
    fun anOrphanFromAnAbandonedDownloadIsNeverServedFromDisk() = runTest {
        api.answersOnCall = false // the device is slow: the download parks in its arrival wait
        val cache = cache()
        val leader = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        assertEquals(1, api.downloads.size)

        cache.onPlaybackDayChanged(TOMORROW) // the leader's ask is answered null, the sweep is done

        advanceTimeBy(9.seconds) // the leader gives up: the ceiling passes without a complete JPEG
        assertNull("the abandoned ask answered nothing", leader.await())

        api.writeLast() // the device completes the download anyway — an orphan on disk, after the sweep
        assertTrue(
            "precondition: the orphan is there to be read",
            Files.exists(cache.fileFor(CHANNEL, TEN_OCLOCK.toSecondOfDay())),
        )

        api.answersOnCall = true
        cache.frame(CHANNEL, TEN_OCLOCK)
        assertEquals(
            "a key the cache gave up on stays suspect until it downloads it again: the device's " +
                "late write is the day just left's picture and must not answer the new day from disk",
            2,
            api.downloads.size,
        )
    }

    @Test
    fun anOrphanFromACancelledAskIsNeverServedFromDisk() = runTest {
        api.answersOnCall = false // the device is slow: the download parks in its arrival wait
        val cache = cache()
        val ask = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        assertEquals(1, api.downloads.size)

        ask.cancel() // the bubble is disposed while its fetch is still out on the device
        runCurrent()
        assertTrue("precondition: the ask did not answer", ask.isCancelled)

        api.writeLast() // the device completes the abandoned download anyway — an orphan on disk
        assertTrue(
            "precondition: the orphan is there to be read",
            Files.exists(cache.fileFor(CHANNEL, TEN_OCLOCK.toSecondOfDay())),
        )

        api.answersOnCall = true
        cache.frame(CHANNEL, TEN_OCLOCK)
        assertEquals(
            "an ask cancelled while the device may still be writing leaves its key suspect like " +
                "an expired one: the late write must not answer the next ask from disk",
            2,
            api.downloads.size,
        )
    }

    @Test
    fun aStaleAskDoesNotClearANewOwnersGround() = runTest {
        val io = HoldOneDispatcher()
        val cache = cache(ioDispatcher = io)
        api.answersOnCall = false // the device answers late; the test decides when
        val file = cache.fileFor(CHANNEL, TEN_OCLOCK.toSecondOfDay())

        io.holdNext() // the stale ask's disk read parks; the next trap takes its download's hop
        val stale = async { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        io.release() // the disk read runs: nothing there, so the ask goes on to its download
        io.holdNext()
        runCurrent() // and the download's io hop parks, the ask still out on the device

        try {
            // The flush lands inside that hop: the stale ask's claim is dropped, and the next ask
            // for this second is the new day's own download.
            cache.onPlaybackDayChanged(TOMORROW)
            val owner = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
            api.writeLast() // the new day's answer arrives, and the owner's poll files it
            advanceTimeBy(50.milliseconds)
            assertEquals(FakeImage(ONE_BY_ONE_JPEG), owner.await())

            io.release() // the stale ask's hop finally runs — into ground the new owner now holds
            runCurrent()

            assertEquals("precondition: the stale ask's ground-clear hop did run", 2, api.downloads.size)
            assertTrue(
                "a stale ask whose key changed hands must not clear the new owner's ground: the " +
                    "file there is the new owner's live download",
                Files.exists(file),
            )
            assertEquals(
                "so the answer the owner filed stays served",
                setOf(TEN_OCLOCK.toSecondOfDay()),
                cache.residentSeconds(CHANNEL),
            )
        } finally {
            // A dispatcher that never releases leaves a parked coroutine runTest cannot cancel, so
            // the stale hop lands even when an assertion above failed.
            io.release()
            runCurrent()
        }
    }

    @Test
    fun aFlushForTheDayAlreadyResidentFlushesNothing() = runTest {
        val cache = cache()
        cache.onPlaybackDayChanged(TODAY) // the first announce: the cache belongs to this day now
        cache.frame(CHANNEL, TEN_OCLOCK)
        assertEquals(1, api.downloads.size)

        cache.onPlaybackDayChanged(TODAY) // the same day announced again — a state replay, not a change

        assertEquals(
            "a day already resident is not flushed",
            setOf(TEN_OCLOCK.toSecondOfDay()),
            cache.residentSeconds(CHANNEL),
        )
        cache.frame(CHANNEL, TEN_OCLOCK)
        assertEquals("and its second is still served from memory", 1, api.downloads.size)
    }

    @Test
    fun cachesBySecond() = runTest {
        val cache = cache()

        val first = cache.frame(CHANNEL, TEN_OCLOCK)
        val second = cache.frame(CHANNEL, TEN_OCLOCK)

        assertEquals("the second ask must never reach the device", 1, api.downloads.size)
        assertEquals("both asks are answered by the same image", FakeImage(ONE_BY_ONE_JPEG), second)
        assertEquals(first, second)
    }

    @Test
    fun dedupsInFlight() = runTest {
        api.answersOnCall = false // the device answers late; the test decides when
        val cache = cache()

        val first = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()

        assertEquals("two racing asks for one second must not become two downloads", 1, api.downloads.size)

        api.writeLast() // the JPEG the device was always going to write

        assertEquals(FakeImage(ONE_BY_ONE_JPEG), first.await())
        assertEquals("the twin gets the same image its leader fetched", FakeImage(ONE_BY_ONE_JPEG), second.await())
        assertEquals("the answer is still one download", 1, api.downloads.size)
    }

    @Test
    fun lruEvicts() = runTest {
        val cacheDir = dir.newFolder().toPath()
        val cache = cache(cacheDir = cacheDir)
        val seconds = (0 until LRU_CAPACITY + 1).map { LocalTime.ofSecondOfDay(it.toLong()) }

        seconds.forEach { cache.frame(CHANNEL, it) }

        assertEquals(LRU_CAPACITY, cache.residentSeconds(CHANNEL).size)
        assertTrue(
            "the oldest fetch is the one that fell out of memory",
            cache.residentSeconds(CHANNEL).none { it == seconds.first().toSecondOfDay() },
        )

        // Memory eviction alone proves nothing about device cost: the disk tier still holds the
        // evicted second. Trim the directory the way a real cache dir gets trimmed, then ask again.
        Files.walk(cacheDir).use { paths -> paths.filter(Files::isRegularFile).forEach { Files.deleteIfExists(it) } }

        cache.frame(CHANNEL, seconds.first())
        assertEquals("an evicted second is fetched from the device again", LRU_CAPACITY + 2, api.downloads.size)

        cache.frame(CHANNEL, seconds.last())
        assertEquals("a resident second still costs nothing", LRU_CAPACITY + 2, api.downloads.size)
    }

    @Test
    fun framesWindowReturnsSortedN() = runTest {
        val cache = cache()

        val frames = cache.frames(CHANNEL, TEN_OCLOCK..LocalTime.of(10, 10), n = 5)

        assertEquals(5, frames.size)
        assertEquals(
            "five evenly spaced seconds across the ten-minute window, earliest first",
            listOf(36_000, 36_150, 36_300, 36_450, 36_600),
            frames.map { it.first.toSecondOfDay() },
        )
        assertTrue(
            "every pair carries a decoded image",
            frames.all { it.second == FakeImage(ONE_BY_ONE_JPEG) },
        )
    }

    @Test
    fun unsupportedFirmwareAnswersNothingAndAsksNothing() = runTest {
        val cache = cache(supported = false)

        assertNull(cache.frame(CHANNEL, TEN_OCLOCK))
        assertTrue(cache.frames(CHANNEL, TEN_OCLOCK..LocalTime.of(10, 5), n = 4).isEmpty())

        runCurrent()
        assertTrue("the fallback is silence, not a device round trip", api.downloads.isEmpty())
    }

    @Test
    fun aRefusedFetchIsNotCached() = runTest {
        api.errorCode = -13
        val cache = cache()

        assertNull(cache.frame(CHANNEL, TEN_OCLOCK))
        assertNull(cache.frame(CHANNEL, TEN_OCLOCK))

        assertEquals("a refusal is not an answer: the next ask tries the device again", 2, api.downloads.size)
    }

    @Test
    fun diskTierServesAFreshCache() = runTest {
        val cacheDir = dir.newFolder().toPath()
        val image = cache(cacheDir = cacheDir).frame(CHANNEL, TEN_OCLOCK)
        assertEquals(1, api.downloads.size)

        val freshApi = ThumbApi() // a new session: no memory of anything, a device that answers
        val fresh = cache(cacheDir = cacheDir, api = freshApi)

        assertEquals("the disk copy is the same image the first session fetched", image, fresh.frame(CHANNEL, TEN_OCLOCK))
        assertTrue("the device is not asked for what the disk already holds", freshApi.downloads.isEmpty())
    }

    @Test
    fun aMidWriteJpegIsNotAnAnswer() = runTest {
        api.answersOnCall = false // the device writes its file slowly; the test drives its progress
        val cache = cache()

        val ask = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        api.writePartialLast() // the device has written all but the JPEG's last two bytes

        advanceTimeBy(200.milliseconds) // several arrival polls tick by over the half-written file
        assertTrue(
            "a mid-write JPEG is not an answer: the ask keeps waiting for the file to be complete",
            ask.isActive,
        )

        api.writeLast() // the device finishes the very same file

        assertEquals(
            "the completed file is what comes back, never the truncated prefix",
            FakeImage(ONE_BY_ONE_JPEG),
            ask.await(),
        )
    }

    @Test
    fun aChannelsSecondIsNeverAnotherChannelsFile() = runTest {
        val cacheDir = dir.newFolder().toPath()
        val cache = cache(cacheDir = cacheDir)

        cache.frame(CHANNEL, TEN_OCLOCK)
        cache.frame(OTHER_CHANNEL, TEN_OCLOCK) // the very same second, on the camera next door

        assertEquals(
            "the disk filename carries the channel, so the second camera cannot be served the " +
                "first one's frame out of a file it shares",
            2,
            api.downloads.size,
        )
        assertEquals(
            "one file per (channel, second) — a key's file is that key's alone",
            setOf("ch$CHANNEL-${TEN_OCLOCK.toSecondOfDay()}.jpg", "ch$OTHER_CHANNEL-${TEN_OCLOCK.toSecondOfDay()}.jpg"),
            Files.list(cacheDir).use { it.map { path -> path.fileName.toString() }.collect(java.util.stream.Collectors.toSet()) },
        )
    }

    @Test
    fun aMidWriteFileSurvivesADiskRead() = runTest {
        val cacheDir = dir.newFolder().toPath()
        api.answersOnCall = false // the device writes its file slowly; the test drives its progress
        // This decoder stands in for BitmapFactory on a truncated JPEG: a payload smaller than the
        // finished file decodes to nothing — the case that must not cost the leader its download.
        val cache = cache(cacheDir = cacheDir, decode = { bytes ->
            FakeImage(bytes).takeIf { bytes.size >= ONE_BY_ONE_JPEG.size }
        })
        val file = cache.fileFor(CHANNEL, TEN_OCLOCK.toSecondOfDay())

        val ask = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()
        api.writePartialLast() // the device has written all but the JPEG's last two bytes

        // A second ask for the same second reads the disk before it joins the download — and the
        // half-written file it finds there is the leader's download, still being written.
        val reader = async(start = CoroutineStart.UNDISPATCHED) { cache.frame(CHANNEL, TEN_OCLOCK) }
        runCurrent()

        assertTrue(
            "a reader must leave the device's download alone — deleting it would turn a good " +
                "download into a timeout",
            Files.exists(file),
        )
        assertEquals("so it joined the download instead of starting a twin", 1, api.downloads.size)

        api.writeLast() // the device finishes the same file its download is writing

        assertEquals(FakeImage(ONE_BY_ONE_JPEG), ask.await())
        assertEquals("the joiner gets the leader's answer", FakeImage(ONE_BY_ONE_JPEG), reader.await())
        assertTrue("the finished download is what the cache serves from then on", Files.exists(file))
    }
}
