package com.xmeye.client.ui.playback

import android.view.Surface
import com.xmeye.client.domain.CalendarRepository
import com.xmeye.client.domain.Captures
import com.xmeye.client.domain.CaptureKind
import com.xmeye.client.domain.GridCoordinator
import com.xmeye.client.domain.FakeImage
import com.xmeye.client.domain.ONE_BY_ONE_JPEG
import com.xmeye.client.domain.ThumbApi
import com.xmeye.client.domain.ThumbCache
import com.xmeye.client.domain.model.MinuteMap
import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.DayMask
import com.xmeye.client.transport.DeviceCredentials
import com.xmeye.client.transport.PlaybackHandle
import com.xmeye.client.transport.PlaybackStream
import com.xmeye.client.transport.RecordingSegment
import com.xmeye.client.transport.Transport
import com.xmeye.client.transport.TransportException
import com.xmeye.client.ui.playback.timeline.TimelineState
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The two races the screen's own lifecycle creates, on virtual time:
 *
 * - two quick channel selects whose fetches complete out of order — the stale one must not put its
 *   channel's bitmap on the newer channel's screen;
 * - a rotation, where the retired composition's `surfaceDestroyed` and `stop` land *after* the new
 *   composition's `surfaceCreated` — neither may blank the live surface nor stop the player it just
 *   opened (a black cell nothing would ever bring back).
 *
 * The device calls are gated, so the test decides the completion order; the coordinator runs on the
 * test dispatcher, so `runCurrent()` drains its cell actors exactly as [GridCoordinatorTest] does.
 *
 * The scrub bubble's own two behaviours are here too — the fetch happens on scrub *idle*, and the
 * bubble is the finger's, not the cursor's.
 *
 * And so is the grid page, which is this same ViewModel playing many cameras at once: the viewport's
 * reading order is the order the coordinator admits from, a cell scrolled off stops once its grace
 * passes, a retired cell cannot steal its channel out of the plan, a cell without a surface is a
 * placeholder and not a failure, and the fullscreen swap is a hand-over that leaves the grid nothing
 * to stop twice and brings it back at the clock it left behind.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelTest {

    private val day = PLAYED_DAY

    /** The days the strip can pick, one with recordings and one without. */
    private val otherDay = PLAYED_DAY.plusDays(3)
    private val thirdDay = PLAYED_DAY.plusDays(6)
    private val emptyDay = PLAYED_DAY.plusDays(9)

    /** The day the device is on while the screen plays yesterday, and the day that begins at midnight. */
    private val rolloverDay = PLAYED_DAY.plusDays(1)

    /** The strip browses the month the screen opened in. */
    private val month = YearMonth.from(PLAYED_DAY)

    @get:Rule val tempFolder = TemporaryFolder()

    /** Each composition's cell identity and its surface, as the screen would hand them over. */
    private val cellA = Any()
    private val cellB = Any()
    private val surfaceA = "surface A"
    private val surfaceB = "surface B"

    /** Every coordinator the tests built, latest last: the shared clock and the opens read off it. */
    private val coordinators = mutableListOf<GridCoordinator>()

    @Test
    fun selectShowsOnlyTheLastChannelItAskedFor() = runTest {
        val transport = FakeTransport()
        val viewModel = viewModel(transport)

        viewModel.select(1)
        viewModel.select(2)
        runCurrent()
        assertNull("neither fetch has come back yet", viewModel.timeline.minuteMap.value)

        transport.release(channel = 2) // the newer channel answers first
        runCurrent()
        assertEquals(
            "the newest channel's bitmap is the one on screen",
            recordedMinutesFor(2),
            viewModel.timeline.minuteMap.value?.recordedMinutes,
        )

        transport.release(channel = 1) // the older channel's fetch lands last
        runCurrent()
        assertEquals(
            "a slow fetch for a channel the user has already left must not overwrite it",
            recordedMinutesFor(2),
            viewModel.timeline.minuteMap.value?.recordedMinutes,
        )
        assertNull("nor leave its own answer's failure behind", viewModel.failure.value)
    }

    @Test
    fun aRetiredCellCannotBlankTheLiveSurface() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)

        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        viewModel.onSurfaceAvailable(surfaceB, cellB) // the rotation's new cell, already playing
        runCurrent()
        assertEquals(surfaceB, handles.opened.last().surface)

        viewModel.onSurfaceDestroyed(cellA) // the retired composition's callback, late
        runCurrent()

        val opensBefore = handles.opened.size
        viewModel.toggleStream()
        runCurrent()
        assertEquals(
            "a stale surfaceDestroyed must not blank the surface the live cell handed over: " +
                "it would make the next stream toggle a silent no-op",
            opensBefore + 1,
            handles.opened.size,
        )
        assertEquals(surfaceB, handles.opened.last().surface)
    }

    @Test
    fun aRetiredCellCannotStopThePlayerTheLiveCellOpened() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)

        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        viewModel.onSurfaceAvailable(surfaceB, cellB)
        runCurrent()
        assertEquals(
            "opening the live cell is what stopped the previous player, exactly once",
            listOf(1, 0),
            handles.opened.map { it.stops.size },
        )

        viewModel.stop(cellA) // the retired composition's DisposableEffect, late
        runCurrent()
        assertTrue(
            "a stop from a cell that no longer owns the surface must not kill the live player",
            handles.opened.last().stops.isEmpty(),
        )

        viewModel.stop(cellB) // leaving the screen with the live cell still stops it
        runCurrent()
        assertEquals("the live cell's own stop is the one that reaches the device", 1, handles.opened.last().stops.size)
    }

    @Test
    fun scrubIdleFetchesTheThumbnailUnderTheFinger() = runTest {
        val api = ThumbApi()
        val viewModel = viewModel(FakeTransport(), thumbs = thumbCache(api, StandardTestDispatcher(testScheduler)))

        viewModel.scrubBy(deltaPx = 90f, pxPerMinute = 1f) // an hour and a half into the day
        viewModel.onScrubMove()
        runCurrent()

        assertEquals(
            "the bubble opens pinned to the cursor, imageless until the fetch lands",
            viewModel.timeline.cursor.value,
            viewModel.preview.value?.at,
        )
        assertNull(viewModel.preview.value?.image)
        assertEquals(
            "opening the bubble warms the second it landed on, while the finger is still down",
            1,
            api.downloads.size,
        )
        assertTrue(api.downloads.single().answered) // the device wrote its JPEG; the answer is on disk

        advanceTimeBy(PlaybackViewModel.SCRUB_IDLE) // the finger's stillness expires
        runCurrent()

        assertEquals(
            "the settled position's image reaches the bubble",
            FakeImage(ONE_BY_ONE_JPEG),
            viewModel.preview.value?.image,
        )
        assertEquals(
            "the idle fetch joins the prefetch, or hits its disk copy — one download in total",
            1,
            api.downloads.size,
        )
    }

    @Test
    fun aDragRetargetsTheBubbleAndTheFingerUpClosesIt() = runTest {
        val viewModel = viewModel(FakeTransport(), thumbs = thumbCache(ThumbApi(), StandardTestDispatcher(testScheduler)))

        viewModel.scrubBy(deltaPx = 60f, pxPerMinute = 1f)
        viewModel.onScrubMove()
        viewModel.scrubBy(deltaPx = 30f, pxPerMinute = 1f) // the finger keeps moving
        viewModel.onScrubMove()
        runCurrent()

        assertEquals(
            "the bubble follows the newest cursor, not where the gesture began",
            viewModel.timeline.cursor.value,
            viewModel.preview.value?.at,
        )

        viewModel.onScrubEnd()
        runCurrent()

        assertNull("the finger left the timeline, so the bubble goes with it", viewModel.preview.value)
    }

    @Test
    fun aFetchStillRunningWhenTheFingerLeavesRepublishesNothing() = runTest {
        val api = ThumbApi()
        api.answersOnCall = false // the device is slow: the idle fetch parks in its arrival wait
        val viewModel = viewModel(FakeTransport(), thumbs = thumbCache(api, StandardTestDispatcher(testScheduler)))

        viewModel.scrubBy(deltaPx = 60f, pxPerMinute = 1f)
        viewModel.onScrubMove()
        advanceTimeBy(PlaybackViewModel.SCRUB_IDLE) // the idle fetch starts, and parks on the JPEG
        runCurrent()
        assertEquals(1, api.downloads.size) // the prefetch and the idle fetch are the same download

        viewModel.onScrubEnd() // the finger leaves while the download is still in flight
        runCurrent()
        assertNull(viewModel.preview.value)

        api.writeLast() // the device answers, late — after the bubble is already gone
        advanceTimeBy(PlaybackViewModel.SCRUB_IDLE) // and another idle window expires for good measure
        runCurrent()

        assertNull(
            "a fetch that outlived the finger must not reopen the bubble at its old pin",
            viewModel.preview.value,
        )
        assertEquals("nor does the late answer cost a second download", 1, api.downloads.size)
    }

    // ---- the grid page and its fullscreen swap ------------------------------

    @Test
    fun theViewportPlaysTheTopOfTheScreenWhenTheCapRunsOut() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open, maxConcurrent = 1)
        val grid = GridUi(viewModel)

        grid.attachSurfaces()
        // Laid out in *reverse* device order, so the plan's order cannot be the channel order.
        grid.place(3, left = 0f, top = 0f)
        grid.place(2, left = 500f, top = 0f)
        grid.place(1, left = 0f, top = 300f)
        grid.place(0, left = 500f, top = 300f)
        runCurrent()

        assertEquals(
            "reading order is the order the coordinator admits from: with one slot to give, the " +
                "cell at the top left of the viewport is the one that plays, whatever its channel number",
            listOf(3),
            handles.opened.map { it.channel },
        )

        grid.place(3, left = 0f, top = 5000f) // the top cell scrolls off; the viewport still holds three
        runCurrent()

        assertEquals(
            "and the next cell in reading order is the one that takes its slot",
            listOf(3, 2),
            handles.opened.map { it.channel },
        )
    }

    @Test
    fun aCellScrolledOffStopsOnceItsGracePasses() = runTest {
        val handles = Handles()
        val grace = 500.milliseconds
        val viewModel = viewModel(FakeTransport(), handles::open, gracePeriod = grace)
        val grid = GridUi(viewModel)

        grid.place(0, left = 0f, top = 0f)
        grid.place(1, left = 500f, top = 0f)
        grid.attachSurfaces()
        runCurrent()
        assertEquals(2, handles.opened.size)

        grid.place(1, left = 500f, top = 5000f) // the fling takes it out of the viewport
        runCurrent()
        assertTrue("nothing stops while it is still inside the grace period", handles.opened.none { it.stops.isNotEmpty() })

        advanceTimeBy(grace)
        runCurrent()

        assertEquals(
            "the scrolled-off cell is the one that stops",
            listOf(1),
            handles.opened.filter { it.stops.isNotEmpty() }.map { it.channel },
        )
    }

    @Test
    fun aRetiredCellCannotStealItsChannelOutOfThePlan() = runTest {
        val handles = Handles()
        val grace = 500.milliseconds
        val viewModel = viewModel(FakeTransport(), handles::open, gracePeriod = grace)
        val grid = GridUi(viewModel)
        grid.place(1, left = 500f, top = 0f)
        grid.attachSurfaces()
        runCurrent()

        // A retired composition's cell, laid out after its successor already registered, then torn
        // down — the order a rotation produces and nobody controls.
        val stale = Any()
        viewModel.onCellPositioned(stale, channel = 1, bounds = Bounds(500f, 0f, 500f + CELL, CELL))
        runCurrent()
        viewModel.onGridCellDisposed(stale)
        runCurrent()
        advanceTimeBy(grace)
        runCurrent()

        assertTrue(
            "the live cell's bounds must survive a stale cell's teardown: the channel stays visible " +
                "and keeps its player",
            handles.opened.single().stops.isEmpty(),
        )
    }

    @Test
    fun aCellWithoutItsSurfaceIsAPlaceholderNotAFailure() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        val grid = GridUi(viewModel)

        grid.place(0, left = 0f, top = 0f) // admitted; the SurfaceView's surface has not arrived yet
        runCurrent()

        assertEquals(
            "the coordinator tells us the cell is waiting, and that is what the cell draws",
            setOf(0),
            viewModel.waitingForSurface.value,
        )
        assertNull("a frame of waiting is not something gone wrong", viewModel.failure.value)

        grid.attach(0, "surface 0")
        runCurrent()

        assertEquals("the surface opens the cell that was waiting for it", listOf(0), handles.opened.map { it.channel })
        assertEquals("and the placeholder goes away with it", emptySet<Int>(), viewModel.waitingForSurface.value)
    }

    @Test
    fun aSurfaceThatWasTakenAwayIsReopenedIntoAFreshOne() = runTest {
        val handles = Handles()
        val grace = 500.milliseconds
        val viewModel = viewModel(FakeTransport(), handles::open, gracePeriod = grace)
        val grid = GridUi(viewModel)
        grid.place(0, left = 0f, top = 0f)
        grid.attach(0, "surface 0")
        runCurrent()

        grid.destroySurface(0) // the app went to the background: the surface the player renders into is gone
        runCurrent()
        advanceTimeBy(grace)
        runCurrent()
        assertEquals("the player is stopped rather than playing into a dead surface", 1, handles.opened.single().stops.size)

        grid.attach(0, "surface 1") // the app is back, with a new surface
        runCurrent()

        assertEquals(
            "the cell plays again, and into the surface it was handed",
            "surface 1",
            handles.opened.last().surface,
        )
    }

    @Test
    fun enteringFullscreenTakesThatCameraOnMainFromTheCursor() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        val grid = GridUi(viewModel)
        grid.place(0, left = 0f, top = 0f)
        grid.place(1, left = 500f, top = 0f)
        grid.attachSurfaces()
        runCurrent()
        assertEquals(2, handles.opened.size)
        viewModel.seekBy(90) // the grid clock is where the user put it, not where the device is

        viewModel.enterFullscreen(1)
        runCurrent()

        assertEquals(1, viewModel.fullscreen.value)
        assertEquals(PlaybackStream.MAIN, viewModel.stream.value)
        assertEquals(1, viewModel.channel.value)
        assertEquals(
            "the tap itself opens nothing — the detail's own surface is the one worth playing into",
            2,
            handles.opened.size,
        )

        val detailCell = Any()
        viewModel.onSurfaceAvailable("detail surface", detailCell) // PlaybackScreen's SurfaceView arrives
        runCurrent()

        val detail = handles.opened.last()
        assertEquals(1, detail.channel)
        assertEquals(PlaybackStream.MAIN, detail.stream)
        assertEquals(
            "from where the grid was",
            LocalTime.of(0, 1, 30),
            detail.startAt,
        )
        assertEquals(
            "the destructive open is what stops the grid",
            listOf(1, 1),
            handles.opened.take(2).map { it.stops.size },
        )
    }

    @Test
    fun leavingFullscreenReturnsTheGridToSubAtTheSharedClock() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        val grid = GridUi(viewModel)
        grid.place(0, left = 0f, top = 0f)
        grid.attach(0, "surface 0")
        viewModel.seekBy(90)
        runCurrent()

        viewModel.enterFullscreen(0)
        runCurrent()
        val detailCell = Any()
        viewModel.onSurfaceAvailable("detail surface", detailCell)
        runCurrent()

        viewModel.exitFullscreen() // system back
        viewModel.stop(detailCell) // the detail composition's teardown
        runCurrent()
        assertEquals(null, viewModel.fullscreen.value)
        assertEquals(
            "each player stopped exactly once: the grid's by the detail's open, the detail's by its own teardown",
            listOf(1, 1),
            handles.opened.map { it.stops.size },
        )

        val gridBack = GridUi(viewModel) // the grid page composes again: fresh cell, fresh surface
        gridBack.place(0, left = 0f, top = 0f)
        gridBack.attach(0, "grid surface 2")
        runCurrent()

        val back = handles.opened.last()
        assertEquals("the grid plays the cheap stream again", PlaybackStream.SUB, back.stream)
        assertEquals("at the clock the detail left behind", LocalTime.of(0, 1, 30), back.startAt)
        assertEquals("grid surface 2", back.surface)
    }

    @Test
    fun aCellWithNoAreaIsNotAVisibleCell() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)

        viewModel.onViewportBounds(Bounds(0f, 0f, VIEWPORT, VIEWPORT))
        // Zero *width*, and strictly inside the viewport: the case where the raw edge comparison
        // alone would still call the cell visible.
        viewModel.onCellPositioned(Any(), 0, Bounds(100f, 100f, 100f, 300f))
        runCurrent()

        assertTrue(
            "a cell the layout never gave a rectangle to cannot be seen, so it is neither admitted " +
                "nor awaited",
            handles.opened.isEmpty(),
        )
        assertEquals("and it draws no placeholder", emptySet<Int>(), viewModel.waitingForSurface.value)
    }

    @Test
    fun thePageLeavingCompositionLeavesTheDeviceToo() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        val grid = GridUi(viewModel)
        grid.place(0, left = 0f, top = 0f)
        grid.attach(0, "surface 0")
        runCurrent()

        viewModel.gridPageDisposed() // a rotation: the page and its surfaces die together
        runCurrent()

        assertEquals("nothing keeps playing into the surfaces that died", 1, handles.opened.single().stops.size)

        val next = GridUi(viewModel) // the page that composes next plans from nothing
        next.place(0, left = 0f, top = 0f)
        next.attach(0, "surface 1")
        runCurrent()
        assertEquals("and opens afresh", listOf("surface 0", "surface 1"), handles.opened.map { it.surface })
    }

    @Test
    fun backingOutOfADetailThatNeverGotItsSurfaceStopsTheGrid() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        val grid = GridUi(viewModel)
        grid.place(0, left = 0f, top = 0f)
        grid.attach(0, "surface 0")
        runCurrent()

        viewModel.enterFullscreen(0)
        // The detail's SurfaceView never comes up, and the user presses back anyway: no live cell,
        // so the detail's own teardown has nothing to pair its stop with.
        viewModel.exitFullscreen()
        runCurrent()

        assertEquals(
            "the player the grid left running must be stopped here, or the grid page that composes " +
                "next re-admits a handle whose surface died with the page it left",
            1,
            handles.opened.single().stops.size,
        )

        val gridBack = GridUi(viewModel)
        gridBack.place(0, left = 0f, top = 0f)
        gridBack.attach(0, "surface 1")
        runCurrent()
        assertEquals("and the grid opens afresh into the surface it is handed", "surface 1", handles.opened.last().surface)
    }

    @Test
    fun theDetailOwnsTheTeardownWhenTheGridHandsOver() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        val grid = GridUi(viewModel)
        grid.place(0, left = 0f, top = 0f)
        grid.attach(0, "surface 0")
        runCurrent()

        viewModel.enterFullscreen(0)
        viewModel.gridPageDisposed() // the page leaving composition on the way into the detail
        runCurrent()

        assertTrue(
            "the detail's destructive open stops the grid — the page's teardown must not double it",
            handles.opened.single().stops.isEmpty(),
        )
    }

    // ---- the calendar strip and the jump box --------------------------------

    @Test
    fun theStripAsksForAMonthsMaskOnce() = runTest {
        val transport = FakeTransport()
        val viewModel = viewModel(transport)
        runCurrent()
        assertEquals("the month the screen opens in is asked for at once", 1, transport.monthMaskCount(month))
        assertEquals("and answers nothing until the device does", null, viewModel.monthMask.value)

        transport.releaseMonth(month)
        runCurrent()
        assertEquals(DayMask(month, setOf(day.dayOfMonth)), viewModel.monthMask.value)

        viewModel.showMonth(month.plusMonths(1))
        runCurrent()
        assertEquals("another month is another query", 1, transport.monthMaskCount(month.plusMonths(1)))
        assertEquals("and draws nothing while it is out — the old month's days must not stand for these", null, viewModel.monthMask.value)

        viewModel.showMonth(month) // back where the user started
        transport.releaseMonth(month.plusMonths(1)) // the month just left answers, late
        runCurrent()

        assertEquals(
            "a month revisited comes from the repository's cache",
            1,
            transport.monthMaskCount(month),
        )
        assertEquals("and its answer is the one on screen, not the late one", DayMask(month, setOf(day.dayOfMonth)), viewModel.monthMask.value)
    }

    @Test
    fun aFailedMonthQueryLeavesTheStripAMessageAndNoDays() = runTest {
        val transport = FakeTransport()
        val viewModel = viewModel(transport)
        runCurrent()
        transport.failMonthQuery = true
        transport.releaseMonth(month) // the device refuses the strip's ask
        runCurrent()

        assertTrue(
            "a month the device would not describe is the strip's own failure, kept apart from " +
                "the timeline's",
            viewModel.calendarFailure.value != null,
        )
        assertNull("and it publishes no days: an empty mask would read as a month with no recordings", viewModel.monthMask.value)
        assertNull("the screen's own failure stays clear — the strip's problem is not the timeline's", viewModel.failure.value)

        transport.failMonthQuery = false
        viewModel.refresh() // the strip's recovery path
        runCurrent()
        assertNull("a retry that answers clears the message", viewModel.calendarFailure.value)
        assertEquals(DayMask(month, setOf(day.dayOfMonth)), viewModel.monthMask.value)
    }

    @Test
    fun selectingADaySwapsTheMapFlushesTheThumbsAndLandsOnItsFirstRecordedMinute() = runTest {
        val transport = FakeTransport()
        val api = ThumbApi()
        val thumbs = thumbCache(api, StandardTestDispatcher(testScheduler))
        val viewModel = viewModel(transport, thumbs = thumbs)
        runCurrent()
        transport.release(channel = 0)
        runCurrent()
        assertEquals("precondition: the first day's map is on screen", recordedMinutesFor(0), viewModel.timeline.minuteMap.value?.recordedMinutes)

        viewModel.scrubBy(deltaPx = 90f, pxPerMinute = 1f)
        viewModel.onScrubMove()
        advanceTimeBy(PlaybackViewModel.SCRUB_IDLE) // the settled second's thumbnail is fetched
        runCurrent()
        assertEquals("precondition: a first-day thumbnail is resident", setOf(90 * 60), thumbs.residentSeconds(0))

        viewModel.selectDay(otherDay)
        runCurrent()

        assertEquals("the screen now plays the day the strip picked", otherDay, viewModel.day.value)
        assertNull("and draws no map until the new day's answer is in", viewModel.timeline.minuteMap.value)
        assertEquals(
            "the first day's thumbnails were flushed with it: their keys carry no day, so keeping " +
                "them would show yesterday's picture for this day's same second",
            emptySet<Int>(),
            thumbs.residentSeconds(0),
        )
        assertEquals("the clock opened at the new day's midnight", otherDay.atStartOfDay(), viewModel.timeline.cursor.value)
        assertNull(
            "the grid clock went with the old day: the seek to 01:30 was that day's seek, and " +
                "carrying it over would start this day's re-opens there while the cursor sits at " +
                "midnight — where the day starts playing is the map's answer, still out",
            grid.targetClock.value,
        )

        transport.release(channel = 0, day = otherDay)
        runCurrent()

        assertEquals("the new day's map is the one drawn", recordedMinutesFor(otherDay, 0), viewModel.timeline.minuteMap.value?.recordedMinutes)
        assertEquals(
            "and the cursor landed on its first recorded minute — the strip's promise",
            otherDay.atTime(0, otherDay.dayOfMonth),
            viewModel.timeline.cursor.value,
        )
        assertEquals(
            "which is what every playing cell was seeked to",
            otherDay.atTime(0, otherDay.dayOfMonth),
            grid.targetClock.value,
        )
    }

    @Test
    fun selectingADayOpensTheDetailOnTheDayPicked() = runTest {
        val handles = Handles()
        val transport = FakeTransport()
        val viewModel = viewModel(transport, handles::open)
        runCurrent()
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        assertEquals("precondition: the detail is playing the day the screen opened on", listOf(day), handles.opened.map { it.day })

        viewModel.selectDay(otherDay)
        runCurrent()

        val opened = handles.opened.last()
        assertEquals("the detail is opened on the day the strip picked", otherDay, opened.day)
        assertEquals("at midnight, until the map says where its first recording is", LocalTime.MIDNIGHT, opened.startAt)
        assertEquals("and the destructive open is what stopped the old day's player", 1, handles.opened.first().stops.size)

        transport.release(channel = 0, day = otherDay)
        advanceTimeBy(SEEK_QUIET_PERIOD) // the seek's coalescing window
        runCurrent()

        assertEquals(
            "the first recorded minute is a seek on the player already there — the open happened once, " +
                "at the day change, and not again",
            2,
            handles.opened.size,
        )
        assertEquals(
            "and that seek lands on the day's first recorded minute",
            listOf(otherDay.atTime(0, otherDay.dayOfMonth)),
            handles.opened.last().seeks,
        )
    }

    @Test
    fun selectingAnEmptyDayLandsAtMidnight() = runTest {
        val transport = FakeTransport(emptyDays = setOf(emptyDay))
        val viewModel = viewModel(transport)
        runCurrent()
        transport.release(channel = 0)

        viewModel.selectDay(emptyDay)
        transport.release(channel = 0, day = emptyDay)
        runCurrent()

        assertEquals(
            "a day with nothing recorded starts where the day starts — there is no first minute to land on",
            emptyDay.atStartOfDay(),
            viewModel.timeline.cursor.value,
        )
        assertNull("and the timeline draws an empty day", viewModel.timeline.minuteMap.value?.recordedMinutes)
    }

    @Test
    fun aDaySwitchPublishesOnlyTheDayTheUserLandedOn() = runTest {
        val transport = FakeTransport()
        val viewModel = viewModel(transport)
        runCurrent()
        transport.release(channel = 0)
        runCurrent()

        viewModel.selectDay(otherDay)
        viewModel.selectDay(thirdDay)
        runCurrent()
        assertNull("both maps are still out", viewModel.timeline.minuteMap.value)

        transport.release(channel = 0, day = thirdDay) // the newer day answers first
        runCurrent()
        assertEquals(recordedMinutesFor(thirdDay, 0), viewModel.timeline.minuteMap.value?.recordedMinutes)

        transport.release(channel = 0, day = otherDay) // the day just left answers, late
        runCurrent()

        assertEquals(
            "a slow map for a day the user has already left must not overwrite the one on screen",
            recordedMinutesFor(thirdDay, 0),
            viewModel.timeline.minuteMap.value?.recordedMinutes,
        )
        assertNull("nor leave its answer's failure behind", viewModel.failure.value)
    }

    @Test
    fun jumpToTimeSeeksTheTimeEnteredOnTheDayEntered() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        runCurrent()
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        assertEquals(1, handles.opened.size)

        viewModel.jumpToTime(day, LocalTime.of(14, 30, 0))
        advanceTimeBy(SEEK_QUIET_PERIOD)
        runCurrent()

        assertEquals("the cursor is exactly the time that was entered", day.atTime(14, 30, 0), viewModel.timeline.cursor.value)
        assertEquals(
            "and the playing cell was seeked to it",
            listOf(day.atTime(14, 30, 0)),
            handles.opened.single().seeks,
        )
        assertEquals("the day did not change, so nothing re-opened", 1, handles.opened.size)

        viewModel.jumpToTime(otherDay, LocalTime.of(9, 15, 0))
        advanceTimeBy(SEEK_QUIET_PERIOD)
        runCurrent()

        assertEquals("a jump to another day takes the screen with it", otherDay, viewModel.day.value)
        assertEquals(otherDay.atTime(9, 15, 0), viewModel.timeline.cursor.value)
        val reopened = handles.opened.last()
        assertEquals("the detail plays the day entered", otherDay, reopened.day)
        assertEquals("at the time entered — no midnight detour first", LocalTime.of(9, 15, 0), reopened.startAt)
    }

    @Test
    fun aMidnightRolloverReasksTheStripAndForgetsTheDayThatBegan() = runTest {
        val transport = FakeTransport()
        val viewModel = viewModel(transport, today = TODAY_AT_TEN)
        runCurrent()
        assertEquals(TODAY_AT_TEN.toLocalDate(), viewModel.today.value)
        transport.release(channel = 0)

        viewModel.selectDay(rolloverDay) // the user is parked on the day that is about to begin
        transport.release(channel = 0, day = rolloverDay)
        runCurrent()
        assertEquals("precondition: that day's map is cached", 1, transport.minuteMapCount(0, rolloverDay))
        viewModel.selectDay(day)
        transport.release(channel = 0)
        runCurrent()

        advanceTimeBy(PlaybackViewModel.untilNextMidnight(TODAY_AT_TEN))
        runCurrent()

        assertEquals("the strip's today moves with the device's day", rolloverDay, viewModel.today.value)
        assertEquals(
            "the month is asked again — the day that just began may hold recordings it did not",
            2,
            transport.monthMaskCount(month),
        )
        viewModel.selectDay(rolloverDay)
        transport.release(channel = 0, day = rolloverDay)
        runCurrent()

        assertEquals(
            "and the day that began is asked for again: the cached answer predates whatever started recording",
            2,
            transport.minuteMapCount(0, rolloverDay),
        )
    }

    @Test
    fun theMidnightWaitCountsTheDayDownFromTheClockItRead() {
        assertEquals(
            "a screen opened at midnight waits the whole day",
            24.hours,
            PlaybackViewModel.untilNextMidnight(LocalDateTime.of(2026, 12, 15, 0, 0, 0)),
        )
        assertEquals(
            "one second before midnight is one second of wait",
            1.seconds,
            PlaybackViewModel.untilNextMidnight(LocalDateTime.of(2026, 12, 15, 23, 59, 59)),
        )
        assertEquals(12.hours, PlaybackViewModel.untilNextMidnight(LocalDateTime.of(2026, 12, 15, 12, 0)))
        assertEquals("and the screen's own ten o'clock waits fourteen hours", 14.hours, PlaybackViewModel.untilNextMidnight(TODAY_AT_TEN))
    }

    @Test
    fun refreshReasksTheDayAndTheMonth() = runTest {
        val transport = FakeTransport()
        val viewModel = viewModel(transport)
        runCurrent()
        transport.release(channel = 0)
        transport.releaseMonth(month)
        runCurrent()
        assertEquals(1, transport.minuteMapCount(0, day))
        assertEquals(1, transport.monthMaskCount(month))

        viewModel.refresh()
        runCurrent()

        assertEquals("the playing day's map is asked for again", 2, transport.minuteMapCount(0, day))
        assertEquals("and so is the strip's month", 2, transport.monthMaskCount(month))
    }

    // ---- capture ------------------------------------------------------------

    @Test
    fun aSnapshotLandsInTheGalleryThroughTheSaver() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)

        viewModel.onSurfaceAvailable(surfaceA, cellA) // the detail's SurfaceView arrives
        runCurrent()
        viewModel.snapshot()
        advanceTimeBy(Captures.POLL_INTERVAL) // the engine has written its frame by the first poll
        runCurrent()

        assertEquals(
            "the snapshot asks the fullscreen player for a scratch file of its own",
            listOf(CaptureKind.SNAPSHOT),
            handles.opened.last().snapshots.map { it.kind },
        )
        assertTrue(
            "the file the device wrote is the file that was published",
            handles.opened.last().snapshots.single().bytes.contentEquals(ONE_BY_ONE_JPEG),
        )
        assertEquals(CaptureKind.SNAPSHOT, rig.saved.single().first)
        assertEquals("the screen says so, once it is true", "Snapshot saved", viewModel.captureStatus.value)
        assertFalse("and the buttons are back", viewModel.captureBusy.value)
        assertTrue(
            "the scratch directory keeps nothing: the capture lives in the gallery now",
            rig.scratchIsEmpty(),
        )
    }

    @Test
    fun aRefusedSnapshotSaysSoAndLeavesTheControlsUsable() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        handles.opened.last().captureError = TransportException(-13, "snapshot refused")

        viewModel.snapshot()
        runCurrent()

        assertEquals(
            "the refusal is the answer, and it is the user's line — not the coordinator's failure flow",
            "the device refused the snapshot",
            viewModel.captureStatus.value,
        )
        assertTrue("nothing was published", rig.saved.isEmpty())
        assertNull("the timeline's own failure stays clear of it", viewModel.failure.value)
        assertFalse(viewModel.captureBusy.value)

        handles.opened.last().captureError = null
        viewModel.snapshot() // a retry is a fresh ask, not one dropped by the guard
        advanceTimeBy(Captures.POLL_INTERVAL)
        runCurrent()
        assertEquals("the second ask reaches the device", 2, handles.opened.last().snapshots.size)
    }

    @Test
    fun theClipToggleStartsAndStopsOneRecording() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()

        viewModel.toggleRecording()
        runCurrent()

        assertTrue("the toggle says the device is writing", viewModel.recording.value)
        assertEquals("one mp4, being written", 1, handles.opened.last().records.size)
        assertEquals("Recording", viewModel.captureStatus.value)
        assertTrue("nothing is published until it is closed", rig.saved.isEmpty())

        viewModel.toggleRecording()
        advanceTimeBy(Captures.POLL_INTERVAL * 3) // the file stops growing on the second poll
        runCurrent()

        assertFalse("the stop closed it", viewModel.recording.value)
        assertEquals(
            "the same file the start opened is the one published",
            listOf(CaptureKind.CLIP),
            rig.saved.map { it.first },
        )
        assertTrue(
            "the published bytes are the clip the engine wrote",
            rig.saved.single().second.contentEquals(CLIP_BYTES),
        )
        assertEquals("Clip saved", viewModel.captureStatus.value)
        assertEquals("one stop, one device call", 1, handles.opened.last().recordStops)
        assertTrue(rig.scratchIsEmpty())
    }

    @Test
    fun aReopenAbandonsTheClipRatherThanHandingItOn() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        viewModel.toggleRecording()
        runCurrent()
        assertEquals("precondition: the device is writing", 1, handles.opened.last().records.size)

        viewModel.toggleStream() // a stream change is the destructive re-open
        runCurrent()

        assertFalse(
            "the player that replaced it is not recording: the only handle that could close the " +
                "clip is the one that just stopped",
            viewModel.recording.value,
        )
        assertTrue("nothing is published for a clip nobody closed", rig.saved.isEmpty())
        assertTrue("and the scratch file goes with it", rig.scratchIsEmpty())
    }

    @Test
    fun aSecondTapWhileACaptureIsOutIsDropped() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        handles.opened.last().captureWrites = false // the engine never answers: the first ask stays out

        viewModel.snapshot()
        runCurrent()
        assertEquals("precondition: one ask in flight", 1, handles.opened.last().snapshots.size)
        assertTrue(viewModel.captureBusy.value)

        viewModel.snapshot()
        runCurrent()

        assertEquals(
            "two asks would race the scratch file the first is being written into",
            1,
            handles.opened.last().snapshots.size,
        )
    }

    @Test
    fun anErrorFromTheDeviceAnswersTheAskAndLeavesTheControlsUsable() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        handles.opened.last().captureFault = UnsatisfiedLinkError("MediaSnapImage not linked")

        viewModel.snapshot()
        runCurrent()

        assertFalse(
            "the ask was answered, so the buttons are back — an Error that escaped would stick them " +
                "down for the rest of the screen's life",
            viewModel.captureBusy.value,
        )
        assertTrue("nothing was published for a capture that blew up", rig.saved.isEmpty())

        handles.opened.last().captureFault = null
        viewModel.snapshot() // the screen is still usable: the next ask goes out
        advanceTimeBy(Captures.POLL_INTERVAL)
        runCurrent()
        assertEquals("and it reaches the device", 2, handles.opened.last().snapshots.size)
    }

    @Test
    fun theCaptureLineBelongsToTheScreenThatIsUp() = runTest {
        val handles = Handles()
        val rig = captures()
        val viewModel = viewModel(FakeTransport(), handles::open, captures = rig.captures)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()

        viewModel.toggleRecording()
        runCurrent()
        assertEquals("precondition: the line says what the device is doing", "Recording", viewModel.captureStatus.value)
        viewModel.toggleStream() // the destructive re-open abandons the clip
        runCurrent()
        assertNull("the abandoned clip's line goes with it", viewModel.captureStatus.value)

        viewModel.snapshot()
        advanceTimeBy(Captures.POLL_INTERVAL)
        runCurrent()
        assertEquals("precondition: a finished capture says so", "Snapshot saved", viewModel.captureStatus.value)
        viewModel.exitFullscreen()
        viewModel.enterFullscreen(2)
        assertNull("a detail screen opened afterwards starts with no capture line at all", viewModel.captureStatus.value)
    }

    // ---- speed and stepping (the detail's playback controls) ----------------

    @Test
    fun speedCyclesThroughVendorEncodings() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        assertEquals(
            "precondition: a player just opened plays at the vendor's normal speed",
            PlaybackSpeed.NORMAL,
            viewModel.speed.value,
        )

        viewModel.cycleSpeed()
        runCurrent()
        assertEquals(PlaybackSpeed.DOUBLE, viewModel.speed.value)
        viewModel.cycleSpeed()
        runCurrent()
        assertEquals(PlaybackSpeed.QUAD, viewModel.speed.value)
        viewModel.cycleSpeed()
        runCurrent()

        assertEquals(
            "the cycle is 1x → 2x → 4x → 1x, sent as the vendor's own encodings 0 → 1 → 2 → 0",
            listOf(1, 2, 0),
            handles.opened.single().speeds,
        )
        assertEquals("and the button reads 1x again", PlaybackSpeed.NORMAL, viewModel.speed.value)

        viewModel.toggleStream() // the destructive re-open: a new player
        runCurrent()

        assertEquals(
            "a re-open is a new player, and a new player plays at the vendor's default speed — " +
                "the button says so, as it does for a new player's pause state",
            PlaybackSpeed.NORMAL,
            viewModel.speed.value,
        )
        assertEquals("and the new player was asked for nothing: it starts there itself", 0, handles.opened.last().speeds.size)
    }

    @Test
    fun stepButtonsSeekByOneSecond() = runTest {
        val handles = Handles()
        val viewModel = viewModel(FakeTransport(), handles::open)
        viewModel.onSurfaceAvailable(surfaceA, cellA)
        runCurrent()
        assertEquals("precondition: the cursor is at the day's start", day.atStartOfDay(), viewModel.timeline.cursor.value)

        viewModel.seekBy(1) // the "−/+1s" button: one second, absolute, packed through the coalescer
        advanceTimeBy(SEEK_QUIET_PERIOD)
        runCurrent()

        assertEquals(
            "the handle was seeked one second on",
            listOf(day.atTime(0, 0, 1)),
            handles.opened.single().seeks,
        )

        viewModel.seekBy(1)
        viewModel.seekBy(1) // two taps in a row, before the window expires
        runCurrent()
        assertEquals(
            "rapid taps coalesce like a scrub does: one device seek, at the newest target",
            1,
            handles.opened.single().seeks.size,
        )

        advanceTimeBy(SEEK_QUIET_PERIOD)
        runCurrent()

        assertEquals(
            "and that one seek is two seconds on from where the first landed",
            listOf(day.atTime(0, 0, 1), day.atTime(0, 0, 3)),
            handles.opened.single().seeks,
        )
        assertEquals(day.atTime(0, 0, 3), viewModel.timeline.cursor.value)

        viewModel.seekBy(-1) // stepping back out of the second it stepped into
        advanceTimeBy(SEEK_QUIET_PERIOD)
        runCurrent()

        assertEquals(
            "the minus button is the same path, one second earlier",
            listOf(day.atTime(0, 0, 1), day.atTime(0, 0, 3), day.atTime(0, 0, 2)),
            handles.opened.single().seeks,
        )
    }

    // ---- the ride-along: a fresh screen announces its day -------------------

    @Test
    fun aFreshScreenAnnouncesItsDayToTheThumbCache() = runTest {
        val api = ThumbApi()
        val cacheDir = tempFolder.newFolder().toPath()
        val noon = LocalTime.NOON
        val planted = cacheDir.resolve("ch0-${noon.toSecondOfDay()}.jpg")
        Files.write(planted, ONE_BY_ONE_JPEG) // a previous session's disk tier, for the day it played
        val thumbs = ThumbCache(
            api = api,
            hUser = 7,
            devId = "XR30C0FAKE0001",
            cacheDir = cacheDir,
            scope = backgroundScope,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            decode = ::FakeImage,
        )

        val viewModel = viewModel(FakeTransport(), thumbs = thumbs)
        runCurrent()

        assertTrue(
            "the announce at init is what flushes a cache directory this process did not write: " +
                "without it, yesterday's JPEG sits there until the first day tap",
            Files.notExists(planted),
        )
        val frame = thumbs.frame(0, noon)
        runCurrent()

        assertEquals(
            "so the same second of this day costs a download, not the old session's picture",
            1,
            api.downloads.size,
        )
        assertEquals("the answer is the frame the device just wrote, not the one left over", FakeImage(ONE_BY_ONE_JPEG), frame)
        assertEquals(PLAYED_DAY, viewModel.day.value)
    }

    // ---- helpers -----------------------------------------------------------

    /**
     * The capture half as a test sees it: a scratch directory of its own and a recorder in place of
     * the media store. The engine that writes into its paths is the [Handles] fake.
     */
    private fun TestScope.captures(): CaptureRig {
        val dir = tempFolder.newFolder().toPath()
        val saved = mutableListOf<Pair<CaptureKind, ByteArray>>()
        val captures = Captures(
            dir,
            { kind, bytes -> saved += kind to bytes; "content://capture/${saved.lastIndex}" },
            StandardTestDispatcher(testScheduler),
        )
        return CaptureRig(captures, dir, saved)
    }

    private class CaptureRig(
        val captures: Captures,
        val dir: Path,
        val saved: MutableList<Pair<CaptureKind, ByteArray>>,
    ) {
        /** The scratch directory keeps nothing once a capture is done with it. */
        fun scratchIsEmpty(): Boolean = !Files.list(dir).use { it.findFirst().isPresent }
    }

    /** A ViewModel whose coordinator opens through [open] and whose device calls run on virtual time. */
    private fun TestScope.viewModel(
        transport: Transport,
        open: (channel: Int, day: LocalDate, at: LocalTime, surface: Any, stream: PlaybackStream) -> PlaybackHandle =
            { _, _, _, _, _ -> error("these tests never open a player") },
        thumbs: ThumbCache? = null,
        captures: Captures? = null,
        maxConcurrent: Int = 8,
        gracePeriod: Duration = 3.seconds,
        today: LocalDateTime = TODAY_AT_TEN,
    ): PlaybackViewModel {
        val coordinator = GridCoordinator(
            transport = transport,
            day = day,
            scope = backgroundScope,
            maxConcurrent = maxConcurrent,
            gracePeriod = gracePeriod,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            surfaceFor = { null }, // surfaces arrive the way the UI hands them over: through attach
            openHandle = open,
        )
        coordinators += coordinator
        return PlaybackViewModel(
            coordinator = coordinator,
            repo = CalendarRepository(transport, backgroundScope),
            timeline = TimelineState(day, backgroundScope),
            channels = (0 until CHANNELS).map { Channel(it, "camera $it") },
            thumbs = thumbs,
            captures = captures,
            scope = backgroundScope,
            now = { today },
        )
    }

    /** The coordinator the last [viewModel] built — its clock and its opens are observable from here. */
    private val grid: GridCoordinator get() = coordinators.last()

    /** A thumb cache over a throwaway directory, decoding into byte-carrying fakes. */
    private fun TestScope.thumbCache(api: ThumbApi, ioDispatcher: CoroutineDispatcher): ThumbCache =
        ThumbCache(
            api = api,
            hUser = 7,
            devId = "XR30C0FAKE0001",
            cacheDir = tempFolder.newFolder().toPath(),
            scope = backgroundScope,
            ioDispatcher = ioDispatcher,
            decode = ::FakeImage,
        )

    private fun recordedMinutesFor(channel: Int) = IntRange(MINUTE_PER_CHANNEL * channel, MINUTE_PER_CHANNEL * channel)

    /** The recorded minute of another day's map: its own day-of-month, so two days are tellable apart. */
    private fun recordedMinutesFor(day: LocalDate, channel: Int) =
        IntRange(MINUTE_PER_CHANNEL * channel + day.dayOfMonth, MINUTE_PER_CHANNEL * channel + day.dayOfMonth)

    /**
     * Stand-in transport. Maps and month masks arrive only when a test opens their gate, which is
     * what makes "the older fetch lands last" a fact rather than a hope; every query is counted when
     * it is *issued*, so a cache doing its job is visible as the absence of a second count. Playback
     * opens through the coordinator's injected factory, never through this class.
     */
    private class FakeTransport(
        private val playedDay: LocalDate = PLAYED_DAY,
        private val emptyDays: Set<LocalDate> = emptySet(),
    ) : Transport {
        private val gates = mutableMapOf<Pair<Int, LocalDate>, CompletableDeferred<Unit>>()
        private val maskGates = mutableMapOf<YearMonth, CompletableDeferred<Unit>>()
        private val minuteMapCalls = mutableMapOf<Pair<Int, LocalDate>, Int>()
        private val monthMaskCalls = mutableMapOf<YearMonth, Int>()

        /** When true, the month query fails once its gate opens — a device that refuses the strip. */
        var failMonthQuery = false

        fun release(channel: Int, day: LocalDate = playedDay) {
            gate(channel, day).complete(Unit)
        }

        fun releaseMonth(month: YearMonth) {
            maskGate(month).complete(Unit)
        }

        fun minuteMapCount(channel: Int, day: LocalDate): Int = minuteMapCalls[channel to day] ?: 0

        fun monthMaskCount(month: YearMonth): Int = monthMaskCalls[month] ?: 0

        private fun gate(channel: Int, day: LocalDate) = gates.getOrPut(channel to day) { CompletableDeferred() }

        private fun maskGate(month: YearMonth) = maskGates.getOrPut(month) { CompletableDeferred() }

        override suspend fun minuteMap(channel: Int, day: LocalDate): MinuteMap {
            minuteMapCalls.merge(channel to day, 1, Int::plus)
            gate(channel, day).await()
            if (day in emptyDays) return MinuteMap.empty()
            // A day's map records its own day-of-minute past the channel's slot, so a map for the
            // day the screen opened on and a map for a day the strip picked are never confusable.
            val minuteOfDay = MINUTE_PER_CHANNEL * channel + if (day == playedDay) 0 else day.dayOfMonth
            return mapWithRecordingAt(minuteOfDay = minuteOfDay)
        }

        override suspend fun login(device: DeviceCredentials): List<Channel> = error("not used")

        override suspend fun monthMask(month: YearMonth): DayMask {
            monthMaskCalls.merge(month, 1, Int::plus)
            maskGate(month).await()
            if (failMonthQuery) throw TransportException(-21, "month query refused")
            return DayMask(month, days = setOf(playedDay.dayOfMonth))
        }

        override suspend fun segments(channel: Int, day: LocalDate): List<RecordingSegment> = error("not used")

        override fun openPlayback(
            channel: Int,
            day: LocalDate,
            startAt: LocalTime,
            surface: Surface,
            stream: PlaybackStream,
        ): PlaybackHandle = error("the coordinator must open through the injected factory")
    }

    /**
     * The grid page as a test lays it out: cells in a two-column grid inside one viewport, each with
     * the identity its composable would have invented for it. A fresh [GridUi] is a fresh generation
     * of cells, which is what a scroll-in of new items — or a page composing again — is.
     */
    private class GridUi(private val viewModel: PlaybackViewModel) {
        private val identities = mutableMapOf<Int, Any>()

        private fun identity(channel: Int): Any = identities.getOrPut(channel) { Any() }

        /** Lays [channel] out at [left]/[top] — a move, if it was already somewhere. */
        fun place(channel: Int, left: Float, top: Float) {
            viewModel.onViewportBounds(Bounds(0f, 0f, VIEWPORT, VIEWPORT))
            viewModel.onCellPositioned(identity(channel), channel, Bounds(left, top, left + CELL, top + CELL))
        }

        fun attach(channel: Int, surface: Any) {
            viewModel.onGridSurfaceAvailable(identity(channel), channel, surface)
        }

        /** Every camera has its surface: the state a settled grid is in. */
        fun attachSurfaces() {
            (0 until CHANNELS).forEach { channel -> attach(channel, "surface $channel") }
        }

        fun destroySurface(channel: Int) {
            viewModel.onGridSurfaceDestroyed(identity(channel))
        }
    }

    /**
     * Records every player the coordinator opens and every stop it issues on one — and plays the
     * vendor engine's capture half: a capture ask it accepts produces the file, at the path it was
     * given, which is what [Captures] waits for.
     */
    private class Handles {
        inner class Handle(
            override val channel: Int,
            val day: LocalDate,
            val startAt: LocalTime,
            val surface: Any,
            val stream: PlaybackStream,
        ) : PlaybackHandle {
            private val position = MutableStateFlow<LocalDateTime?>(null)
            override val devicePosition: StateFlow<LocalDateTime?> = position
            override val ended: SharedFlow<Unit> = MutableStateFlow(Unit)

            val stops = mutableListOf<Unit>()
            val seeks = mutableListOf<LocalDateTime>()

            /** The vendor encodings the speed control asked this player for, in order. */
            val speeds = mutableListOf<Int>()

            /** One snapshot ask: the file it named, the kind the name asked the engine for, its bytes. */
            inner class Snapshot(val path: String, val kind: CaptureKind, val bytes: ByteArray)

            val snapshots = mutableListOf<Snapshot>()
            val records = mutableListOf<String>()
            var recordStops = 0

            /** Set, the capture is attempted and then refused — the vendor's negative return. */
            var captureError: TransportException? = null

            /** False, the engine never writes the file: the capture waits out its whole ceiling. */
            var captureWrites = true

            /** Set, the capture explodes instead of answering — a bridge/native fault, not a refusal. */
            var captureFault: Throwable? = null

            override suspend fun seekTo(t: LocalDateTime) {
                seeks += t
            }
            override suspend fun pause() = Unit
            override suspend fun resume() = Unit
            override suspend fun setSpeed(speed: Int) {
                speeds += speed
            }

            override suspend fun snapshotTo(path: String) {
                snapshots += Snapshot(path, kindOf(path), ONE_BY_ONE_JPEG)
                captureError?.let { throw it }
                captureFault?.let { throw it }
                if (captureWrites) File(path).writeBytes(ONE_BY_ONE_JPEG)
            }

            override suspend fun recordStartTo(path: String) {
                records += path
                captureError?.let { throw it }
                captureFault?.let { throw it }
                if (captureWrites) File(path).writeBytes(CLIP_BYTES)
            }

            override suspend fun recordStop() {
                recordStops += 1
                captureError?.let { throw it }
                captureFault?.let { throw it }
            }

            override suspend fun stop() {
                stops += Unit
            }

            /** The container the engine picks from the name's extension, as the real writer does. */
            private fun kindOf(path: String): CaptureKind = when {
                path.endsWith(".jpg") -> CaptureKind.SNAPSHOT
                else -> CaptureKind.CLIP
            }
        }

        val opened = mutableListOf<Handle>()

        fun open(channel: Int, day: LocalDate, at: LocalTime, surface: Any, stream: PlaybackStream): PlaybackHandle =
            Handle(channel, day, at, surface, stream).also { opened += it }
    }
}

