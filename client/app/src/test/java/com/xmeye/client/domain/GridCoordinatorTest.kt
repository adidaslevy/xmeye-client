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
import com.xmeye.client.transport.TransportException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One recording day; every test plays the same one. */
private val DAY = LocalDate.of(2026, 12, 15)

/** Virtual-time tests for the viewport policy: which cells play, which stop, and when. */
@OptIn(ExperimentalCoroutinesApi::class)
class GridCoordinatorTest {

    private val handles = FakeHandles()

    /** A coordinator on virtual time: fakes open the handles, the grace period is short enough to cross. */
    private fun TestScope.grid(
        scope: CoroutineScope = backgroundScope,
        maxConcurrent: Int = 8,
        gracePeriod: Duration = 3.seconds,
        surfaceFor: (Int) -> Any? = { Any() },
        ioDispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): GridCoordinator = GridCoordinator(
        transport = FakeTransport(),
        day = DAY,
        scope = scope,
        maxConcurrent = maxConcurrent,
        gracePeriod = gracePeriod,
        ioDispatcher = ioDispatcher,
        // No Surface can be built on the JVM, so the cells render into plain objects and the factory ignores them.
        surfaceFor = surfaceFor,
        openHandle = { channel, day, at, _, stream -> handles.open(channel, day, at, stream) },
    )

    @Test
    fun visibleCellsPlay() = runTest {
        val grid = grid()

        grid.setVisible(listOf(1, 2, 3, 4))
        runCurrent()

        assertEquals("every visible cell gets a player", listOf(1, 2, 3, 4), handles.opened.map { it.channel })
        assertTrue("grid cells play the cheap SUB stream", handles.opened.all { it.stream == PlaybackStream.SUB })
    }

    @Test
    fun invisibleStopsAfterGrace() = runTest {
        val grid = grid(gracePeriod = 500.milliseconds)
        grid.setVisible(listOf(1, 2, 3, 4))
        runCurrent()

        grid.setVisible(listOf(1, 2))
        runCurrent()

        advanceTimeBy(499.milliseconds) // still inside the grace window
        runCurrent()
        assertTrue(
            "a fling must not stop the players it just left",
            handles.opened.none { it.stops.isNotEmpty() },
        )

        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertEquals(
            "the dropped cells stop once the grace period passes",
            listOf(3, 4),
            handles.opened.filter { it.stops.isNotEmpty() }.map { it.channel },
        )
        assertEquals(
            "each of them exactly once — the coordinator owns the open/stop pairing",
            listOf(1, 1),
            handles.opened.filter { it.stops.isNotEmpty() }.map { it.stops.size },
        )
        assertEquals(
            "the grid was under the cap, so grace was honored and nothing was evicted early",
            4,
            handles.opened.size,
        )
    }

    @Test
    fun starvationDegradesVisibleLast() = runTest {
        val grid = grid(maxConcurrent = 2, gracePeriod = 3.seconds)

        grid.setVisible(listOf(1, 2, 3, 4))
        runCurrent()

        assertEquals(
            "only the lower-indexed visible cells may play",
            listOf(1, 2),
            handles.opened.map { it.channel },
        )

        grid.setVisible(listOf(3, 2, 1))
        runCurrent()

        assertEquals("cell 3 takes over the slot its turn frees up", 3, handles.opened.last().channel)
        assertEquals(
            "a cell the cap degrades stops at once instead of buffering",
            listOf(1),
            handles.opened.filter { it.stops.isNotEmpty() }.map { it.channel },
        )
    }

    @Test
    fun seekAllHitsEveryHandle() = runTest {
        val grid = grid()
        grid.setVisible(listOf(1, 2, 3))
        runCurrent()

        val target = LocalDateTime.of(2026, 12, 15, 14, 32, 0)
        grid.seekAll(target)
        runCurrent()
        assertTrue(
            "the seek waits out the coalescer's quiet period",
            handles.opened.all { it.seeks.isEmpty() },
        )

        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals(
            "every playing handle receives the same target, once",
            List(3) { target },
            handles.opened.map { it.seeks.single() },
        )
        assertEquals("the target is also where new cells start", target, grid.targetClock.value)
    }

