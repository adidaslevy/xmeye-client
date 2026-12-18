package com.xmeye.client.ui.playback

import androidx.compose.ui.graphics.ImageBitmap
import com.xmeye.client.domain.CalendarRepository
import com.xmeye.client.domain.Captures
import com.xmeye.client.domain.CaptureKind
import com.xmeye.client.domain.GridCoordinator
import com.xmeye.client.domain.ThumbCache
import com.xmeye.client.domain.model.MinuteMap
import com.xmeye.client.ui.playback.timeline.TimelineState
import com.xmeye.client.transport.Channel
import com.xmeye.client.transport.DayMask
import com.xmeye.client.transport.PlaybackStream
import java.nio.file.Path
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.YearMonth
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * The playback state: the grid of every camera, and the fullscreen detail one tap takes a cell to.
 * Both screens are this one object — they share the coordinator, so they share the clock.
 *
 * **The clock the grid opens at is midnight.** `GridCoordinator.GRID_START` starts an unsought cell
 * at 00:00 and nothing here moves it before the user does — so a freshly opened day plays from
 * midnight until a scrub or a jump says otherwise. The calendar strip's day tap is the exception: it
 * lands the new day on its first recorded minute once the day's map is in ([selectDay]), because a
 * day the user asked for by name should start where the recordings start, not in the dark before
 * them.
 *
 * **The grid page.** [channels] are every camera the device reported, and the grid plays them all on
 * SUB at one shared position. The page owns the viewport policy's input side and nothing else: each
 * cell reports where it landed ([onCellPositioned]) and the grid its own bounds
 * ([onViewportBounds]), both in root coordinates, and the intersection becomes the *ordered* list
 * handed to [GridCoordinator.setVisible] — reading order, because the coordinator admits from the
 * front, so the cells highest on the screen are the ones that keep a slot when the cap runs out.
 * Which cells actually play, when a graced one is evicted, what a starved one does: all of that is
 * the coordinator's policy, and nothing here re-derives it. Surfaces are handed over with
 * [GridCoordinator.attach]; a cell admitted before its surface exists is the coordinator's
 * `MissingSurface`, published as [waitingForSurface] — the cell's placeholder — and not as a
 * failure, because a frame of waiting is not something gone wrong.
 *
 * **The swap.** [enterFullscreen] is deliberately *not* a device call: it points the screen at the
 * channel, sets MAIN, and lets the detail's own SurfaceView arrive — [onSurfaceAvailable] then runs
 * the destructive open at the cursor, which is what stops the grid ([GridCoordinator.open] clears
 * it, and the grid's fresh cells re-plan on the way back). Leaving it, [stop] — the detail's own
 * teardown — stops everything the detail opened, and the grid page that composes next reports its
 * viewport and re-attaches, re-opening SUB from where the detail left the clock. The two screens
 * never share a surface path: the grid's callbacks are the `onGrid*` family and are keyed by one
 * identity per cell, the detail's are the single-cell pair. An identity is the UI's
 * `remember { Any() }`, so a rotation's retired half can only ever speak for itself — its callbacks
 * find no entry here and are dropped.
 *
 * **The open path is deliberately the destructive one.** Everything the detail plays goes through
 * [GridCoordinator.open] — the seam that stops the grid and opens one channel on the stream asked
 * for. `open()` also stops whatever was there, so a re-open (a stream toggle, the SurfaceView's
 * surface being recreated) is a fresh start at the current cursor, which is exactly what the detail
 * wants: it *is* the detail view, there is no grid behind it to preserve, and one path for "put
 * this channel on this surface" beats two. Every handle the coordinator opens on our behalf is
 * paired with a stop by the coordinator itself; nothing here touches a handle.
 *
 * **The two clocks.** The [timeline]'s cursor is the source of truth and moves only by scrub or
 * jump; the device's position arrives through [GridCoordinator.sharedPosition] and is published as
 * the display-only trail. A scrub's seek travels as [GridCoordinator.seekAll] — each live cell owns
 * a `SeekCoalescer`, so a whole burst of drag events costs the device one seek, at the newest
 * position, once the finger has settled.
 *
 * **The scrub bubble.** A drag opens [preview] — the time the finger is on, image to follow. The
 * image is fetched on scrub *idle* ([SCRUB_IDLE] after the last drag event), never per drag event:
 * a bubble that asked the device for a picture per pixel would be the snapshot-per-scrub the spec
 * ruled out. Opening the bubble also prefetches the second it landed on (`ThumbCache.prefetch`), so
 * the first position a gesture touches is already downloading while the finger is still down. A
 * cache without brief images (the spike's fallback mode) keeps publishing null images and the bubble
 * stays time-text-only, which is why [thumbs] may be absent altogether.
 */
class PlaybackViewModel(
    private val coordinator: GridCoordinator,
    private val repo: CalendarRepository,
    val timeline: TimelineState,
    /** Every camera the device reported, in device order — the grid's cells, reading order. */
    val channels: List<Channel>,
    private val thumbs: ThumbCache? = null,
    /**
     * The capture half of the detail screen's controls; null and the screen offers none, the same
     * convention as [thumbs]. Its work directory and saver are the app's to wire — see [Captures].
     */
    private val captures: Captures? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    /** The device's clock, injectable so a JVM test can hold it still — see the midnight rollover. */
    private val now: () -> LocalDateTime = { LocalDateTime.now() },
) {

    private val _channel = MutableStateFlow(FIRST_CHANNEL)
    val channel: StateFlow<Int> = _channel

    /** Grid cells play SUB; the fullscreen upgrade to MAIN is the stream toggle's to reverse. */
    private val _stream = MutableStateFlow(PlaybackStream.SUB)
    val stream: StateFlow<PlaybackStream> = _stream

    /**
     * Null is the grid page; a channel is the fullscreen detail playing it. The screen reads this,
     * so it is also what system back unwinds — and what a rotation preserves, being app-scoped.
     */
    private val _fullscreen = MutableStateFlow<Int?>(null)
    val fullscreen: StateFlow<Int?> = _fullscreen

    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused

    /**
     * The detail's playback speed. Detail-only: the grid page's eight cells share one clock, and
     * speeding it speeds nothing a user could watch — the speed button is not offered there.
     */
    private val _speed = MutableStateFlow(PlaybackSpeed.NORMAL)
    val speed: StateFlow<PlaybackSpeed> = _speed

    /** True while the device is writing the clip the capture controls' toggle started. */
    private val _recording = MutableStateFlow(false)
    val recording: StateFlow<Boolean> = _recording

    /** What the last capture ask ended in, for the controls' own line; null says nothing yet. */
    private val _captureStatus = MutableStateFlow<String?>(null)
    val captureStatus: StateFlow<String?> = _captureStatus

    /** True between a capture tap and its answer — the taps that would race it hold off. */
    private val _captureBusy = MutableStateFlow(false)
    val captureBusy: StateFlow<Boolean> = _captureBusy

    /** The last thing this screen could not do, for the inline message; null when all is well. */
    private val _failure = MutableStateFlow<String?>(null)
    val failure: StateFlow<String?> = _failure

    /**
     * The day the whole screen plays — the timeline's, and the coordinator's. Lives here rather than
     * being read off the timeline so the calendar strip has one day to highlight and the screen's
     * header has one day to name; [selectDay] is the only writer.
     */
    private val _day = MutableStateFlow(timeline.day)
    val day: StateFlow<LocalDate> = _day

    /** The day the device is on now — the strip's "today" tint. The midnight rollover advances it. */
    private val _today = MutableStateFlow(now().toLocalDate())
    val today: StateFlow<LocalDate> = _today

    /** The month the strip is showing — the user's browsing, not necessarily the day being played. */
    private val _month = MutableStateFlow(YearMonth.from(timeline.day))
    val month: StateFlow<YearMonth> = _month

    /** Which days of [month] hold recordings; null while that month's query is out. */
    private val _monthMask = MutableStateFlow<DayMask?>(null)
    val monthMask: StateFlow<DayMask?> = _monthMask

    /**
     * What the strip could not ask: a month query that failed, shown where the strip is. Kept apart
     * from [failure] so a mask answering well cannot clear a message about a timeline that did not.
     */
    private val _calendarFailure = MutableStateFlow<String?>(null)
    val calendarFailure: StateFlow<String?> = _calendarFailure

    /** Channels admitted with nothing to render into: the cell draws its placeholder instead. */
    private val _waiting = MutableStateFlow<Set<Int>>(emptySet())
    val waitingForSurface: StateFlow<Set<Int>> = _waiting

    /** The bubble over the timeline; null while the finger is off it. */
    private val _preview = MutableStateFlow<ThumbPreview?>(null)
    val preview: StateFlow<ThumbPreview?> = _preview

    /** The scrub-idle fetch; cancelled and re-armed by every drag event, so it is always latest-wins. */
    private var idleFetch: Job? = null

    /** The surface the fullscreen cell renders into; null until its SurfaceView has one. */
    private var surface: Any? = null

    /**
     * The cell that owns [surface], as the identity the screen hands back with every callback.
     *
     * A rotation runs two compositions' teardown and setup in an order nobody controls, so the
     * retired one's `surfaceDestroyed` and `stop` can land *after* the new one's `surfaceCreated`.
     * Without the identity, the stale destroyed would blank the new surface (making the next stream
     * toggle a silent no-op) and the stale stop would stopAll the player the new cell just opened —
     * a black cell nothing would ever bring back.
     */
    private var liveCell: Any? = null

    /**
     * The grid's cells, keyed by the identity the cell composable invented for itself. Main-thread
     * only — every writer is a Compose callback. A key that is gone when a callback arrives is a
     * retired composition's, and the callback is dropped.
     */
    private val gridCells = HashMap<Any, GridCell>()

    /** The grid's own bounds, in the same root coordinates the cells report theirs in. */
    private var viewport: Bounds? = null

    /**
     * The visible list last sent to the coordinator, so a layout pass that changed nothing sends
     * nothing: [GridCoordinator.setVisible] is cheap, but a plan that re-arms grace periods for a
     * grid that has not moved is churn the device pays for.
     */
    private var reportedVisible: List<Int>? = null

    init {
        loadMinuteMap()
        scope.launch { loadMonthMask(_month.value) }
        scope.launch { rollOverAtMidnight() }
        // The cache belongs to the day it was last told about, and this process was not there when
        // that day was chosen: a fresh screen over a previous session's cache directory must say
        // which day it plays before anything fetches, or the disk tier answers with the frames of
        // whichever day that session was on. [selectDay] announces too — this is the same announce,
        // made for the day the screen *starts* on.
        scope.launch { thumbs?.onPlaybackDayChanged(_day.value) }
        scope.launch { coordinator.sharedPosition.collect { timeline.reportDevicePosition(it) } }
        scope.launch {
            coordinator.cellFailures.collect { failure ->
                when (failure) {
                    // The placeholder, not an error: the cell's surface is a frame behind the plan.
                    is GridCoordinator.MissingSurface -> _waiting.value = _waiting.value + failure.channel
                    else -> _failure.value = failure.message ?: "the device refused a playback control"
                }
            }
        }
    }

    /** Plays a different camera: the map and the cell both belong to the channel. */
    fun select(channel: Int) {
        if (channel == _channel.value) return
        _channel.value = channel
        timeline.minuteMap.value = null // the previous channel's bitmap must not draw for this one
        loadMinuteMap()
        reopen()
    }

    // ---- the calendar strip and the jump box ---------------------------------

    /**
     * Points the strip at [month] and asks for its days. Browsing a month costs one device query the
     * first time and nothing after — the repository caches the mask — and the answer reaches the
     * strip only if the strip is still on that month: two quick arrows leave two queries in flight
     * and the device answers them in whatever order it likes.
     */
    fun showMonth(month: YearMonth) {
        if (month == _month.value) return
        _month.value = month
        _monthMask.value = null // the month just left must not stand for the one being asked about
        loadMonthMask(month)
    }

    /**
     * The strip's day tap — the fast way around the archive.
     *
     * The whole screen moves to [day]: the timeline's clocks reset to its midnight, the coordinator
     * opens its next handle on the new day, and the thumbnail cache is flushed (its keys carry a
     * second-of-day and no day, so yesterday's previews would serve for this day's same seconds).
     * Where the day *starts* playing is its first recorded minute — the strip's promise, the grid's
     * open-at-midnight rule giving way to it — and that is only known once the day's
     * map is in, so the device opens at midnight first and is seeked on when the map lands. An [at]
     * given with the day (the jump box) is a known target and needs no map: the screen goes straight
     * there. A day already playing changes nothing but the cursor.
     */
    fun selectDay(day: LocalDate, at: LocalTime? = null) {
        if (day == _day.value) {
            if (at != null) jumpTo(day.atTime(at))
            return
        }
        _day.value = day
        timeline.changeDay(day)
        coordinator.changeDay(day)
        scope.launch { thumbs?.onPlaybackDayChanged(day) }
        if (at == null) {
            reopen() // midnight: where the day plays until its map says where the recording starts
            loadMinuteMap { map -> landOnFirstRecorded(day, map) }
        } else {
            jumpTo(day.atTime(at))
            reopen()
            loadMinuteMap()
        }
        if (YearMonth.from(day) != _month.value) showMonth(YearMonth.from(day))
    }

    /**
     * The jump box: a date and a time, entered. On the day already playing it is a seek; on another
     * day it is the day change above, landing at the time entered instead of the day's first minute.
     */
    fun jumpToTime(date: LocalDate, time: LocalTime) = selectDay(date, time)

    /**
     * The strip's refresh: asks the device again about the day being played and the month being
     * shown. The one way "the device started recording an hour ago" becomes visible before midnight.
     */
    fun refresh() {
        repo.invalidateDay(_day.value)
        repo.invalidateMonth(_month.value)
        timeline.minuteMap.value = null
        _monthMask.value = null
        loadMinuteMap()
        loadMonthMask(_month.value)
    }

    /** The strip's promise: a day you tap starts at its first recorded minute, or midnight if it has none. */
    private fun landOnFirstRecorded(day: LocalDate, map: MinuteMap?) {
        val minute = map?.recordedMinutes?.first ?: return // midnight: the day change already put us there
        jumpTo(day.atStartOfDay().plusMinutes(minute.toLong()))
    }

    /** Drags the timeline, then asks the device for where the finger left it (coalesced per cell). */
    fun scrubBy(deltaPx: Float, pxPerMinute: Float) {
        timeline.scrubBy(deltaPx, pxPerMinute)
        coordinator.seekAll(timeline.cursor.value)
    }

    /**
     * A drag event moved the finger: the bubble opens — or re-pins — at the cursor, and the
     * scrub-idle window restarts behind it. A bubble already open keeps its own position until the
     * idle fetch replaces it; a new gesture's first event is the one that warms the touched second.
     */
    fun onScrubMove() {
        val at = timeline.cursor.value
        val opening = _preview.value == null
        _preview.value = ThumbPreview(at, null)
        if (opening) thumbs?.prefetch(_channel.value, at.toLocalTime())
        scheduleIdleFetch()
    }

    /** The finger left the timeline: the bubble closes with it. */
    fun onScrubEnd() {
        idleFetch?.cancel()
        _preview.value = null
    }

    /** A zoom is a view gesture: it re-frames the timeline and seeks nothing. */
    fun zoomAt(focusPx: Float, factor: Float, pxPerMinute: Float) {
        timeline.zoomAt(focusPx, factor, pxPerMinute)
    }

    /** Jumps — the calendar strip's day-to-time tap — and moves the device with the cursor. */
    fun jumpTo(t: LocalDateTime) {
        timeline.jumpTo(t)
        coordinator.seekAll(timeline.cursor.value)
    }

    /** The spec's fullscreen decision: a stream change re-opens the cell at the current cursor. */
    fun toggleStream() {
        _stream.value = if (_stream.value == PlaybackStream.MAIN) PlaybackStream.SUB else PlaybackStream.MAIN
        reopen()
    }

    fun togglePause() {
        _paused.value = !_paused.value
        if (_paused.value) coordinator.pauseAll() else coordinator.resumeAll()
    }

    /**
     * The detail's speed button: 1x → 2x → 4x → 1x, sent to the player in the vendor's encoding.
     * A player that has stopped, or never opened, simply ignores it — the ask travels through the
     * same mailbox every other control does, and a live player is the only thing that answers it.
     */
    fun cycleSpeed() {
        val next = _speed.value.next()
        _speed.value = next
        coordinator.setSpeed(next.vendor)
    }

    // ---- capture -------------------------------------------------------------

    /**
     * The detail's snapshot button: the frame on screen becomes a JPEG in the user's pictures.
     *
     * The ask is one round trip with three legs — a scratch file for the engine to write into, the
     * device call through the fullscreen player, the wait for the engine to finish writing it — and
     * the fourth leg, the publish, is what turns it into something the user keeps. Every leg runs on
     * this screen's scope, so a tap never blocks the composition that asked for it.
     */
    fun snapshot() {
        val captures = captures ?: return
        if (!beginCapture()) return
        scope.launch {
            val file = captures.newFile(CaptureKind.SNAPSHOT)
            try {
                _captureStatus.value = when {
                    file == null -> "could not make room for the snapshot"
                    !coordinator.snapshot(file) -> refused(CaptureKind.SNAPSHOT)
                    else -> captures.publish(file, CaptureKind.SNAPSHOT)
                        ?.let { "${CaptureKind.SNAPSHOT.title} saved" }
                        ?: neverArrived(CaptureKind.SNAPSHOT)
                }
            } finally {
                file?.let { captures.discard(it) } // the scratch file is ours, whatever became of it
                endCapture()
            }
        }
    }

    /**
     * The detail's clip toggle: starts the device writing an mp4, or closes the one it is writing
     * and publishes that. Where a snapshot is one ask and one answer, a clip is two — the file is
     * only finished when the *stop* is taken, so the scratch file lives across the toggle and is
     * what [abandonClip] throws away if the player goes before the user stops it.
     */
    fun toggleRecording() {
        if (_recording.value) {
            stopClip()
        } else {
            val captures = captures ?: return
            if (!beginCapture()) return
            scope.launch {
                val file = captures.newFile(CaptureKind.CLIP)
                try {
                    when {
                        file == null -> _captureStatus.value = "could not make room for the clip"
                        coordinator.recordStart(file) -> {
                            clip = file
                            _recording.value = true
                            _captureStatus.value = "Recording"
                        }
                        else -> {
                            _captureStatus.value = refused(CaptureKind.CLIP)
                            captures.discard(file) // the ask never reached the engine, so nothing owns it
                        }
                    }
                } finally {
                    endCapture()
                }
            }
        }
    }

    /** Closes the clip the toggle opened, and publishes what the engine wrote while it was open. */
    private fun stopClip() {
        val captures = captures ?: return
        val file = clip ?: return
        if (!beginCapture()) return
        _recording.value = false
        clip = null
        scope.launch {
            try {
                _captureStatus.value =
                    if (!coordinator.recordStop()) "the device refused the stop"
                    else captures.publish(file, CaptureKind.CLIP)?.let { "${CaptureKind.CLIP.title} saved" }
                        ?: neverArrived(CaptureKind.CLIP)
            } finally {
                captures.discard(file)
                endCapture()
            }
        }
    }

    /**
     * The scratch file a capture is being written into, between [PlaybackViewModel.toggleRecording]'s
     * start and its stop. One at a time: a second toggle while one is out is dropped by
     * [beginCapture], not raced against it.
     */
    private var clip: Path? = null

    /**
     * Marks a capture as out. All the writers here are this screen's own callbacks and its scope —
     * one thread in production and one test thread under the test dispatcher — so the flag never
     * needs more than that.
     */
    private val captureInFlight = AtomicBoolean()

    /** The guard the capture taps share: a second ask while one is out does nothing. */
    private fun beginCapture(): Boolean {
        if (!captureInFlight.compareAndSet(false, true)) return false
        _captureBusy.value = true
        return true
    }

    private fun endCapture() {
        captureInFlight.set(false)
        _captureBusy.value = false
    }

    private fun refused(kind: CaptureKind) = "the device refused the ${kind.title.lowercase()}"

    private fun neverArrived(kind: CaptureKind) = "no ${kind.title.lowercase()} arrived from the device"

    /**
     * A re-open is a new player, and a new player is not recording: whatever clip the old one was
     * writing is abandoned rather than handed on — the only handle that could close it is the one
     * that just stopped, so its scratch file goes and nothing is published. The line the controls
     * were showing ("Recording") goes with it, or it would outlive the clip it described.
     */
    private fun abandonClip() {
        if (!_recording.value) return
        _recording.value = false
        _captureStatus.value = null
        val file = clip
        clip = null
        if (file != null) captures?.let { captures -> scope.launch { captures.discard(file) } }
    }

    // ---- the grid page ------------------------------------------------------

    /**
     * The tap on a cell: that camera takes the screen, on MAIN, from the cursor. No device call here
     * — the detail's own SurfaceView is the surface worth playing into, and it arrives the moment
     * the detail composes; the destructive open that follows is what stops the grid. What must go
     * *now* is this generation of cells: their surfaces die with the page they are on, and any
     * callback from them after this point is a stale one that must find no entry.
     */
    fun enterFullscreen(channel: Int) {
        if (_fullscreen.value != null) return // already there; a grid cell cannot be tapped twice
        forgetGrid()
        liveCell = null
        surface = null
        _stream.value = PlaybackStream.MAIN
        select(channel) // the map follows the camera; reopen() is a no-op until the detail's surface arrives
        _failure.value = null
        // The capture line belongs to the detail screen that is up: the last visit's "Snapshot
        // saved" must not be the first thing the next one says.
        _captureStatus.value = null
        _fullscreen.value = channel
    }

    /**
     * System back from the detail: the grid page composes again and plans from what it sees.
     *
     * The pairing of the detail's open with its stop belongs to the detail's own teardown — but a
     * detail that never got its surface has no live cell, so it has no teardown that would speak.
     * Nobody has stopped what the grid was playing when we left it, and its surfaces died with the
     * page, so this is the one place that has to do it: the grid that composes next must plan
     * against stopped cells, not re-admit handles rendering into dead surfaces.
     */
    fun exitFullscreen() {
        if (_fullscreen.value == null) return
        if (liveCell == null) leaveDevice() // a detail that never opened owes the device nothing less
        _fullscreen.value = null
    }

    /** The grid page's seek: [seconds] from the cursor, and every playing channel moves with it. */
    fun seekBy(seconds: Long) {
        jumpTo(timeline.cursor.value.plusSeconds(seconds))
    }

    /** The grid cell's SurfaceView came up: hand it over; the coordinator opens it once admitted. */
    fun onGridSurfaceAvailable(cell: Any, channel: Int, surface: Any) {
        val entry = gridCells.getOrPut(cell) { GridCell(channel) }
        entry.surfaceLost = false
        coordinator.attach(channel, surface)
        _waiting.value = _waiting.value - channel
        reportVisible() // a surface that came back is a cell that can be seen again
    }

    /**
     * The grid cell's SurfaceView went away — the app went to the background, or the view left the
     * window. Nothing is stopped here: the policy is the coordinator's. But the cell stops counting
     * as visible, because a handle playing into a surface that no longer exists is a black cell
     * nothing else would ever bring back — dropping it from the plan lets the coordinator stop it
     * (its grace period, or at once if a visible cell needs the slot), so the surface that arrives
     * when the app comes back is one a *fresh* open renders into.
     */
    fun onGridSurfaceDestroyed(cell: Any) {
        val entry = gridCells[cell] ?: return // a retired composition speaking for its own dead surface
        entry.surfaceLost = true
        reportVisible()
    }

    /**
     * The cell was laid out at [bounds] (root coordinates): record it, and re-plan if the visible
     * list changed. A scroll moves every cell at once, so a fling re-plans the whole grid a cell at
     * a time — the coordinator is what absorbs that, not this loop.
     */
    fun onCellPositioned(cell: Any, channel: Int, bounds: Bounds) {
        gridCells.getOrPut(cell) { GridCell(channel) }.bounds = bounds
        reportVisible()
    }

    /** The grid's own bounds, in the coordinates the cells report theirs in: what "visible" means. */
    fun onViewportBounds(bounds: Bounds) {
        viewport = bounds
        reportVisible()
    }

    /** The cell left composition — scrolled off, or the page went with it. */
    fun onGridCellDisposed(cell: Any) {
        val gone = gridCells.remove(cell) ?: return // a retired composition speaking a second time
        _waiting.value = _waiting.value - gone.channel
        reportVisible()
    }

    /**
     * The grid page left composition. On the way into the detail this is the swap's other half, and
     * the detail's own teardown is the one that pairs these opens. On a rotation it is the only
     * thing that saves the picture: the players are still live, but the surfaces they were rendering
     * into died with the page, and T9's contract has no seam for pointing a live handle at a new
     * surface. So leave the device and let the page that composes next open afresh — the same trade
     * the detail's own teardown makes.
     */
    fun gridPageDisposed() {
        if (_fullscreen.value != null) return
        leaveDevice()
    }

    /**
     * The cells that can be seen, in reading order — the order the coordinator admits from, so a
     * viewport worth more than the cap plays the top of the screen and degrades the bottom. A cell
     * still waiting for its first surface counts as visible (admission is what makes it open); one
     * whose surface was taken away does not.
     */
    private fun reportVisible() {
        val seen = viewport ?: return // nowhere to be visible *in* yet
        val visible = gridCells.values
            .filter { it.bounds?.intersects(seen) == true && !it.surfaceLost }
            .sortedWith(compareBy({ it.bounds!!.top }, { it.bounds!!.left }))
            .map { it.channel }
            .distinct()
        if (visible == reportedVisible) return
        reportedVisible = visible
        coordinator.setVisible(visible)
    }

    /** Stops everything and forgets the grid, so the next viewport report plans from nothing. */
    private fun leaveDevice() {
        forgetGrid()
        abandonClip() // the player that was writing it is about to be stopped
        coordinator.stopAll()
    }

    private fun forgetGrid() {
        gridCells.clear()
        viewport = null
        reportedVisible = null
        _waiting.value = emptySet()
    }

    /** The SurfaceView came up: whatever is on screen now plays into it, from the cursor. */
    fun onSurfaceAvailable(surface: Any, cell: Any) {
        liveCell = cell
        this.surface = surface
        reopen()
    }

    /** The SurfaceView went away. The next surface to arrive re-opens; nothing is stopped here. */
    fun onSurfaceDestroyed(cell: Any) {
        if (liveCell != cell) return // a retired composition speaking for a surface it no longer owns
        surface = null
    }

    /** Leaving the detail: stop everything the coordinator opened for it, and leave the grid to re-plan. */
    fun stop(cell: Any) {
        if (liveCell != cell) return // a retired composition's teardown — the live cell's player stays
        surface = null
        leaveDevice()
    }

    /**
     * One path to the device: the current channel, on the current stream, from where the cursor is.
     * A no-op until a surface exists — a cell with nothing to render into is the coordinator's
     * `MissingSurface` case, and the UI never asks it for one.
     */
    private fun reopen() {
        val target = surface ?: return
        // A re-open is a new player, and a new player is playing: whatever pause the old one had is
        // gone, and the button must say so or the user would be pausing an already-playing stream.
        // The same goes for a clip the old player was writing — it dies with it — and for the speed:
        // a fresh player runs at the vendor's default, so the button goes back to 1x rather than
        // telling the user a speed nothing on screen is playing at.
        _paused.value = false
        _speed.value = PlaybackSpeed.NORMAL
        abandonClip()
        coordinator.open(_channel.value, timeline.cursor.value.toLocalTime(), target, _stream.value)
    }

    /**
     * Waits out the scrub-idle window and fetches the thumbnail under the finger — the *settled*
     * position, never a drag's intermediate ones, and the answer reaches the bubble only if the
     * bubble is still open and still pinned where the finger left it. A null answer (no thumb
     * source, unsupported firmware, a device that refused) publishes too: time text is the floor.
     */
    private fun scheduleIdleFetch() {
        idleFetch?.cancel()
        idleFetch = scope.launch {
            delay(SCRUB_IDLE)
            val pinned = _preview.value?.at ?: return@launch
            val image = thumbs?.frame(_channel.value, pinned.toLocalTime())
            if (_preview.value?.at == pinned) _preview.value = ThumbPreview(pinned, image)
        }
    }

    /**
     * Fetches the selected channel's bitmap for the selected day and puts it on screen — unless the
     * user has already moved on: two quick selects (of a channel or of a day) leave two fetches in
     * flight, and the device answers them in whatever order it likes. Publishing without checking
     * would let the slower one draw the *wrong channel's* — or the *wrong day's* — map, and leave its
     * failure showing over the winner's answer. [landing] runs once the published map is the one
     * asked for, which is where a day change moves the cursor onto its first recorded minute.
     */
    private fun loadMinuteMap(landing: (MinuteMap) -> Unit = {}) {
        val channel = _channel.value
        val day = _day.value
        scope.launch {
            val map = try {
                repo.minuteMap(channel, day)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (_channel.value == channel && _day.value == day) {
                    _failure.value = failure.message ?: "could not read the day's recording map"
                    timeline.minuteMap.value = null
                }
                return@launch
            }
            if (_channel.value != channel || _day.value != day) return@launch // an answer nobody is waiting for
            timeline.minuteMap.value = map
            _failure.value = null
            landing(map)
        }
    }

    /** Asks for the strip's month, with the same stale-answer rule the day's map has. */
    private fun loadMonthMask(month: YearMonth) {
        scope.launch {
            val mask = try {
                repo.monthMask(month)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (_month.value == month) {
                    _calendarFailure.value = failure.message ?: "could not read the month's recording days"
                    _monthMask.value = null
                }
                return@launch
            }
            if (_month.value != month) return@launch // a month the strip left while the query was out
            _monthMask.value = mask
            _calendarFailure.value = null
        }
    }

    /**
     * The device's day turned over while the screen was up: the strip's "today" tint moves with it,
     * and the caches for the day that just began are dropped — every answer about it was formed
     * before anything could have been recorded on it. The month goes with it, for the same reason.
     *
     * The next midnight is computed from the clock read *before* the wait, so the day that begins is
     * named from the wait's own start rather than from wherever the clock is when it fires.
     */
    private suspend fun rollOverAtMidnight() {
        while (true) {
            val at = now()
            delay(untilNextMidnight(at))
            val next = at.toLocalDate().plusDays(1)
            _today.value = next
            repo.invalidateDay(next)
            repo.invalidateMonth(_month.value)
            _monthMask.value = null
            loadMonthMask(_month.value)
        }
    }

    /**
     * One grid cell as this object holds it: the camera it draws, where it was last laid out, and
     * whether the surface it had has been taken away. The identity the composable invented is the
     * map's key and nothing more — a cell never drives a device call itself; its bounds feed the
     * viewport plan and its surface goes straight to the coordinator with `attach`.
     */
    private class GridCell(val channel: Int) {
        var surfaceLost = false
        var bounds: Bounds? = null
    }

    companion object {
        /** Channels are device indexes (0-based — `Structs` puts them in a bitmask or an index). */
        private const val FIRST_CHANNEL = 0

        /** A day's length in seconds — what [untilNextMidnight] counts down from. */
        private const val SECONDS_PER_DAY = 24 * 60 * 60

        /**
         * How long from [at] until the device's next midnight — the rollover watcher's one wait.
         * Device time is naive (the spec's convention), so it is a subtraction of seconds-of-day, not
         * a zoned calendar computation.
         */
        internal fun untilNextMidnight(at: LocalDateTime): Duration =
            (SECONDS_PER_DAY - at.toLocalTime().toSecondOfDay()).seconds

        /** How still the finger must be before its position's thumbnail is worth a device round trip. */
        internal val SCRUB_IDLE = 250.milliseconds
    }
}

/**
 * The detail screen's speeds, in cycle order, with the vendor encoding each one is sent as —
 * `MediaSetPlaySpeed(hPlayer, i, 0)`'s integer, per the vendor's own scale `i ∈ [-2..2]`, of which
 * these are the non-reverse half: the vendor app offers 2x and 4x alongside normal, and never a
 * slower-than-normal or a reverse one. **The mapping label → encoding is that vendor scale, and what
 * each encoding actually means on screen is a device-pass question**: the RE names the numbers, not
 * the factor a given firmware multiplies playback by, so [CycleSpeed][PlaybackViewModel.cycleSpeed]'s
 * labels are what the first device session confirms (or relabels).
 */
enum class PlaybackSpeed(val label: String, val vendor: Int) {
    NORMAL("1x", 0),
    DOUBLE("2x", 1),
    QUAD("4x", 2);

    /** The speed the button steps to next; [NORMAL] wraps the cycle back around. */
    fun next(): PlaybackSpeed = entries[(ordinal + 1) % entries.size]
}
