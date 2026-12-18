package com.xmeye.client.domain

import java.time.LocalDateTime
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Virtual-time tests for latest-wins seek coalescing: a scrub burst must cost the device exactly one
 * seek, issued only after the user has held still for the quiet period.
 */
class SeekCoalescerTest {

    private val base = LocalDateTime.of(2026, 12, 15, 10, 0, 0)

    @Test
    fun latestWins() = runTest {
        val seen = mutableListOf<LocalDateTime>()
        val coalescer = SeekCoalescer(200.milliseconds, backgroundScope)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { coalescer.due.collect { seen += it } }

        coalescer.request(base.plusSeconds(10))
        coalescer.request(base.plusSeconds(20))
        coalescer.request(base.plusSeconds(30))
        runCurrent()
        advanceTimeBy(200)
        runCurrent()

        assertEquals("a burst must cost exactly one seek, and it must be the newest one", listOf(base.plusSeconds(30)), seen)
        collector.cancel()
    }

    @Test
    fun quietPeriodDelaysEmission() = runTest {
        val seen = mutableListOf<LocalDateTime>()
        val coalescer = SeekCoalescer(200.milliseconds, backgroundScope)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { coalescer.due.collect { seen += it } }

        coalescer.request(base.plusSeconds(15))
        runCurrent()
        advanceTimeBy(199) // 1ms short of the quiet period
        runCurrent()

        assertTrue("nothing may be emitted before the quiet period ends, got $seen", seen.isEmpty())

        advanceTimeBy(1)
        runCurrent()

        assertEquals("the seek must land once the user has held still", listOf(base.plusSeconds(15)), seen)
        collector.cancel()
    }

    @Test
    fun continuousScrubbingEmitsOnce() = runTest {
        val seen = mutableListOf<LocalDateTime>()
        val coalescer = SeekCoalescer(200.milliseconds, backgroundScope)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) { coalescer.due.collect { seen += it } }
        // A one-second scrub dragging towards 10:02:40, one request every 100ms.
        val targets = (1..10).map { base.plusSeconds(it * 16L) }

        targets.forEach { target ->
            coalescer.request(target)
            advanceTimeBy(100)
            runCurrent()
        }

        assertTrue("a moving finger must not reach the device, got $seen", seen.isEmpty())

        advanceTimeBy(200) // the last request's own quiet period
        runCurrent()

        assertEquals("a whole scrub must cost one seek, at the final position", listOf(targets.last()), seen)
        collector.cancel()
    }
}
