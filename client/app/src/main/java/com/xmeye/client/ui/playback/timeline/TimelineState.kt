package com.xmeye.client.ui.playback.timeline

import com.xmeye.client.domain.model.MinuteMap
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The timeline's four zoom levels, widest first. [minutesVisible] is the width of the window the
 * widget is currently showing, in minutes — the density the gestures are measured in is therefore
 * always `widgetWidthPx / minutesVisible`.
 */
enum class TimelineScale(val minutesVisible: Int) {
    DAY(1440), HOUR(60), TEN_MIN(10), TWO_MIN(2);

    /**
     * One level per gesture, however violent the factor: the caller accumulates a pinch and hands
     * over what it gathered, and this decides the direction only. A factor past 1 zooms in, under 1
     * zooms out, and the ends clamp — nothing exists beyond a whole day or below two minutes.
     */
    fun stepped(factor: Float): TimelineScale =
        entries.getOrElse(if (factor > 1f) ordinal + 1 else if (factor < 1f) ordinal - 1 else ordinal) { this }
}

/**
 * The two-clock timeline state machine: where the day's window sits, where the cursor sits, and
 * which of the two is allowed to move. Pure — no Android, no transport — which is what makes the
 * six pinned behaviours unit-testable on the JVM; [PlaybackViewModel] and the Compose timeline do
 * the wiring around it.
 *
 * **Two clocks** (the spec's seek model):
 * - [cursor] is the UI's source of truth. Only [scrubBy] and [jumpTo] write it — the user's own
 *   gestures, and nothing else. A timeline that snaps away from where the finger left it is the
 *   vendor app's defining failure, so no device report, no zoom and no scale change may move it.
 * - [devicePosition] is display-only: the trail the playing device draws behind the cursor. A
 *   report that arrives while the device is still catching up is *older* than the cursor; it is
 *   exposed as exactly that, so the gap the user sees is the convergence they are waiting for,
 *   while the cursor holds still. It never writes the cursor, older or newer.
 *
 * The window — [windowStart] through [windowStart] + [TimelineScale.minutesVisible] — is what the
 * widget draws, and px maps onto it with the density the caller passes in
 * (`pxPerMinute = widgetWidthPx / scale.minutesVisible`):
 * `timeAtPx(x) = windowStart + x / pxPerMinute` and `pxAtTime(t) = (t - windowStart) * pxPerMinute`.
 * The cursor is drawn at its own px, which is why a scrub moves window and cursor by the same
 * amount: the playhead stays under the finger at whatever zoom the user is at.
 *
 * The [scope] is the caller's coroutine context, kept in the signature so the screen hands in the
 * scope it already owns, as [com.xmeye.client.domain.CalendarRepository] does; nothing in here
 * launches on it today — the state machine is synchronous writes to flows.
 *
 * One instance plays one day and then moves: [changeDay] is how the calendar strip's day tap takes
 * the timeline to another day, so everything reading [PlaybackViewModel.timeline] keeps the same
 * object and nothing holds a retired instance. The alternative — the ViewModel swapping in a freshly
 * constructed one — would leave every closure that captured the old state (a gesture handler, the
 * position report's collector) silently writing to a timeline nobody draws, which is the class of
 * stale-identity bug the screen's own cell identities exist to catch.
 */
class TimelineState(day: LocalDate, scope: CoroutineScope) {

    /** The day the whole timeline plays — clamps both clocks, and names what is drawn. */
    var day: LocalDate = day
        private set

    /** The day's recording bitmap, fetched by the ViewModel; null until it comes back. */
    val minuteMap = MutableStateFlow<MinuteMap?>(null)

    private val _cursor = MutableStateFlow(day.atStartOfDay())

    /** The local truth. Midnight until the user moves it; the grid opens at 00:00 unless sought. */
    val cursor: StateFlow<LocalDateTime> = _cursor

    private val _devicePosition = MutableStateFlow<LocalDateTime?>(null)

    /** The playing device's own position, as reported; null until the first report. */
    val devicePosition: StateFlow<LocalDateTime?> = _devicePosition

    private val _windowStart = MutableStateFlow(day.atStartOfDay())

    /** The time drawn at the widget's left edge; the window runs [TimelineScale.minutesVisible] on. */
    val windowStart: StateFlow<LocalDateTime> = _windowStart

    private val _scale = MutableStateFlow(TimelineScale.DAY)

    /** The zoom level, as a flow — Compose cannot observe the [scale] var. */
    val scaleFlow: StateFlow<TimelineScale> = _scale

    /**
     * The zoom level. Setting it re-frames the window around the cursor — a programmatic scale
     * change (the calendar strip's, a zoom button's) must not leave the playhead out of view.
     * [zoomAt] does not go through this setter: a pinch frames itself around its own focus.
     */
    var scale: TimelineScale
        get() = _scale.value
        set(next) {
            _scale.value = next
            centerWindowOn(cursor.value)
        }

