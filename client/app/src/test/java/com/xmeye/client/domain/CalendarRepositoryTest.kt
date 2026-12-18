package com.xmeye.client.domain

import android.view.Surface
import com.xmeye.client.domain.model.MinuteMap
import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.DayMask
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.PlaybackHandle
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.transport.RecordingSegment
import com.xmeye.client.transport.Transport
import java.time.LocalDate
import java.time.LocalTime
import java.time.YearMonth
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Cache-behaviour tests for [CalendarRepository], counted off a fake transport: every device query a
 * test makes is worth exactly one transport call, and eviction or invalidation is visible only as a
 * second call. The fake keeps one canonical instance per answer, so [assertSame] also proves the
 * repository handed back the cached value rather than a rebuilt one.
 */
class CalendarRepositoryTest {

    private val month = YearMonth.of(2026, 12)
    private val otherMonth = YearMonth.of(2027, 1)
    private val day = month.atDay(14)
    private val otherDay = month.atDay(9)

    private val transport = CountingTransport()

    /**
     * How many callers the race test sends at once: every one of them fetches a different day that
     * hashes into the same HashMap bucket. Kept within the machine's worker count so the wave it
     * waits for can actually form, and under the cache's growth threshold so the bucket stays put.
     */
    private val racers = minOf(8, Runtime.getRuntime().availableProcessors())

    /**
     * The race test's own transport, so only its callers are held for a simultaneous release; the
     * sequential tests above ask for one answer at a time and must not wait on a wave.
     */
    private val raceTransport = CountingTransport(releaseInGroupsOf = racers)

    /**
     * The days the race test asks for: [racers] consecutive-ish days hashing into one HashMap
     * bucket, where two simultaneous writes can only be settled by one of them losing its entry.
     */
    private val oneBucketDays: List<LocalDate> = run {
        fun bucketOf(d: LocalDate): Int = (d.hashCode() xor (d.hashCode() ushr 16)) and 15
        val byBucket = HashMap<Int, MutableList<LocalDate>>()
        var candidate = month.atDay(1)
        while ((byBucket.values.maxOfOrNull { it.size } ?: 0) < racers) {
            byBucket.getOrPut(bucketOf(candidate)) { mutableListOf() }.add(candidate)
            candidate = candidate.plusDays(1)
        }
        byBucket.values.first { it.size >= racers }.take(racers)
    }

    /**
     * How many bursts the race test runs. A lost write only shows when the calls really land
     * together, so the cache is hammered a few times over; one clean pass proves nothing.
     */
    private val bursts = 25

    private fun repository(scope: CoroutineScope) = CalendarRepository(transport, scope)

    /**
     * The [index]th day counting from the start of the test month: eviction tests walk past a
     * month's end, where [YearMonth.atDay] would refuse.
     */
    private fun dayOf(index: Int) = month.atDay(1).plusDays(index.toLong())

    @Test
    fun cachesMonthMask() = runTest {
        val repository = repository(backgroundScope)

        val first = repository.monthMask(month)
        val second = repository.monthMask(month)

        assertSame("the second call must come from the cache", first, second)
        assertEquals(setOf(2, 3, 10), first.days)
        assertEquals("one month, one device query", 1, transport.monthMaskCalls(month))
    }

    @Test
    fun cachesMinuteMapPerChannelDay() = runTest {
        val repository = repository(backgroundScope)

        val garage = repository.minuteMap(0, day)
        val yard = repository.minuteMap(1, day)

        assertEquals("different channels are different cache keys", 1, transport.minuteMapCalls(0, day))
        assertEquals(1, transport.minuteMapCalls(1, day))

        assertSame(garage, repository.minuteMap(0, day))
        assertSame(yard, repository.minuteMap(1, day))

        assertEquals("a repeat must not reach the device again", 1, transport.minuteMapCalls(0, day))
        assertEquals(1, transport.minuteMapCalls(1, day))
    }

    @Test
    fun cachesSegmentsPerChannelDay() = runTest {
        val repository = repository(backgroundScope)

        val first = repository.segments(0, day)

        assertSame(first, repository.segments(0, day))
        assertEquals(1, transport.segmentCalls(0, day))
        repository.segments(1, day)
        assertEquals("the neighbouring channel has its own key", 1, transport.segmentCalls(1, day))
    }

    @Test
    fun lruEvicts() = runTest {
        val repository = repository(backgroundScope)

        (0 until 70).forEach { repository.minuteMap(0, dayOf(it)) }
        repository.minuteMap(0, dayOf(0)) // the user scrolls back to the first day they opened

        assertEquals(
            "the oldest of 70 days fell out of a 60-entry cache",
            2,
            transport.minuteMapCalls(0, dayOf(0)),
        )
        repository.minuteMap(0, dayOf(60))
        assertEquals(
            "the newest days must still be cached",
            1,
            transport.minuteMapCalls(0, dayOf(60)),
        )
    }

    @Test
    fun lruEvictsByAccessNotInsertion() = runTest {
        val repository = repository(backgroundScope)

        (0 until 60).forEach { repository.minuteMap(0, dayOf(it)) } // cache full, the first day eldest
        repository.minuteMap(0, dayOf(0)) // the user jumps back to that first day
        repository.minuteMap(0, dayOf(60)) // one more day, one entry must go

        repository.minuteMap(0, dayOf(1))
        assertEquals(
            "the day nobody came back to is the one the cache forgot",
            2,
            transport.minuteMapCalls(0, dayOf(1)),
        )
        repository.minuteMap(0, dayOf(0))
        assertEquals(
            "the re-used day is still cached, so coming back to it costs nothing",
            1,
            transport.minuteMapCalls(0, dayOf(0)),
        )
    }