    @Test
    fun sharedPositionTracksMax() = runTest {
        val grid = grid()
        grid.setVisible(listOf(1, 2))
        runCurrent()

        assertNull("no device has reported yet", grid.sharedPosition.value)

        handles.opened[0].position.value = LocalDateTime.of(2026, 12, 15, 10, 0, 0)
        handles.opened[1].position.value = LocalDateTime.of(2026, 12, 15, 10, 5, 0)
        runCurrent()

        assertEquals(
            "the grid clock is the furthest-ahead live cell",
            LocalDateTime.of(2026, 12, 15, 10, 5, 0),
            grid.sharedPosition.value,
        )
    }

    @Test
    fun capCoversLiveHandlesEvictingTheLongestGraced() = runTest {
        val grid = grid(maxConcurrent = 2, gracePeriod = 10.seconds)
        grid.setVisible(listOf(1, 2))
        runCurrent()

        // Both cells fling off-screen while two new ones arrive: they are still in grace and hold
        // both slots between them.
        grid.setVisible(listOf(3, 4))
        runCurrent()

        assertEquals(
            "the longest-graced off-screen cells give up their slots first",
            listOf(1, 2),
            handles.opened.filter { it.stops.isNotEmpty() }.map { it.channel },
        )
        assertEquals(
            "the newly visible cells play, degraded last and only if nothing can be evicted",
            listOf(3, 4),
            handles.opened.filter { it.stops.isEmpty() }.map { it.channel },
        )
        assertEquals("the cap still holds afterwards", 4, handles.opened.size)
    }

    @Test
    fun refusedControlDoesNotKillTheCell() = runTest {
        val grid = grid(gracePeriod = 500.milliseconds)
        grid.setVisible(listOf(1))
        runCurrent()
        val cell = handles.opened.single()
        cell.seekError = TransportException(-22, "seek refused")
        cell.pauseError = TransportException(-23, "pause refused")
        val refusals = mutableListOf<Throwable>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            grid.cellFailures.collect { failure -> refusals += failure }
        }

        val first = LocalDateTime.of(2026, 12, 15, 14, 32, 0)
        grid.seekAll(first)
        advanceTimeBy(1.seconds)
        runCurrent()
        grid.pauseAll()
        runCurrent()

        assertEquals("both refusals are reported, not swallowed", 2, refusals.size)

        // The actor survived, so the next control still reaches the device.
        val second = LocalDateTime.of(2026, 12, 15, 15, 0, 0)
        grid.seekAll(second)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(
            "the cell keeps playing across a refused control",
            listOf(first, second),
            cell.seeks,
        )