    /**
     * Drags the timeline by [deltaPx] — the finger's travel, positive moving the cursor later, so a
     * rightward drag passes a negative delta and the day slides the way the user pulled it. There is
     * no snapping of any kind: not to recorded minutes, not to whole seconds beyond what a pixel is
     * worth, and the cursor clamps only at the day's own ends.
     */
    fun scrubBy(deltaPx: Float, pxPerMinute: Float) {
        if (!usable(pxPerMinute)) return
        val before = cursor.value
        val after = clampToDay(before.plusExactMinutes((deltaPx / pxPerMinute).toDouble()))
        if (after == before) return // parked on a day bound: the window travels with the cursor, so it stops too
        _cursor.value = after
        _windowStart.value = clampWindow(_windowStart.value.plus(Duration.between(before, after)))
        if (outsideWindow(after)) centerWindowOn(after)
    }

    /**
     * Pinches around [focusPx], stepping [scale] one level in the pinch's direction.
     *
     * The one rule that makes a zoom feel right: the time under the finger stays under the finger.
     * The window is re-anchored on the focus time at the new density, and the cursor is left exactly
     * where the user last put it — a zoom may therefore leave the playhead out of frame, and the
     * next scrub (or a scale change) brings it back.
     */
    fun zoomAt(focusPx: Float, factor: Float, pxPerMinute: Float) {
        if (!usable(pxPerMinute)) return
        val current = _scale.value
        val next = current.stepped(factor)
        if (next == current) return // already at a clamp: no level to step to, no re-framing
        val focus = _windowStart.value.plusExactMinutes((focusPx / pxPerMinute).toDouble())
        _scale.value = next
        // The caller re-reads the density next frame as width / next.minutesVisible — the same
        // number, derived here from the width the previous density implied.
        val pxPerMinuteNext = pxPerMinute * (current.minutesVisible.toDouble() / next.minutesVisible)
        _windowStart.value = clampWindow(focus.minusExactMinutes(focusPx / pxPerMinuteNext))
    }

    /** Puts the cursor at [t] — a jump from the calendar strip or the time box — and frames it. */
    fun jumpTo(t: LocalDateTime) {
        _cursor.value = clampToDay(t)
        centerWindowOn(_cursor.value)
    }

    /**
     * Moves the whole timeline to [newDay] — the calendar strip's day tap. A day the user did not
     * reach by scrub or jump is a day this object knows nothing about: the cursor and the window open
     * at its midnight, the zoom falls back to the whole-day view, and the map and the device's trail
     * are dropped — both belong to the day just left, and either would put a different day's
     * recording on this one's screen. Re-announcing the day already playing changes nothing, so the
     * caller may call it while a jump it started is still in flight.
     *
     * It moves no device: the seek that follows is the caller's ([jumpTo] via the ViewModel), which
     * is also why the cursor is reset rather than jumped — where the new day starts playing is the
     * caller's product decision (midnight, or its first recorded minute).
     */
    fun changeDay(newDay: LocalDate) {
        if (newDay == day) return
        day = newDay
        minuteMap.value = null
        _cursor.value = day.atStartOfDay()
        _windowStart.value = day.atStartOfDay()
        _scale.value = TimelineScale.DAY
        _devicePosition.value = null
    }

    /**
     * The device's own position, for the trail. Never touches the cursor (see the class doc): a
     * report older than the cursor is the device still catching up, and it is drawn as that.
     */
    fun reportDevicePosition(t: LocalDateTime?) {
        _devicePosition.value = t
    }

    // ---- the window's bookkeeping ------------------------------------------

    /** The whole day, both ends inclusive: midnight through the device's last playable second. */
    private val dayStart: LocalDateTime get() = day.atStartOfDay()
    private val dayEnd: LocalDateTime get() = day.atTime(END_OF_DAY)

    private fun clampToDay(t: LocalDateTime): LocalDateTime =
        maxOf(dayStart, minOf(dayEnd, t))

    /** A window may never show past the day: its start stops where [TimelineScale.minutesVisible] fits. */
    private fun clampWindow(t: LocalDateTime): LocalDateTime =
        maxOf(dayStart, minOf(dayStart.plusMinutes((MINUTES_PER_DAY - _scale.value.minutesVisible).toLong()), t))

    private fun windowEnd(): LocalDateTime = _windowStart.value.plusMinutes(_scale.value.minutesVisible.toLong())

    private fun outsideWindow(t: LocalDateTime): Boolean = t < _windowStart.value || t >= windowEnd()

    private fun centerWindowOn(t: LocalDateTime) {
        _windowStart.value = clampWindow(t.minusExactMinutes(_scale.value.minutesVisible / 2.0))
    }

    /** A zero-width or nonsensical density cannot move anything; a gesture on it is a no-op. */
    private fun usable(pxPerMinute: Float) = pxPerMinute.isFinite() && pxPerMinute > 0f

    /**
     * Travel by a fractional number of minutes, at nanosecond resolution. Named apart from the
     * stdlib's own `plusMinutes(Long)` precisely so a reader never has to guess which one answered.
     */
    private fun LocalDateTime.plusExactMinutes(minutes: Double): LocalDateTime =
        plusNanos((minutes * NANOS_PER_MINUTE).roundToLong())

    private fun LocalDateTime.minusExactMinutes(minutes: Double): LocalDateTime = plusExactMinutes(-minutes)

    private companion object {
        const val MINUTES_PER_DAY = 24 * 60

        /** The device cannot play past its day's last second — the handle's own END_OF_DAY. */
        val END_OF_DAY: LocalTime = LocalTime.of(23, 59, 59)

        const val NANOS_PER_MINUTE = 60.0 * 1_000_000_000
    }
}