/** Channel N's map records minute `60 * N`, so two channels' bitmaps are tellable apart. */
private const val MINUTE_PER_CHANNEL = 60

/** The day the screen opens on — the plan's yesterday. */
private val PLAYED_DAY = LocalDate.of(2026, 12, 15)

/** The bytes the fake engine writes into a clip, big enough to be one poll's worth of "growing". */
private val CLIP_BYTES = byteArrayOf(0x66, 0x74, 0x79, 0x70, 0x6D, 0x70, 0x34, 0x32)

/** The frozen device clock the tests hold still, and the seek's coalescing window. */
private val TODAY_AT_TEN = LocalDateTime.of(2026, 12, 15, 10, 0)
private val SEEK_QUIET_PERIOD = 201.milliseconds

/** How many cameras the device reported — the grid's cells, in device order. */
private const val CHANNELS = 4

/** The test viewport, square, in root pixels: everything laid out inside it is visible. */
private const val VIEWPORT = 1000f

/** One cell's width, in the same pixels: two columns of them fit the viewport across. */
private const val CELL = 480f

/** One continuous recording minute among the day's 720 bitmap bytes. */
private fun mapWithRecordingAt(minuteOfDay: Int): MinuteMap {
    val bytes = ByteArray(24 * 60 / 2)
    bytes[minuteOfDay / 2] = if (minuteOfDay % 2 == 0) 0x03 else (0x03 shl 4).toByte()
    return MinuteMap.fromDeviceBytes(bytes)
}