        grid.setVisible(emptyList())
        advanceTimeBy(500.milliseconds)
        runCurrent()
        assertEquals("and the open/stop pairing still holds", 1, cell.stops.size)
    }

    @Test
    fun cancelledScopeStopsEveryLiveHandleExactlyOnce() = runTest {
        val gridScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        grid(scope = gridScope).setVisible(listOf(1, 2))
        runCurrent()
        assertEquals(2, handles.opened.size)

        gridScope.cancel() // the screen the grid lives on goes away with players still running
        runCurrent()

        assertEquals(
            "no handle may outlive the scope that opened it",
            listOf(1, 1),
            handles.opened.map { it.stops.size },
        )
    }

    @Test
    fun lateReportFromAStoppedCellDoesNotRaiseTheGridClock() = runTest {
        val grid = grid(gracePeriod = 500.milliseconds)
        grid.setVisible(listOf(1, 2))
        runCurrent()
        handles.opened[0].position.value = LocalDateTime.of(2026, 12, 15, 10, 0, 0)
        handles.opened[1].position.value = LocalDateTime.of(2026, 12, 15, 10, 5, 0)
        runCurrent()
        assertEquals(LocalDateTime.of(2026, 12, 15, 10, 5, 0), grid.sharedPosition.value)

        val gate = CompletableDeferred<Unit>()
        handles.opened[0].stopGate = gate
        grid.setVisible(listOf(2))
        runCurrent()
        advanceTimeBy(500.milliseconds) // cell 1's stop parks on the gate
        runCurrent()
        handles.opened[0].position.value = LocalDateTime.of(2026, 12, 15, 10, 30, 0) // straggler report
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals(
            "a report from a handle that has stopped must not become the grid clock",
            LocalDateTime.of(2026, 12, 15, 10, 5, 0),
            grid.sharedPosition.value,
        )
    }

    @Test
    fun attachOpensAVisibleCellThatWasWaitingForItsSurface() = runTest {
        val grid = grid(surfaceFor = { null }) // the grid's views have not made their surfaces yet
        grid.setVisible(listOf(1, 2))
        runCurrent()
        assertTrue("nothing renders into nothing", handles.opened.isEmpty())

        grid.attach(1, Any())
        runCurrent()
        assertEquals("the cell that was handed a surface opens", listOf(1), handles.opened.map { it.channel })

        grid.attach(2, Any())
        runCurrent()
        assertEquals("the second one follows as soon as it has its own", listOf(1, 2), handles.opened.map { it.channel })
    }

    @Test
    fun fullscreenOpenStopsTheGridAndTakesOver() = runTest {
        val grid = grid()
        grid.setVisible(listOf(1, 2, 3))
        runCurrent()

        grid.open(channel = 2, at = LocalTime.of(14, 30), surface = Any(), stream = PlaybackStream.MAIN)
        runCurrent()

        assertEquals(
            "the grid players stop: the fullscreen camera takes the device's whole budget",
            listOf(1, 1, 1),
            handles.opened.filter { it.stream == PlaybackStream.SUB }.map { it.stops.size },
        )
        val fullscreen = handles.opened.last()
        assertEquals("it is the camera that was asked for", 2, fullscreen.channel)
        assertEquals("it starts where the caller said", LocalTime.of(14, 30), fullscreen.startAt)
        assertEquals("on the stream the caller said", PlaybackStream.MAIN, fullscreen.stream)
        assertEquals("it plays instead of the grid, not on top of it", listOf(1, 2, 3, 2), handles.opened.map { it.channel })
    }

    @Test
    fun aSecondFullscreenOpenReplacesTheFirst() = runTest {
        val grid = grid()
        grid.open(1, LocalTime.of(9, 0), Any(), PlaybackStream.MAIN)
        runCurrent()
        grid.open(2, LocalTime.of(10, 0), Any(), PlaybackStream.SUB)
        runCurrent()

        assertEquals(
            "the first fullscreen player stops when the second takes over",
            1,
            handles.opened.first().stops.size,
        )
        assertEquals("only the second one plays", listOf(1, 2), handles.opened.map { it.channel })
        assertEquals("and it is still playing", 0, handles.opened.last().stops.size)
    }

    @Test
    fun fullscreenPlayerIsNotTheGridsToSpend() = runTest {
        val grid = grid(maxConcurrent = 1)
        grid.open(2, LocalTime.of(9, 0), Any(), PlaybackStream.MAIN)
        runCurrent()

        grid.setVisible(listOf(4))
        runCurrent()

        assertEquals("the fullscreen player keeps playing", 0, handles.opened.first().stops.size)
        assertEquals(
            "it holds the device's slot, so the visible grid cell degrades instead of stealing it",
            listOf(2),
            handles.opened.map { it.channel },
        )
    }

    @Test
    fun backToBackScrollsCannotOverAdmit() = runTest {
        val grid = grid(maxConcurrent = 2)
        grid.setVisible(listOf(1, 2))
        grid.setVisible(listOf(3, 4)) // lands in the same frame, before any open has come back
        runCurrent()

        assertEquals(
            "the second scroll must see the first one's reservations, not an empty ledger",
            listOf(3, 4),
            handles.opened.filter { it.stops.isEmpty() }.map { it.channel },
        )
        assertEquals(
            "and it takes back the slots the first one granted",
            listOf(1, 1),
            handles.opened.take(2).map { it.stops.size },
        )
    }

    @Test
    fun aReusedChannelKeepsItsSlotAcrossATeardown() = runTest {
        val grid = grid(maxConcurrent = 3, gracePeriod = 500.milliseconds)
        grid.setVisible(listOf(1, 2))
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        handles.opened[1].stopGate = gate // ch2's first cell parks in the middle of its stop

        grid.setVisible(listOf(1)) // ch2 flings off-screen and its teardown begins
        advanceTimeBy(500.milliseconds)
        runCurrent()

        grid.stopAll() // the fullscreen screen takes over
        grid.setVisible(listOf(2)) // and the grid is back before that teardown has landed
        runCurrent()
        assertEquals("ch2 plays again on a fresh handle", 3, handles.opened.size)

        gate.complete(Unit) // the old teardown finally lands
        runCurrent()

        assertEquals(
            "the old cell's teardown takes its own slot, never the reused channel's",
            1,
            handles.opened.count { it.stops.isEmpty() },
        )
        grid.setVisible(listOf(3))
        runCurrent()
        assertEquals(
            "so the ledger still counts the reused cell and the next scroll plans against it",
            2,
            handles.opened.count { it.stops.isEmpty() },
        )
    }

    @Test
    fun anUnexpectedFaultDoesNotZombifyTheCell() = runTest {
        val grid = grid(gracePeriod = 500.milliseconds)
        grid.setVisible(listOf(1))
        runCurrent()
        val cell = handles.opened.single()
        cell.seekFault = IllegalStateException("bridge blew up mid-call")
        val faults = mutableListOf<Throwable>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            grid.cellFailures.collect { failure -> faults += failure }
        }

        val first = LocalDateTime.of(2026, 12, 15, 14, 32, 0)
        grid.seekAll(first)
        advanceTimeBy(1.seconds)
        runCurrent()

        assertEquals("the fault is reported", 1, faults.size)

        cell.seekFault = null
        val second = LocalDateTime.of(2026, 12, 15, 15, 0, 0)
        grid.seekAll(second)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(
            "the actor is still draining its mailbox afterwards",
            listOf(first, second),
            cell.seeks,
        )
    }

    @Test
    fun controlRacingAStopNeverReachesTheVendor() = runTest {
        val grid = grid(gracePeriod = 500.milliseconds)
        grid.setVisible(listOf(1))
        runCurrent()
        val cell = handles.opened.single()
        val gate = CompletableDeferred<Unit>()
        cell.stopGate = gate

        grid.setVisible(emptyList())
        runCurrent()
        advanceTimeBy(500.milliseconds)
        runCurrent()
        assertEquals("the stop is in flight", 1, cell.stops.size)

        grid.pauseAll() // a control issued while that stop is still parked
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertEquals("still exactly one stop once it lands", 1, cell.stops.size)
        assertTrue(
            "a control racing a stop must not be attempted at all",
            cell.pauses.isEmpty() && cell.seeks.isEmpty(),
        )
    }

    @Test
    fun stopAllStopsEveryOpenHandleExactlyOnce() = runTest {
        val grid = grid()
        grid.setVisible(listOf(1, 2, 3))
        runCurrent()

        grid.stopAll()
        runCurrent()

        assertEquals("every opened handle is stopped exactly once", listOf(1, 1, 1), handles.opened.map { it.stops.size })
        assertNull("no live device is left to reconcile", grid.sharedPosition.value)
    }

    // ---- the day the coordinator opens on -----------------------------------

    @Test
    fun anOpenAfterADayChangePlaysTheDayThatChangedTo() = runTest {
        val next = DAY.plusDays(1)
        val grid = grid()

        grid.setVisible(listOf(1))
        runCurrent()
        assertEquals("precondition: the coordinator opens the day it was built with", listOf(DAY), handles.opened.map { it.day })

        grid.changeDay(next)
        grid.setVisible(listOf(2))
        runCurrent()

        assertEquals(
            "a re-open after a day change must play the day the user picked: a handle opened on " +
                "the old day's window would put yesterday's recording behind a cursor on today's",
            listOf(DAY, next),
            handles.opened.map { it.day },
        )
        val reopened = handles.opened.last()
        assertEquals("and it starts where the new day's clock is", LocalTime.MIDNIGHT, reopened.startAt)
    }

    @Test
    fun aDayChangedWhileAnOpenIsInFlightAppliesToThatOpen() = runTest {
        val next = DAY.plusDays(1)
        val io = HoldOneDispatcher() // parks the open mid-hop: it is "on the io thread" and not back yet
        val grid = grid(ioDispatcher = io)

        io.holdNext()
        grid.setVisible(listOf(1))
        runCurrent()
        assertEquals("precondition: the open is parked inside the io hop", 1, io.parkedCount)

        grid.changeDay(next) // the main thread moves the day while that open is still out
        io.release()
        runCurrent()

        assertEquals(
            "the open that was in flight when the day changed must carry the day it is now: the " +
                "day is read at the device call, on the io side of the hop, never earlier",
            listOf(next),
            handles.opened.map { it.day },
        )
    }

    @Test
    fun aDayChangeForgetsTheTimeTheOldDayWasSoughtTo() = runTest {
        val next = DAY.plusDays(1)
        val grid = grid()
        grid.setVisible(listOf(1))
        runCurrent()

        val sought = LocalDateTime.of(2026, 12, 15, 14, 30, 0)
        grid.seekAll(sought)
        assertEquals("precondition: the seek moved the grid's clock", sought, grid.targetClock.value)

        grid.changeDay(next)
        grid.setVisible(listOf(2))
        runCurrent()

        assertNull(
            "a new day is not where the old day was sought to: the clock it was sought to belongs " +
                "to the day just left",
            grid.targetClock.value,
        )
        assertEquals(
            "so a re-open starts at the new day's midnight (GRID_START) — not at the old seek's " +
                "time-of-day while the cursor the user sees sits at midnight",
            LocalTime.MIDNIGHT,
            handles.opened.last().startAt,
        )
    }

    // ---- capture -------------------------------------------------------------

    @Test
    fun aCaptureReachesOnlyTheFullscreenPlayer() = runTest {
        val grid = grid()
        grid.setVisible(listOf(1, 2, 3))
        runCurrent()
        grid.open(channel = 2, at = LocalTime.of(14, 30), surface = Any(), stream = PlaybackStream.MAIN)
        runCurrent()
        val scratch = java.nio.file.Path.of("/data/captures/snapshot-1.jpg")

        val taken = grid.snapshot(scratch)
        runCurrent()

        assertTrue("the device took the ask", taken)
        val fullscreen = handles.opened.last()
        assertEquals(
            "the fullscreen player is the one the capture addresses — the grid's players are not " +
                "part of a capture the detail screen asked for",
            listOf(scratch.toString()),
            fullscreen.snapshots,
        )
        assertTrue(handles.opened.none { it !== fullscreen && (it.snapshots.isNotEmpty() || it.records.isNotEmpty()) })
    }

    @Test
    fun aClipToggleIsTwoAsksAndOneFile() = runTest {
        val grid = grid()
        grid.open(1, LocalTime.MIDNIGHT, Any(), PlaybackStream.MAIN)
        runCurrent()
        val scratch = java.nio.file.Path.of("/data/captures/clip-1.mp4")

        assertTrue(grid.recordStart(scratch))
        runCurrent()
        assertTrue(grid.recordStop())
        runCurrent()

        assertEquals(
            "the engine writes the one file from the start to the stop",
            listOf(scratch.toString()),
            handles.opened.last().records,
        )
        assertEquals("the stop carries no file of its own", 1, handles.opened.last().recordStops)
    }

    @Test
    fun aCaptureWithNothingFullscreenAnswersFalse() = runTest {
        val grid = grid()

        assertFalse("there is no player to ask, so nothing was taken", grid.snapshot(java.nio.file.Path.of("/tmp/x.jpg")))
        assertFalse(grid.recordStop())
        runCurrent()
        assertTrue("and nothing reached the device", handles.opened.isEmpty())
    }

    @Test
    fun aRefusedCaptureAnswersFalseRatherThanThrowing() = runTest {
        val grid = grid()
        grid.open(1, LocalTime.MIDNIGHT, Any(), PlaybackStream.MAIN)
        runCurrent()
        handles.opened.last().captureError = TransportException(-13, "snapshot refused")

        assertFalse(
            "the asker is waiting on an answer, and a refusal is an answer",
            grid.snapshot(java.nio.file.Path.of("/data/captures/snapshot-1.jpg")),
        )
    }

    @Test
    fun aCaptureInFlightIsAnsweredBeforeTheStopBehindIt() = runTest {
        val grid = grid()
        grid.open(1, LocalTime.MIDNIGHT, Any(), PlaybackStream.MAIN)
        runCurrent()
        val player = handles.opened.last()
        val gate = CompletableDeferred<Unit>()
        player.captureGate = gate // the snapshot parks inside the device call
        val answer = CompletableDeferred<Boolean>()
        backgroundScope.launch { answer.complete(grid.snapshot(java.nio.file.Path.of("/data/captures/s.jpg"))) }
        runCurrent()
        assertTrue("precondition: the ask is in flight", !answer.isCompleted)

        grid.stopAll() // leaving the detail, while its capture is still being taken
        runCurrent()
        assertTrue("the stop waits: the ask is still unanswered, and the cell is not closed", !answer.isCompleted)

        gate.complete(Unit)
        runCurrent()

        assertEquals("the answer arrives before the stop that followed it", true, answer.await())
        assertEquals("and the stop then closes the player", 1, player.stops.size)
    }

    @Test
    fun anErrorFromTheDeviceAnswersTheAskAndKeepsTheCellUsable() = runTest {
        val grid = grid()
        grid.open(1, LocalTime.MIDNIGHT, Any(), PlaybackStream.MAIN)
        runCurrent()
        val player = handles.opened.last()
        val failures = mutableListOf<Throwable>()
        backgroundScope.launch { grid.cellFailures.collect { failures += it } }
        runCurrent() // subscribed before anything can be emitted to it
        player.captureFault = UnsatisfiedLinkError("MediaSnapImage not linked")
        val answer = CompletableDeferred<Boolean>()
        backgroundScope.launch { answer.complete(grid.snapshot(java.nio.file.Path.of("/data/captures/s.jpg"))) }
        runCurrent()
        runCurrent() // the second lets the answer reach the parked asker

        assertTrue(
            "the asker is answered — an Error that escaped would leave it and its buttons waiting forever",
            answer.isCompleted,
        )
        assertFalse("and it is answered false: a capture that blew up is one that did not happen", answer.await())
        assertEquals(
            "the fault is reported where every other infrastructure fault goes — the answer cannot " +
                "say what blew up",
            1,
            failures.size,
        )

        player.captureFault = null
        assertTrue("the cell survived the Error, and the next ask still reaches the device", grid.recordStop())
        runCurrent()
        assertEquals("that ask was taken, not dropped by a dead mailbox", 1, player.recordStops)
    }

    // ---- helpers -----------------------------------------------------------

    /** Records every control the coordinator issues, whether the handle believes itself stopped or not. */
    private class FakeHandle(
        override val channel: Int,
        val day: LocalDate,
        val startAt: LocalTime,
        val stream: PlaybackStream,
    ) : PlaybackHandle {
        val position = MutableStateFlow<LocalDateTime?>(null)
        override val devicePosition: StateFlow<LocalDateTime?> = position
        override val ended: MutableSharedFlow<Unit> = MutableSharedFlow()

        val seeks = mutableListOf<LocalDateTime>()
        val pauses = mutableListOf<Unit>()
        val resumes = mutableListOf<Unit>()
        val stops = mutableListOf<Unit>()
        val snapshots = mutableListOf<String>()
        val records = mutableListOf<String>()
        var recordStops = 0

        /** Set, the control is attempted and then refused — what a negative vendor return looks like. */
        var seekError: TransportException? = null
        var pauseError: TransportException? = null

        /** Set, the capture is attempted and then refused — the vendor's negative return, as a fault. */
        var captureError: TransportException? = null

        /** Set, the capture explodes instead of answering — a bridge/native fault, not a refusal. */
        var captureFault: Throwable? = null

        /** Set, the control explodes instead of answering — a bridge fault, not a vendor refusal. */
        var seekFault: Throwable? = null

        /** Parks [stop] so a test can hold it in flight while it issues a control against the same handle. */
        var stopGate: CompletableDeferred<Unit>? = null

        /** Parks any capture, the same way — the ask is in flight while the test moves the grid. */
        var captureGate: CompletableDeferred<Unit>? = null

        override suspend fun seekTo(t: LocalDateTime) {
            seeks += t
            seekError?.let { throw it }
            seekFault?.let { throw it }
        }

        override suspend fun pause() {
            pauses += Unit
            pauseError?.let { throw it }
        }

        override suspend fun resume() {
            resumes += Unit
        }

        override suspend fun setSpeed(speed: Int) = Unit

        override suspend fun snapshotTo(path: String) {
            snapshots += path
            captureGate?.await()
            captureError?.let { throw it }
            captureFault?.let { throw it }
        }

        override suspend fun recordStartTo(path: String) {
            records += path
            captureGate?.await()
            captureError?.let { throw it }
            captureFault?.let { throw it }
        }

        override suspend fun recordStop() {
            recordStops += 1
            captureGate?.await()
            captureError?.let { throw it }
            captureFault?.let { throw it }
        }

        override suspend fun stop() {
            stops += Unit
            stopGate?.await()
        }
    }

    private class FakeHandles {
        val opened = mutableListOf<FakeHandle>()

        fun open(channel: Int, day: LocalDate, at: LocalTime, stream: PlaybackStream): PlaybackHandle =
            FakeHandle(channel, day, at, stream).also { opened += it }
    }

    /** Stand-in transport: these tests open through the injected factory, never through it. */
    private class FakeTransport : Transport {
        override suspend fun login(device: DeviceCredentials): List<Channel> = error("not used")
        override suspend fun monthMask(month: YearMonth): DayMask = error("not used")
        override suspend fun minuteMap(channel: Int, day: LocalDate): MinuteMap = error("not used")
        override suspend fun segments(channel: Int, day: LocalDate): List<RecordingSegment> = error("not used")
        override fun openPlayback(
            channel: Int,
            day: LocalDate,
            startAt: LocalTime,
            surface: Surface,
            stream: PlaybackStream,
        ): PlaybackHandle = error("the coordinator must open through the injected factory")
    }
}
