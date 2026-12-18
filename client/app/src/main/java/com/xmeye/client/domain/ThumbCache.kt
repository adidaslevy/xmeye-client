package com.xmeye.client.domain

import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.funsdk.FunSdkApi
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Device thumbnails by second-of-day — the scrub bubble's images, and the spec's AI seam.
 *
 * One ask is one [FunSdkApi.downloadRecordBImage] round trip: the vendor fetches the day's
 * "brief image" for a channel at a second and writes it to a path we choose, as
 * `ch<channel>-<secondOfDay>.jpg` under [cacheDir] — the vendor's own convention is bare
 * `<secondOfDay>.jpg` (`PlayBackByFileFragment`), which is single-channel and shares a file across
 * cameras; the channel in the name is what makes the file per-key (see [fileFor]).
 * Three tiers stand in front of that round trip:
 *
 * - **memory** — an access-ordered map capped at [MAX_MEMORY] entries ([ImageBitmap] references
 *   only; the decoded bitmaps are what a scrub bubble draws), dropped least-recently-used first;
 * - **disk** — the vendor's own JPEG files, which outlive this instance and are re-decoded on the
 *   way in when memory has forgotten them;
 * - **in-flight** — one [CompletableDeferred] per (channel, second), so racing asks for the same
 *   second join the download already running instead of starting a twin.
 *
 * **The spike gate.** Whether *this* firmware serves brief images at all (and whether it needs an
 * open playback handle first) is unproven — the Day-1 device spike owns that question, and until it
 * reports, [briefImagesSupported] stays at its optimistic default `true`. The other side of that
 * decision is implemented, not assumed: a cache constructed with `briefImagesSupported = false`
 * answers [frame] with null and [frames] with an empty list *without touching the device*, and
 * `ThumbBubble` then renders the time text alone. There is deliberately **no** snapshot-per-scrub
 * fallback (`MediaSnapImage` on a paused player): the spec ruled it too heavy for a preview that
 * appears on every drag. Flipping the flag once the spike reports is the one-line wiring change at
 * the composition root.
 *
 * **Completion is the file, not a callback.** The engine reports the download as EUIMSG
 * 5534/5535/5536, and it does echo the seq back (the vendor's own scrub preview sends a non-zero seq
 * and keys 5536 on `msgContent.seq`, `H3/p.java:174` and `:286`) — so a pump session on 5536 *would*
 * work. This cache polls the file instead, on purpose: the file is the deliverable, its completeness
 * is observable from both tiers (a disk read cannot know a message ever existed), and a refused
 * request is answered synchronously by the call's negative return. The poll runs at [POLL_INTERVAL]
 * granularity under an [ARRIVAL_TIMEOUT] ceiling; if the spike confirms 5536-with-seq on this
 * firmware, a pump session is the cleaner replacement and `awaitCompleteBytes` is what retires.
 * Either way a device that fails answers null and caches nothing — the next ask tries again,
 * because a refusal is not an answer.
 *
 * **"Arrived" means "complete".** A JPEG is served only once it ends in the end-of-image marker
 * [JPEG_EOI]; everything before that is the device mid-write and is treated as no answer at all.
 * BitmapFactory does not reliably reject a truncated JPEG, so admitting a half-written file would
 * put a broken frame in memory *and* on disk for good. Only the fetch's own leader deletes a file,
 * and it deletes *its own key's* file — a reader that finds bytes it cannot use leaves them, because
 * they may be another ask's download still being written. Since the name carries the channel
 * ([fileFor]), one key's file is that key's alone, so a leader's cleanup can never reach a
 * neighbour's download; before the channel joined the name it could.
 *
 * **Batch was left on the table.** `javap` of the bridge shows
 * `DownloadRecordBImages(int, String, int, int, int, String, int, int, int)` — nine unnamed
 * parameters, and no call site anywhere in the decompiled vendor app to read them against. Five of
 * the nine are guesses, and a guessed argument list is not "clear enough to call safely", so
 * [frames] issues its window as N single, deduplicated, parallelism-capped [downloadRecordBImage]
 * calls. If the spike pins the batch parameter list, `frames`'s body is the only thing that changes.
 *
 * **The decode step is injected.** The cache stores raw JPEG bytes in every tier and only produces
 * [ImageBitmap] through [decode], so a JVM unit test can stand a byte-carrying fake in for the
 * decoder — the real one ([decodeJpeg]) needs android.graphics, which does not exist on the JVM.
 *
 * **The cache belongs to one playing day.** Every key is a second-of-day with no day in it, so the
 * whole cache is answerable for exactly one day at a time; [onPlaybackDayChanged] is how the calendar
 * strip's day tap moves it, and why it must.
 *
 * The [scope] is the caller's coroutine context — [prefetch] launches on it and dies with it. The
 * [ioDispatcher] is where vendor calls and file IO run (the app injects its IO dispatcher; tests
 * inject a test one), the same convention as `FunSdkTransport`.
 */