    @Test
    fun invalidateDayForcesRefetch() = runTest {
        val repository = repository(backgroundScope)
        repository.minuteMap(0, day)
        repository.minuteMap(1, day)
        repository.segments(0, day)
        repository.minuteMap(0, otherDay)
        repository.monthMask(month)

        repository.invalidateDay(day)

        repository.minuteMap(0, day)
        repository.minuteMap(1, day)
        repository.segments(0, day)
        assertEquals("channel 0's minute map is gone", 2, transport.minuteMapCalls(0, day))
        assertEquals("invalidation covers every channel", 2, transport.minuteMapCalls(1, day))
        assertEquals("segments go with it", 2, transport.segmentCalls(0, day))

        repository.minuteMap(0, otherDay)
        assertEquals("another day keeps its cache", 1, transport.minuteMapCalls(0, otherDay))
        repository.monthMask(month)
        assertEquals("the month mask is not day-keyed, so a rollover must not refetch it", 1, transport.monthMaskCalls(month))
    }

    @Test
    fun invalidateMonthForcesAMaskRefetch() = runTest {
        val repository = repository(backgroundScope)
        repository.monthMask(month)
        repository.minuteMap(0, day)

        repository.invalidateMonth(month)

        repository.monthMask(month)
        assertEquals("the strip's month is asked again — the answer may have changed under it", 2, transport.monthMaskCalls(month))
        repository.minuteMap(0, day)
        assertEquals("a month is not a day: the per-day caches keep their answers", 1, transport.minuteMapCalls(0, day))
        repository.monthMask(otherMonth)
        assertEquals("and a month nobody invalidated keeps its own answer", 1, transport.monthMaskCalls(otherMonth))
    }

    @Test
    fun concurrentCallsStayConsistent() = runTest {
        repeat(bursts) { burst ->
            // A fresh cache per burst, so every caller is a miss and every caller ends up writing.
            // One caller per key: a key's fetch count can only be one per burst, which is what makes
            // a lost entry visible below as a second fetch.
            val repository = CalendarRepository(raceTransport, backgroundScope)
            val callers = oneBucketDays.map { day -> async(Dispatchers.Default) { repository.minuteMap(0, day) } }

            callers.awaitAll()

            val reread = oneBucketDays.map { day -> repository.minuteMap(0, day) }
            reread.forEachIndexed { index, map ->
                val day = oneBucketDays[index]
                assertSame("day $day must get its own day's map", raceTransport.mapFor(0, day), map)
            }
            oneBucketDays.forEach { day ->
                assertEquals(
                    "every answer must survive the burst; a second fetch means a race lost an entry",
                    burst + 1,
                    raceTransport.minuteMapCalls(0, day),
                )
            }
        }
    }
}

/**
 * A transport that counts its calls per query and keeps one answer per key, so identity is checkable.
 * [releaseInGroupsOf] makes concurrent minuteMap callers wait for each other before returning, so
 * their writes land on the cache at the same instant; zero means callers just come and go.
 */
private class CountingTransport(private val releaseInGroupsOf: Int = 0) : Transport {

    /** Consecutive minuteMap callers are released in waves of this size, or null when they come and go. */
    private val wave = if (releaseInGroupsOf > 0) CyclicBarrier(releaseInGroupsOf) else null

    private val monthMaskCalls = ConcurrentHashMap<YearMonth, Int>()
    private val minuteMapCalls = ConcurrentHashMap<Pair<Int, LocalDate>, Int>()
    private val segmentCalls = ConcurrentHashMap<Pair<Int, LocalDate>, Int>()
    private val maps = ConcurrentHashMap<Pair<Int, LocalDate>, MinuteMap>()
    private val segmentLists = ConcurrentHashMap<Pair<Int, LocalDate>, List<RecordingSegment>>()

    fun monthMaskCalls(month: YearMonth): Int = monthMaskCalls[month] ?: 0

    fun minuteMapCalls(channel: Int, day: LocalDate): Int = minuteMapCalls[channel to day] ?: 0

    fun segmentCalls(channel: Int, day: LocalDate): Int = segmentCalls[channel to day] ?: 0

    fun mapFor(channel: Int, day: LocalDate): MinuteMap = maps[channel to day]!!

    override suspend fun login(device: DeviceCredentials): List<Channel> = error("repository tests never log in")

    override suspend fun monthMask(month: YearMonth): DayMask {
        monthMaskCalls.merge(month, 1, Int::plus)
        return DayMask(month, days = setOf(2, 3, 10))
    }

    override suspend fun minuteMap(channel: Int, day: LocalDate): MinuteMap {
        yield() // the device round-trip: lets other callers pile up on the cache while this one is out
        try {
            wave?.await(2, TimeUnit.SECONDS)
        } catch (_: Exception) {
            // Not enough callers arrived in time, or an earlier wave broke the barrier: carry on
            // unsynchronised rather than hang the test.
        }
        minuteMapCalls.merge(channel to day, 1, Int::plus)
        return maps.getOrPut(channel to day) { MinuteMap.empty() }
    }

    override suspend fun segments(channel: Int, day: LocalDate): List<RecordingSegment> {
        segmentCalls.merge(channel to day, 1, Int::plus)
        return segmentLists.getOrPut(channel to day) {
            listOf(RecordingSegment(channel, start = day.atStartOfDay(), end = day.atStartOfDay().plusHours(1), name = "ch$channel"))
        }
    }

    override fun openPlayback(
        channel: Int,
        day: LocalDate,
        startAt: LocalTime,
        surface: Surface,
        stream: PlaybackStream,
    ): PlaybackHandle = error("repository tests never play")
}
