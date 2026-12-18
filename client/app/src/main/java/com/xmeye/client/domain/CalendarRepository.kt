package com.xmeye.client.domain

import com.xmeye.client.domain.model.MinuteMap
import com.xmeye.client.transport.DayMask
import com.xmeye.client.transport.RecordingSegment
import com.xmeye.client.transport.Transport
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CoroutineScope

/**
 * Device calendar answers, kept in memory so moving around a day does not move around the network.
 *
 * The grid and the timeline both ask for the same things — the month's day mask, a channel's minute
 * map, a channel's recording segments — and they ask repeatedly (a scrub re-derives the timeline, a
 * cell re-renders, the calendar strip re-draws). This fronts [Transport] with three caches: the
 * month mask per month, and the minute map and segments per channel-day, the latter two held as an
 * LRU of [LRU_CAPACITY] entries each (access order, so the day the user is parked on survives while
 * the one they scrolled away from is dropped).
 *
 * Reads and writes take one monitor and never suspend inside it — the device call happens outside —
 * so the same lock can be taken from [invalidateDay], which is deliberately non-suspending (the
 * midnight rollover calls it from plain code). A monitor therefore beats a coroutine Mutex here: it
 * guards a structure mutation, not a suspending wait. Two coroutines that race the same miss both
 * fetch; the device answer is the same, so the loser's write simply overwrites the winner's. The
 * [scope] is the caller's coroutine context, kept in the signature so the grid and timeline hand in
 * the scope they already own; nothing in here launches on it today.
 */
class CalendarRepository(private val transport: Transport, scope: CoroutineScope) {

    /** One channel's slice of a day: the key of both per-day caches. */
    private data class ChannelDay(val channel: Int, val day: LocalDate)

    private val lock = Any()

    /** Months are few and small; there is nothing to gain from evicting them. */
    private val monthMasks = HashMap<YearMonth, DayMask>()

    private val minuteMaps = lruCache<ChannelDay, MinuteMap>()

    private val segmentLists = lruCache<ChannelDay, List<RecordingSegment>>()

    /** Which days of [month] have recordings, asked once per month per session. */
    suspend fun monthMask(month: YearMonth): DayMask =
        cached(monthMasks, month) { transport.monthMask(month) }

    /** [channel]'s per-minute recording bitmap for [day]. */
    suspend fun minuteMap(channel: Int, day: LocalDate): MinuteMap =
        cached(minuteMaps, ChannelDay(channel, day)) { transport.minuteMap(channel, day) }

    /** [channel]'s recording files covering [day]. */
    suspend fun segments(channel: Int, day: LocalDate): List<RecordingSegment> =
        cached(segmentLists, ChannelDay(channel, day)) { transport.segments(channel, day) }

    /**
     * Forgets everything known about [day], on every channel — the minute maps and the segments.
     *
     * Not airtight: a fetch of [day] already in flight can finish after this returns and cache its
     * now-stale answer. Tolerated because the only caller is the midnight rollover, where the window
     * is one device round-trip wide; a refresh that must be exact should re-fetch and re-invalidate.
     */
    fun invalidateDay(day: LocalDate) {
        synchronized(lock) {
            (minuteMaps.keys + segmentLists.keys)
                .filter { it.day == day }
                .forEach { key ->
                    minuteMaps.remove(key)
                    segmentLists.remove(key)
                }
        }
    }

    /**
     * Forgets [month]'s day mask — the strip's answer about which days hold recordings. Deliberately
     * not [invalidateDay]'s job: that one is the midnight rollover's, and a rollover must not cost a
     * month query, while a refresh (or a rollover that turned the page of the month) must be able to
     * ask again — a day the device only started recording at 23:59 was an empty day a minute before.
     *
     * Same non-airtightness as [invalidateDay]: a fetch of [month] in flight can still cache its
     * answer.
     */
    fun invalidateMonth(month: YearMonth) {
        synchronized(lock) { monthMasks.remove(month) }
    }

    /** The cache-hit fast path, with the device call made well clear of the monitor. */
    private suspend fun <K, V> cached(cache: MutableMap<K, V>, key: K, fetch: suspend () -> V): V =
        synchronized(lock) { cache[key] } ?: fetch().also { fetched -> synchronized(lock) { cache[key] = fetched } }

    /** Access-ordered map that drops its least recently used entry past [LRU_CAPACITY]. */
    private fun <K, V> lruCache(): MutableMap<K, V> =
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > LRU_CAPACITY
        }

    private companion object {
        /**
         * Entries kept per per-day cache — enough for every channel of a month's browsing without
         * holding the whole archive. One number for both caches: they answer the same question ("what
         * does this channel-day look like") and are dropped together, so they age together.
         */
        const val LRU_CAPACITY = 60
    }
}