class ThumbCache(
    private val api: FunSdkApi,
    private val hUser: Int,
    private val devId: String,
    private val cacheDir: Path,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val decode: (ByteArray) -> ImageBitmap? = ::decodeJpeg,
    /**
     * The spike's answer, not yet in. `false` is the firmware-without-brief-images mode: every
     * answer below is "nothing", and the device is never asked.
     */
    private val briefImagesSupported: Boolean = SUPPORTED_UNTIL_THE_SPIKE_SAYS_OTHERWISE,
) {

    /** One (channel, secondOfDay) pair: the key of every tier. Nanoseconds are not a thing here. */
    private data class ChannelSecond(val channel: Int, val secondOfDay: Int)

    private val lock = Any()

    /** The decoded images, access-ordered so the one the user keeps scrubbing over survives. */
    private val memory = object : LinkedHashMap<ChannelSecond, ImageBitmap>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ChannelSecond, ImageBitmap>): Boolean =
            size > MAX_MEMORY
    }

    /** Downloads already running; a joiner's ask completes with its leader's answer. */
    private val inflight = ConcurrentHashMap<ChannelSecond, CompletableDeferred<ImageBitmap?>>()

    private val seqCounter = AtomicInteger(SEQ_BASE)

    /**
     * The playback day this cache is answering for, or null before the first announce. Every key in
     * every tier is a second-of-day with no day in it, so the whole cache belongs to one day at a
     * time — [onPlaybackDayChanged] is what moves it.
     */
    private var currentDay: LocalDate? = null

    /**
     * Bumped by every day change. A download started for the day just left can still be polling when
     * the flush lands, and its leader files its answer *after* that flush — without this, yesterday's
     * picture would be sitting in the new day's memory tier under yesterday's second-of-day.
     */
    private var generation: Int = 0

    /**
     * The newest generation whose files a disk sweep has *finished* removing. The flush's bookkeeping
     * is one monitor-protected step, but its sweep is io — so between them the disk still holds the
     * day just left's JPEGs under the new generation's names, and a [fromDisk] in that window would
     * serve yesterday's picture and file it in memory as today's. The disk tier is therefore fenced:
     * an ask born in an unswept generation cannot read it at all, and the fence lifts when the sweep
     * for its generation comes back (or stays up if the sweep failed — a failed sweep is the one
     * case where forgetting nothing is the only safe answer).
     */
    private var diskCleanThroughGeneration: Int = 0

    /**
     * Keys this cache gave up on while the device may still have been writing — the orphan risk. A
     * download that outlives its arrival ceiling can complete *after* the leader's cleanup and after
     * the sweep that same flush ran, leaving a complete JPEG of the day just left on disk with the
     * fence lifted and ready to serve. A suspect key's file is therefore never read from disk: it
     * stays suspect until this cache downloads that key again itself ([remember]), or until the next
     * flush drops the set whole.
     */
    private val suspects = HashSet<ChannelSecond>()

    /**
     * The thumbnail for [channel] at [at], or null when there is none: firmware without brief
     * images, a device that refused, a download that never arrived, or bytes that decode to nothing.
     * Never throws for a thumbnail that did not happen — a preview bubble has nothing to crash over.
     */
    suspend fun frame(channel: Int, at: LocalTime): ImageBitmap? {
        if (!briefImagesSupported) return null
        val key = ChannelSecond(channel, at.toSecondOfDay())
        resident(key)?.let { return it }
        fromDisk(key, generation())?.let { return it }

        val mine = CompletableDeferred<ImageBitmap?>()
        val leader = inflight.putIfAbsent(key, mine) ?: mine
        if (leader !== mine) return leader.await() // a twin joins the download already running
        try {
            val image = fetch(channel, key, generation(), mine)
            mine.complete(image)
            return image
        } finally {
            inflight.remove(key, mine)
            // Cancelled mid-download: the joiners must not hang on a leader that is never coming
            // back. Null is the honest answer — they are free to ask again.
            if (!mine.isCompleted) {
                mine.complete(null)
                // And the device may still write what this ask gave up on — the same orphan risk
                // a timeout runs, fenced the same way: the key stays suspect, so the late write
                // can never answer from disk.
                synchronized(lock) { suspects += key }
            }
        }
    }

    /**
     * [n] evenly spaced seconds across [window], each with its image, earliest first; a second the
     * device would not answer is simply missing from the result. This is the spec's AI seam — the
     * playback-analysis feature reads a window of the day through it, today it backs the bubble's
     * film strip. Runs the downloads [PARALLEL_FETCHES] at a time: more than that would flood a
     * device that answers each one over its own link.
     */
    suspend fun frames(channel: Int, window: ClosedRange<LocalTime>, n: Int): List<Pair<LocalTime, ImageBitmap>> {
        if (!briefImagesSupported || n <= 0) return emptyList()
        val gate = Semaphore(PARALLEL_FETCHES)
        return coroutineScope {
            spacedSeconds(window, n)
                .map { at -> async { gate.withPermit { frame(channel, at)?.let { at to it } } } }
                .mapNotNull { it.await() }
        }.sortedBy { it.first }
    }

    /** Fire-and-forget: starts the download for [at] and lets it land in the cache unwatched. */
    fun prefetch(channel: Int, at: LocalTime) {
        scope.launch { frame(channel, at) }
    }

    /**
     * The playback day moved to [day]: the cache's answer to the calendar strip.
     *
     * The keys carry no day — they are (channel, second-of-day) — so a cache carried across a day
     * change would serve yesterday's picture for the new day's same second, in the bubble and to the
     * AI seam alike. Every tier is therefore dropped, not re-keyed: memory is cleared, the downloads
     * still running for the day just left are answered with null (a joiner must not wait on a picture
     * nobody is showing any more), and the JPEGs are deleted — a file left on disk *is* a served
     * answer, because [fromDisk] reads whatever is there. Re-announcing the day already resident
     * flushes nothing, so a replayed state change costs no device call. The first announce flushes
     * too: a cache dir survives the process, and its files belong to whichever day a previous
     * session was playing.
     *
     * The bookkeeping is one monitor-protected step and the disk sweep is io, so until the sweep
     * comes back the old day's files are on disk under a new generation — which is why [fromDisk]
     * refuses an unswept generation rather than trusting the sweep to have been fast. A caller that
     * awaits this knows both the memory tier and the files are behind it. A download that was
     * mid-write has its file taken away and answers null on its next poll; its leader may still file
     * an answer it fetched before the change, which the [generation] check refuses.
     */
    suspend fun onPlaybackDayChanged(day: LocalDate) {
        synchronized(lock) {
            if (currentDay == day) return
            currentDay = day
            generation++
            memory.clear()
            inflight.values.forEach { it.complete(null) }
            inflight.clear()
            suspects.clear()
        }
        val sweptFor = generation()
        if (sweepDisk()) synchronized(lock) {
            if (generation == sweptFor) diskCleanThroughGeneration = sweptFor
        }
    }

    /**
     * Deletes every JPEG in [cacheDir] — the day just left's whole disk tier. False when it could
     * not: a sweep that failed leaves [diskCleanThroughGeneration] where it was, so the disk tier
     * stays fenced rather than serving files nobody deleted. This runs fire-and-forget from the
     * ViewModel, and an uncaught `IOException` here would be process death over a stale preview.
     */
    private suspend fun sweepDisk(): Boolean = try {
        if (!Files.isDirectory(cacheDir)) return true
        withContext(ioDispatcher) {
            Files.list(cacheDir).use { paths ->
                paths.filter(Files::isRegularFile).forEach { Files.deleteIfExists(it) }
            }
        }
        true
    } catch (failure: Exception) {
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "brief image sweep failed: ${failure.javaClass.simpleName}: ${failure.message}")
        }
        false
    }

    // ---- the device round trip ---------------------------------------------

    /**
     * One download, end to end: ask, wait for the file, decode, remember. Every failure mode ends
     * in null, and nothing is remembered on a failure — a refusal is not an answer. [leader] is
     * this ask's own in-flight entry, which is how the cleanup steps tell "nobody has taken this
     * key over" from "a newer ask owns it now" — the difference between deleting a dead file and
     * deleting somebody else's live one.
     */
    private suspend fun fetch(
        channel: Int,
        key: ChannelSecond,
        inGeneration: Int,
        leader: CompletableDeferred<ImageBitmap?>,
    ): ImageBitmap? = try {
        val file = fileFor(key)
        val accepted = withContext(ioDispatcher) {
            // Clear the ground before asking. Whatever sits under this key's name right now may be
            // the day just left's — the fence and the suspect mark keep *readers* away from it, but
            // this download's own arrival poll reads the very same path, and would take those bytes
            // for its answer. Nothing servable is lost: this ask is here because [fromDisk] already
            // said no. Only while the key is still this ask's own — a leader whose key a flush
            // emptied or a newer ask took over must not delete the new owner's download mid-write,
            // the same ownership rule as every cleanup below. The vendor's remaining two parameters:
            // arg 0 (its own app passes 0), and a seq unique to this ask — the correlation id the
            // engine echoes back on 5536 (H3/p.java:286), which a pump session would key on; this
            // cache correlates on the file.
            if (stillMine(key, leader)) Files.deleteIfExists(file)
            api.downloadRecordBImage(hUser, devId, channel, key.secondOfDay, file.toString(), ARG_NONE, seqCounter.incrementAndGet())
        }
        if (accepted < 0) {
            logRefused(channel, key.secondOfDay, accepted)
            return null
        }
        val bytes = awaitCompleteBytes(file) ?: run {
            // Nothing complete arrived within the ceiling. Only this ask — the fetch leader — may
            // clean up: whatever is there may be a download another ask is still waiting on, and a
            // dead file left behind would wedge this second until its own next leader removes it.
            // And the device may still be writing what we gave up on — this key becomes a suspect,
            // because the late write, landing after the sweep, must never answer from disk.
            logExpired(channel, key.secondOfDay, runCatching { Files.size(file) }.getOrDefault(NEVER_WROTE))
            synchronized(lock) { suspects += key }
            if (stillMine(key, leader)) withContext(ioDispatcher) { Files.deleteIfExists(file) }
            return null
        }
        val image = decode(bytes)
        if (image == null) {
            // Complete but not an image: undecodable bytes must not come back from the disk tier
            // forever. Same rule as above — the leader cleans up, readers never do. No suspect
            // here: the bytes were complete, so the device is finished writing, and the delete is
            // the last word on that file.
            if (stillMine(key, leader)) withContext(ioDispatcher) { Files.deleteIfExists(file) }
            return null
        }
        if (inGeneration != generation()) {
            // The day changed while this download was out. The picture is the day just left's, and
            // the file it arrived on *is* a disk-tier answer — left alone it would serve this same
            // second of the new day from disk forever. Same cleanup rule as above: the leader takes
            // both away, and the caller is told there is nothing, because there isn't, for its day.
            // Where the key has changed hands the file stays, so the key is a suspect instead —
            // the new owner's own download is what may answer it, never this file.
            synchronized(lock) { suspects += key }
            if (stillMine(key, leader)) withContext(ioDispatcher) { Files.deleteIfExists(file) }
            return null
        }
        remember(key, image, inGeneration)
        image
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        logFailed(channel, key.secondOfDay, failure)
        null
    }

    /** True while [key]'s download is still this ask's own — nobody has taken the key over since. */
    private fun stillMine(key: ChannelSecond, leader: CompletableDeferred<ImageBitmap?>): Boolean =
        synchronized(lock) { inflight[key] === leader }

    /**
     * Waits for the vendor engine to finish writing [file], returning its bytes — the download's
     * only observable completion. Gives up, with null, once [ARRIVAL_TIMEOUT] has passed without a
     * complete JPEG.
     *
     * Complete means the bytes end in the JPEG end-of-image marker. A file that merely exists is not
     * done: BitmapFactory does not reliably reject a truncated one, so serving a mid-write file
     * would hand the bubble a broken frame and file it away for good. Reading the bytes here (and
     * handing them straight to the caller) also closes the check-then-read window the size check
     * used to leave open.
     */
    private suspend fun awaitCompleteBytes(file: Path): ByteArray? = withTimeoutOrNull(ARRIVAL_TIMEOUT) {
        var bytes: ByteArray?
        do {
            bytes = completeBytes(file)
            if (bytes == null) delay(POLL_INTERVAL)
        } while (bytes == null)
        bytes
    }

    /** [file]'s bytes once they end in the JPEG end-of-image marker; null until then. */
    private suspend fun completeBytes(file: Path): ByteArray? = withContext(ioDispatcher) {
        val bytes = runCatching { Files.readAllBytes(file) }.getOrNull() ?: return@withContext null
        val end = bytes.size
        if (end < 2 || bytes[end - 2] != JPEG_EOI.first || bytes[end - 1] != JPEG_EOI.second) {
            return@withContext null
        }
        bytes
    }

    // ---- the tiers ----------------------------------------------------------

    /** The memory tier's hit, which is also an LRU touch (the map is access-ordered). */
    private fun resident(key: ChannelSecond): ImageBitmap? = synchronized(lock) { memory[key] }

    /**
     * Files [image] in the memory tier — unless the day changed since this ask started, in which
     * case the picture belongs to a day nobody is playing and is dropped on the floor. Filing a
     * fresh answer also clears the key's suspect mark: this cache downloaded it itself, so the file
     * behind it is this day's, and the disk tier may read it again.
     */
    private fun remember(key: ChannelSecond, image: ImageBitmap, inGeneration: Int) {
        synchronized(lock) {
            if (inGeneration != generation) return
            suspects.remove(key)
            memory[key] = image
        }
    }

    /**
     * The disk tier: re-reads and re-decodes the vendor's own JPEG when memory has forgotten it.
     * Read-only by contract — an incomplete or unusable file is left exactly as it is, because it
     * may be a download still being written; only the fetch leader decides a file is dead. Two
     * answers it will not read: one born before the generation's sweep came back ([diskCleanThrough
     * Generation]), and one whose key a leader abandoned while the device might still be writing
     * ([suspects]) — in both cases the file on disk may be the day just left's, whatever its name.
     */
    private suspend fun fromDisk(key: ChannelSecond, inGeneration: Int): ImageBitmap? {
        synchronized(lock) {
            if (inGeneration > diskCleanThroughGeneration) return null
            if (key in suspects) return null
        }
        val bytes = completeBytes(fileFor(key)) ?: return null
        return decode(bytes)?.also { remember(key, it, inGeneration) }
    }

    /**
     * One file per *key* — the channel is in the name (`ch<channel>-<secondOfDay>.jpg`), not just in
     * the memory tiers. Two cameras at the same second must never share a file: they would serve
     * each other's frames, and a leader's cleanup would delete the neighbour's download with it.
     * Files written before the channel joined the name simply stop matching, which is all the
     * migration a thumbnail cache needs.
     */
    private fun fileFor(key: ChannelSecond): Path = fileFor(key.channel, key.secondOfDay)

    /**
     * The disk file a (channel, secondOfDay) pair is read and written through — [fileFor]'s seam
     * for the tests that plant bytes: a test exercising the disk tier must plant them where *this*
     * cache reads, not where a naming convention happens to still match.
     */
    internal fun fileFor(channel: Int, secondOfDay: Int): Path = cacheDir.resolve("ch$channel-$secondOfDay.jpg")

    /** [n] seconds spread evenly over [window]; a window narrower than [n] collapses the repeats. */
    private fun spacedSeconds(window: ClosedRange<LocalTime>, n: Int): List<LocalTime> {
        if (n == 1) return listOf(window.start)
        val start = window.start.toSecondOfDay()
        val end = window.endInclusive.toSecondOfDay()
        if (end <= start) return listOf(window.start)
        val step = (end - start).toDouble() / (n - 1)
        return (0 until n)
            .map { index -> (start + index * step).roundToInt().coerceIn(0, SECONDS_PER_DAY - 1) }
            .distinct()
            .map { LocalTime.ofSecondOfDay(it.toLong()) }
    }

    /** The seconds of [channel] the memory tier currently holds — the LRU pin's test seam. */
    internal fun residentSeconds(channel: Int): Set<Int> = synchronized(lock) {
        memory.keys.filterTo(mutableSetOf()) { it.channel == channel }.map { it.secondOfDay }.toSet()
    }

    /** Reads [generation] in one step, the same way [remember] and [onPlaybackDayChanged] write it. */
    private fun generation(): Int = synchronized(lock) { generation }

    /**
     * The diagnostics the Day-1 spike will want, debug-gated so release builds pay for nothing:
     * `adb shell setprop log.tag.ThumbCache DEBUG` turns them on for the device pass. Vendor codes
     * and coordinates only — nothing from [DeviceCredentials] ever reaches a log line.
     */
    private fun logRefused(channel: Int, secondOfDay: Int, code: Int) {
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "brief image refused: FunSDK error $code (ch$channel @ $secondOfDay)")
    }

    private fun logFailed(channel: Int, secondOfDay: Int, failure: Exception) {
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "brief image failed: ${failure.javaClass.simpleName}: ${failure.message} (ch$channel @ $secondOfDay)")
        }
    }

    /**
     * The timeout path's one line: the ceiling and the file's last known size, so "bytes arrived but
     * never completed" (a positive size) is distinguishable from "the device never wrote"
     * ([NEVER_WROTE]). Size and coordinates only — no path, same rule as the other two lines.
     */
    private fun logExpired(channel: Int, secondOfDay: Int, lastSize: Long) {
        if (Log.isLoggable(TAG, Log.DEBUG)) Log.d(TAG, "brief image expired: no complete JPEG in ${ARRIVAL_TIMEOUT.inWholeMilliseconds}ms, last size $lastSize (ch$channel @ $secondOfDay)")
    }

    private companion object {
        const val MAX_MEMORY = 200
        const val ARG_NONE = 0
        const val SEQ_BASE = 2_000_000 // clear of the transport's and the calendar's seq ranges
        const val SECONDS_PER_DAY = 24 * 60 * 60
        const val PARALLEL_FETCHES = 4

        /** The last two bytes of any complete JPEG: the end-of-image marker this cache waits for. */
        val JPEG_EOI = 0xFF.toByte() to 0xD9.toByte()

        const val TAG = "ThumbCache"

        /**
         * Optimistic until the Day-1 spike reports: the brief images are served (perhaps needing an
         * open playback handle — also the spike's to say). The `false` path is implemented and
         * pinned by `ThumbCacheTest.unsupportedFirmwareAnswersNothingAndAsksNothing`.
         */
        const val SUPPORTED_UNTIL_THE_SPIKE_SAYS_OTHERWISE = true

        /** How long a download may take to produce its file before this cache calls it a refusal. */
        val ARRIVAL_TIMEOUT = 8.seconds

        /** How often the file is checked while waiting; the bubble's latency, at worst, after arrival. */
        val POLL_INTERVAL = 50.milliseconds

        /** What [logExpired] reports when there is no file to measure: the device never wrote a byte. */
        const val NEVER_WROTE = -1L
    }
}
